package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 验证流式管线核心优化：
 * 1. {@link InboundBodyPipe} 在锁外执行 {@code sink.accept} 且严格维持 FIFO 顺序与背压能力；
 * 2. {@link NettyRequestBackpressureHandler#cleanup} 未安装时 O(1) 返回且不调度 EventLoop；
 * 3. {@link NettyUpstreamResponseHandler} 单帧合并末块响应（1 次 writeAndFlush）与批读合并 flush。
 */
class StreamingPipeOptimizationTest {

    @Test
    void inboundBodyPipeInvokesSinkOutsideMonitorAndPreservesFifoOrder() throws Exception {
        InboundBodyPipe pipe = new InboundBodyPipe(1024 * 1024);
        AtomicBoolean heldLockInSink = new AtomicBoolean(false);
        CountDownLatch enteredSink = new CountDownLatch(1);
        CountDownLatch allowSinkProceed = new CountDownLatch(1);
        List<String> received = new ArrayList<>();

        pipe.attach(chunk -> {
            if (Thread.holdsLock(pipe)) {
                heldLockInSink.set(true);
            }
            String text = chunk.content().toString(StandardCharsets.UTF_8);
            chunk.release();
            if ("chunk-1".equals(text)) {
                enteredSink.countDown();
                try {
                    assertTrue(allowSinkProceed.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            received.add(text);
        });

        Thread firstProducer = new Thread(() -> pipe.offer(content("chunk-1", false)), "pipe-producer-1");
        firstProducer.start();
        assertTrue(enteredSink.await(5, TimeUnit.SECONDS), "首块应立即进入 sink");

        // sink 正在锁外阻塞时，第二个线程必须能无阻塞入队后续块
        assertTrue(pipe.offer(content("chunk-2", false)));
        assertTrue(pipe.offer(content("chunk-3", true)));

        allowSinkProceed.countDown();
        firstProducer.join(5_000);

        assertFalse(heldLockInSink.get(), "sink.accept 必须在 InboundBodyPipe 锁外执行");
        assertEquals(List.of("chunk-1", "chunk-2", "chunk-3"), received);
    }

    @Test
    void backpressureCleanupIsNoOpWhenNeverInstalled() {
        EmbeddedChannel client = new EmbeddedChannel();
        EmbeddedChannel upstream = new EmbeddedChannel();
        try {
            ChannelHandlerContext clientCtx = captureContext(client);
            NettyUpstreamExchange exchange = new NettyUpstreamExchange(
                    clientCtx, null, upstream, new CompletableFuture<>(),
                    System.nanoTime(), "http://127.0.0.1:8080/upload", new InboundBodyPipe(64 * 1024));

            assertFalse(exchange.requestBackpressureInstalled);
            NettyRequestBackpressureHandler.cleanup(exchange);
            assertFalse(exchange.requestBackpressureInstalled);
            assertNull(upstream.pipeline().get("roverRequestBackpressure"));
            assertTrue(client.config().isAutoRead());
        } finally {
            client.finishAndReleaseAll();
            upstream.finishAndReleaseAll();
        }
    }

    @Test
    void responseHandlerCoalescesLastBodyChunkIntoSingleWriteAndFlush() {
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel client = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                flushCount.incrementAndGet();
                ctx.flush();
            }
        });
        NettyUpstreamClient upstreamClient = new NettyUpstreamClient(
                1000, 5000, new LongLivedRegistry(), new StreamAdmission(), null);
        EmbeddedChannel upstream = new EmbeddedChannel(new NettyUpstreamResponseHandler(upstreamClient));
        try {
            ChannelHandlerContext clientCtx = captureContext(client);
            CompletableFuture<HttpProxyClient.ProxyResult> resultFuture = new CompletableFuture<>();
            NettyUpstreamExchange exchange = new NettyUpstreamExchange(
                    clientCtx, null, upstream, resultFuture,
                    System.nanoTime(), "http://127.0.0.1:8080/ping", InboundBodyPipe.empty(1024));
            exchange.inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ping");
            upstream.attr(NettyUpstreamClient.EXCHANGE).set(exchange);

            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            head.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 5);
            DefaultLastHttpContent last = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("hello", StandardCharsets.UTF_8));

            upstream.writeInbound(head, last);
            client.runPendingTasks();

            // 头 + 合并末块应只触发 1 次 flush，且仅有 2 个出站对象（HttpResponse + DefaultLastHttpContent）
            assertEquals(1, flushCount.get(), "带 body 末块响应应合并为单次 flush");
            Object outHead = client.readOutbound();
            Object outLast = client.readOutbound();
            assertNotNull(outHead);
            LastHttpContent lastFrame = assertInstanceOf(LastHttpContent.class, outLast);
            assertEquals("hello", lastFrame.content().toString(StandardCharsets.UTF_8));
            lastFrame.release();
            assertNull(client.readOutbound(), "不应再额外拆出 EMPTY_LAST_CONTENT");
            assertTrue(resultFuture.isDone());
            assertEquals(200, resultFuture.join().statusCode());
        } finally {
            upstreamClient.close();
            upstream.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    @Test
    void responseHandlerCoalescesLastBodyChunkWithTrailersIntoSingleFrame() {
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel client = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                flushCount.incrementAndGet();
                ctx.flush();
            }
        });
        NettyUpstreamClient upstreamClient = new NettyUpstreamClient(
                1000, 5000, new LongLivedRegistry(), new StreamAdmission(), null);
        EmbeddedChannel upstream = new EmbeddedChannel(new NettyUpstreamResponseHandler(upstreamClient));
        try {
            ChannelHandlerContext clientCtx = captureContext(client);
            NettyUpstreamExchange exchange = new NettyUpstreamExchange(
                    clientCtx, null, upstream, new CompletableFuture<>(),
                    System.nanoTime(), "http://127.0.0.1:8080/trailers", InboundBodyPipe.empty(1024));
            exchange.inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/trailers");
            upstream.attr(NettyUpstreamClient.EXCHANGE).set(exchange);

            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            DefaultLastHttpContent last = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("payload", StandardCharsets.UTF_8));
            last.trailingHeaders().set("x-checksum", "abc123");

            upstream.writeInbound(head, last);
            client.runPendingTasks();

            assertEquals(1, flushCount.get());
            assertNotNull(client.readOutbound());
            LastHttpContent lastFrame = assertInstanceOf(LastHttpContent.class, client.readOutbound());
            assertEquals("payload", lastFrame.content().toString(StandardCharsets.UTF_8));
            assertEquals("abc123", lastFrame.trailingHeaders().get("x-checksum"));
            lastFrame.release();
            assertNull(client.readOutbound());
        } finally {
            upstreamClient.close();
            upstream.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    @Test
    void responseHandlerFlushesNonLastChunksOnChannelReadComplete() {
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel client = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(ChannelHandlerContext ctx) {
                flushCount.incrementAndGet();
                ctx.flush();
            }
        });
        NettyUpstreamClient upstreamClient = new NettyUpstreamClient(
                1000, 5000, new LongLivedRegistry(), new StreamAdmission(), null);
        EmbeddedChannel upstream = new EmbeddedChannel(new NettyUpstreamResponseHandler(upstreamClient));
        try {
            ChannelHandlerContext clientCtx = captureContext(client);
            NettyUpstreamExchange exchange = new NettyUpstreamExchange(
                    clientCtx, null, upstream, new CompletableFuture<>(),
                    System.nanoTime(), "http://127.0.0.1:8080/stream", InboundBodyPipe.empty(1024));
            exchange.inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/stream");
            upstream.attr(NettyUpstreamClient.EXCHANGE).set(exchange);

            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            DefaultHttpContent part1 = new DefaultHttpContent(Unpooled.copiedBuffer("aaa", StandardCharsets.UTF_8));
            DefaultHttpContent part2 = new DefaultHttpContent(Unpooled.copiedBuffer("bbb", StandardCharsets.UTF_8));

            // 模拟同一次读循环送入头 + 2 块非末块，结束后触发一次 channelReadComplete 合并 flush
            upstream.writeInbound(head, part1, part2);
            client.runPendingTasks();

            assertEquals(1, flushCount.get(), "批读内的多个非末块应在 channelReadComplete 合并为 1 次 flush");
            assertNotNull(client.readOutbound());
            HttpContent out1 = assertInstanceOf(HttpContent.class, client.readOutbound());
            HttpContent out2 = assertInstanceOf(HttpContent.class, client.readOutbound());
            assertEquals("aaa", out1.content().toString(StandardCharsets.UTF_8));
            assertEquals("bbb", out2.content().toString(StandardCharsets.UTF_8));
            out1.release();
            out2.release();
        } finally {
            upstreamClient.close();
            upstream.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    private static HttpContent content(String text, boolean last) {
        ByteBuf buf = Unpooled.copiedBuffer(text, StandardCharsets.UTF_8);
        return last ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
    }

    private static ChannelHandlerContext captureContext(EmbeddedChannel channel) {
        final ChannelHandlerContext[] holder = new ChannelHandlerContext[1];
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void handlerAdded(ChannelHandlerContext ctx) {
                holder[0] = ctx;
            }
        });
        assertNotNull(holder[0]);
        return holder[0];
    }
}
