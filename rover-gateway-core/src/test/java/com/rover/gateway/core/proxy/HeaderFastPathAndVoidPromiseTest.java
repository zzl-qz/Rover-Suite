package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AsciiString;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 验证 Wave 2 响应头零重验、{@link EmptyHttpHeaders#INSTANCE} 复用、
 * 动态头 CR/LF 防注入守卫 + {@link AsciiString} 有界缓存，以及 {@code voidPromise()} 零 Promise 分配。
 */
class HeaderFastPathAndVoidPromiseTest {

    @Test
    void emptyTrailersReuseEmptyHttpHeadersSingleton() {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            ChannelHandlerContext ctx = channel.pipeline().firstContext();
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ping");
            inbound.headers().set(HttpHeaderNames.HOST, "gw.local:8080");

            DefaultFullHttpRequest outbound = ProxyHeaderSupport.buildEmptyOutboundRequest(
                    ctx, inbound, URI.create("http://127.0.0.1:9090/ping"), 9090, null);
            try {
                assertSame(EmptyHttpHeaders.INSTANCE, outbound.trailingHeaders(),
                        "空体出站请求应复用 EmptyHttpHeaders.INSTANCE");
            } finally {
                outbound.release();
            }

            DefaultFullHttpResponse fullResp = ProxyHeaderSupport.newUnvalidatedFullResponse(
                    HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
            try {
                assertSame(EmptyHttpHeaders.INSTANCE, fullResp.trailingHeaders(),
                        "免重验整包响应应复用 EmptyHttpHeaders.INSTANCE");
            } finally {
                fullResp.release();
            }

            LastHttpContent lastContent = ProxyHeaderSupport.copyLastContent(
                    null, Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8));
            try {
                assertSame(EmptyHttpHeaders.INSTANCE, lastContent.trailingHeaders(),
                        "无 trailingHeaders 的末块应复用 EmptyHttpHeaders.INSTANCE");
            } finally {
                lastContent.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void applyResponseHeaderOpsCachesAsciiStringAndRejectsCrlfInjection() {
        HttpHeaders headers = DefaultHttpHeadersFactory.headersFactory().withValidation(false).newHeaders();
        List<ResponseHeaderOp> validOps = List.of(
                ResponseHeaderOp.set("X-Wave2-Tag", "fast-ascii"),
                ResponseHeaderOp.add("X-Wave2-Multi", "v1"));
        ProxyHeaderSupport.applyResponseHeaderOps(headers, validOps);

        assertEquals("fast-ascii", headers.get("X-Wave2-Tag"));
        assertEquals("v1", headers.get("X-Wave2-Multi"));

        CharSequence cachedName = ProxyHeaderSupport.trustedHeaderName("X-Wave2-Tag");
        CharSequence cachedValue = ProxyHeaderSupport.trustedHeaderValue("fast-ascii");
        assertInstanceOf(AsciiString.class, cachedName);
        assertInstanceOf(AsciiString.class, cachedValue);
        assertSame(cachedName, ProxyHeaderSupport.trustedHeaderName("X-Wave2-Tag"));
        assertSame(cachedValue, ProxyHeaderSupport.trustedHeaderValue("fast-ascii"));

        // 校验动态头名/头值的 CR/LF/NUL/冒号防注入守卫
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.set("X-Inject", "good\r\nSet-Cookie: pwn=1"))));
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.add("X-Inject", "line1\nline2"))));
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.set("X-Inject", "null\0byte"))));
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.set("Bad:Name", "ok"))));
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.set("Bad Name", "ok"))));
        assertThrows(IllegalArgumentException.class, () -> ProxyHeaderSupport.applyResponseHeaderOps(
                headers, List.of(ResponseHeaderOp.set("Bad\rName", "ok"))));
    }

    @Test
    void proxyHeaderSupportWritesUseVoidPromise() {
        AtomicInteger totalWrites = new AtomicInteger();
        AtomicInteger voidWrites = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                totalWrites.incrementAndGet();
                if (promise.isVoid()) {
                    voidWrites.incrementAndGet();
                }
                ctx.write(msg, promise);
            }
        });
        final ChannelHandlerContext[] holder = new ChannelHandlerContext[1];
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void handlerAdded(ChannelHandlerContext ctx) {
                holder[0] = ctx;
            }
        });
        try {
            assertNotNull(holder[0]);
            DefaultHttpResponse upstream = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            upstream.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 2);
            ProxyHeaderSupport.writeNettyResponseHeaders(holder[0], upstream, false, List.of());
            ProxyHeaderSupport.writeFinalOnEventLoop(
                    holder[0],
                    ProxyHeaderSupport.copyLastContent(null, Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8)),
                    null);
            channel.runPendingTasks();

            assertEquals(2, totalWrites.get());
            assertEquals(2, voidWrites.get(), "不挂 listener 的响应头与末块写出应全部复用 voidPromise");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void inboundBodyPipeDeliversEmptyLastWhenConcurrentWithZeroByteDrainingChunk() throws Exception {
        InboundBodyPipe pipe = new InboundBodyPipe(1024);
        CountDownLatch enteredZeroChunk = new CountDownLatch(1);
        CountDownLatch releaseZeroChunk = new CountDownLatch(1);
        List<Boolean> lastFlags = new ArrayList<>();

        pipe.attach(chunk -> {
            boolean isLast = chunk instanceof LastHttpContent;
            chunk.release();
            if (!isLast) {
                enteredZeroChunk.countDown();
                try {
                    assertTrue(releaseZeroChunk.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            lastFlags.add(isLast);
        });

        Thread producer = new Thread(() -> pipe.offer(new DefaultHttpContent(Unpooled.EMPTY_BUFFER)), "zero-chunk");
        producer.start();
        assertTrue(enteredZeroChunk.await(5, TimeUnit.SECONDS));

        // 0 字节非末块仍在锁外排空时，并发到达 EMPTY_LAST_CONTENT 不得丢失流结束信号
        assertTrue(pipe.offer(LastHttpContent.EMPTY_LAST_CONTENT));
        releaseZeroChunk.countDown();
        producer.join(5_000);

        assertEquals(List.of(false, true), lastFlags, "并发 EMPTY_LAST_CONTENT 必须在 0 字节块后按序投递");
    }
}
