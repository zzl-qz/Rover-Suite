package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayOptions;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.util.ReferenceCountUtil;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * HTTP/2 与 gRPC 热路径优化单元测试：覆盖流控窗口配置、ParsedTarget 解析、
 * 空体单帧编码、小响应单次 flush 合并、非末块零包装透传及 channelReadComplete 合并 flush。
 */
class Http2HotPathOptimizationTest {

    @Test
    void clientFrameCodecConfiguresExpandedFlowWindowAndLimits() {
        Http2FrameCodec codec = NettyHttp2UpstreamClient.buildClientFrameCodec();
        EmbeddedChannel channel = new EmbeddedChannel(codec);
        try {
            Http2Settings sent = codec.encoder().pollSentSettings();
            assertEquals(1024 * 1024, sent.initialWindowSize());
            assertEquals(65_536, sent.maxFrameSize());
            assertEquals(1024L, sent.maxConcurrentStreams());
            assertTrue(NettyHttp2UpstreamClient.SHARED_CLIENT_CODEC.isSharable());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void parseTargetSupportsAllHttp2AndGrpcSchemesWithoutUriAllocationOnFastPath() {
        ParsedTarget h2c = NettyHttp2UpstreamClient.parseTarget("h2c://127.0.0.1:9090/h2/items?page=1");
        assertEquals("127.0.0.1", h2c.host());
        assertEquals(9090, h2c.port());
        assertFalse(h2c.tls());
        assertEquals("/h2/items?page=1", h2c.requestUri());

        ParsedTarget h2Default = NettyHttp2UpstreamClient.parseTarget("h2://api.example.com/v1");
        assertEquals("api.example.com", h2Default.host());
        assertEquals(443, h2Default.port());
        assertTrue(h2Default.tls());
        assertEquals("/v1", h2Default.requestUri());

        ParsedTarget grpc = NettyHttp2UpstreamClient.parseTarget("grpc://127.0.0.1:50051/demo.Echo/Say");
        assertEquals("127.0.0.1", grpc.host());
        assertEquals(50051, grpc.port());
        assertFalse(grpc.tls());
        assertEquals("/demo.Echo/Say", grpc.requestUri());

        ParsedTarget grpcs = NettyHttp2UpstreamClient.parseTarget("grpcs://grpc.example.com/demo.Echo/Say");
        assertEquals("grpc.example.com", grpcs.host());
        assertEquals(443, grpcs.port());
        assertTrue(grpcs.tls());

        ParsedTarget upper = NettyHttp2UpstreamClient.parseTarget("GRPCS://[::1]:9443/svc");
        assertEquals("[::1]", upper.host());
        assertEquals(9443, upper.port());
        assertTrue(upper.tls());
        assertEquals("/svc", upper.requestUri());

        assertThrows(IllegalArgumentException.class,
                () -> NettyHttp2UpstreamClient.parseTarget("ftp://127.0.0.1:21/file"));
        assertThrows(IllegalArgumentException.class,
                () -> NettyHttp2UpstreamClient.parseTarget("h2c:///missing-host"));
        assertThrows(IllegalArgumentException.class,
                () -> NettyHttp2UpstreamClient.parseTarget("not-a-valid-url"));
        assertThrows(NullPointerException.class,
                () -> NettyHttp2UpstreamClient.parseTarget(null));
    }

    @Test
    void emptyBodyRequestEncodesToSingleHeadersEndStreamFrameWithZeroDataFrames() {
        EmbeddedChannel clientChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        EmbeddedChannel encoderChannel = new EmbeddedChannel(NettyHttp2UpstreamClient.SHARED_CLIENT_CODEC);
        try {
            DefaultHttpRequest getReq = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ping");
            getReq.headers().set(HttpHeaderNames.HOST, "gw.local");
            getReq.headers().set("X-Trace-Tag", "fast");
            assertTrue(NettyHttp2StreamHandler.isEmptyHttp2Request(getReq, false));
            assertFalse(NettyHttp2StreamHandler.isEmptyHttp2Request(getReq, true));

            DefaultHttpRequest postZero = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/zero");
            postZero.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            assertTrue(NettyHttp2StreamHandler.isEmptyHttp2Request(postZero, false));

            DefaultHttpRequest postChunked = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/stream");
            postChunked.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            assertFalse(NettyHttp2StreamHandler.isEmptyHttp2Request(postChunked, false));

            ParsedTarget target = NettyHttp2UpstreamClient.parseTarget("h2://backend.example.com/ping?a=1");
            DefaultFullHttpRequest outbound = NettyHttp2StreamHandler.buildHttp2EmptyOutboundRequest(
                    clientChannel.pipeline().firstContext(), getReq, target, null);
            assertEquals("backend.example.com", outbound.headers().get(HttpHeaderNames.HOST));
            assertEquals("/ping?a=1", outbound.uri());
            assertEquals("fast", outbound.headers().get("X-Trace-Tag"));

            assertTrue(encoderChannel.writeOutbound(outbound));
            List<Object> frames = new ArrayList<>();
            Object frame;
            while ((frame = encoderChannel.readOutbound()) != null) {
                frames.add(frame);
            }
            assertEquals(1, frames.size(), "空体请求应只发出 1 个 HEADERS(END_STREAM) 帧");
            Http2HeadersFrame headersFrame = assertInstanceOf(Http2HeadersFrame.class, frames.get(0));
            assertTrue(headersFrame.isEndStream());
            assertEquals("GET", headersFrame.headers().method().toString());
            assertEquals("/ping?a=1", headersFrame.headers().path().toString());
            assertEquals("backend.example.com", headersFrame.headers().authority().toString());
            assertFalse(frames.stream().anyMatch(Http2DataFrame.class::isInstance));
        } finally {
            encoderChannel.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
        }
    }

    @Test
    void streamHandlerMergesSmallResponseLastChunkIntoSingleFlushAndPreservesTrailers() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new FlushCountingHandler(flushCount),
                new ChannelInboundHandlerAdapter());
        EmbeddedChannel upstreamStream = new EmbeddedChannel();
        try {
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/small");
            CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
            NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                    clientChannel.pipeline().lastContext(), inbound, "h2c://127.0.0.1:8080/small",
                    NettyHttp2UpstreamClient.parseTarget("h2c://127.0.0.1:8080/small"),
                    InboundBodyPipe.empty(1024), true, false, ProxyOptions.NONE, 0, System.nanoTime(), result);
            upstreamStream.pipeline().addLast(new NettyHttp2StreamHandler(client, exchange));

            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            head.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain");
            DefaultLastHttpContent bodyWithTrailers = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("hello-merged", StandardCharsets.UTF_8));
            bodyWithTrailers.trailingHeaders().set("x-trailer-ok", "yes");
            bodyWithTrailers.trailingHeaders().set(HttpHeaderNames.CONNECTION, "keep-alive");

            upstreamStream.writeInbound(head, bodyWithTrailers);

            assertEquals(1, flushCount.get(), "小响应 HEADERS + 末块应合并为单次 flush");
            assertTrue(result.isDone());
            assertEquals(200, result.join().statusCode());

            Object first = clientChannel.readOutbound();
            Object second = clientChannel.readOutbound();
            Object third = clientChannel.readOutbound();
            try {
                assertInstanceOf(HttpResponse.class, first);
                LastHttpContent last = assertInstanceOf(LastHttpContent.class, second);
                assertEquals("hello-merged", last.content().toString(StandardCharsets.UTF_8));
                assertEquals("yes", last.trailingHeaders().get("x-trailer-ok"));
                assertFalse(last.trailingHeaders().contains(HttpHeaderNames.CONNECTION));
                assertEquals(null, third, "不应拆出额外的 EMPTY_LAST_CONTENT");
            } finally {
                ReferenceCountUtil.release(first);
                ReferenceCountUtil.release(second);
            }
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    @Test
    void streamHandlerPassesThroughNonLastChunksWithReadCompleteCoalescedFlush() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new FlushCountingHandler(flushCount),
                new ChannelInboundHandlerAdapter());
        EmbeddedChannel upstreamStream = new EmbeddedChannel();
        try {
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/chunks");
            CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
            NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                    clientChannel.pipeline().lastContext(), inbound, "h2c://127.0.0.1:8080/chunks",
                    NettyHttp2UpstreamClient.parseTarget("h2c://127.0.0.1:8080/chunks"),
                    InboundBodyPipe.empty(1024), true, false, ProxyOptions.NONE, 0, System.nanoTime(), result);
            upstreamStream.pipeline().addLast(new NettyHttp2StreamHandler(client, exchange));

            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            DefaultHttpContent c1 = new DefaultHttpContent(Unpooled.copiedBuffer("part1-", StandardCharsets.UTF_8));
            DefaultHttpContent c2 = new DefaultHttpContent(Unpooled.copiedBuffer("part2-", StandardCharsets.UTF_8));
            upstreamStream.writeInbound(head, c1, c2);

            assertEquals(1, flushCount.get(), "同批多个非末块应在 channelReadComplete 合并为 1 次 flush");

            DefaultLastHttpContent c3 = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("part3", StandardCharsets.UTF_8));
            upstreamStream.writeInbound(c3);

            assertEquals(2, flushCount.get(), "末块写入触发第 2 次 flush，channelReadComplete 不重复 flush");
            assertTrue(result.isDone());

            Object outHead = clientChannel.readOutbound();
            Object out1 = clientChannel.readOutbound();
            Object out2 = clientChannel.readOutbound();
            Object out3 = clientChannel.readOutbound();
            try {
                assertInstanceOf(HttpResponse.class, outHead);
                assertSame(c1, out1, "非末块应直接 retain 透传，避免重新包装 DefaultHttpContent");
                assertSame(c2, out2);
                LastHttpContent outLast = assertInstanceOf(LastHttpContent.class, out3);
                String combined = ((HttpContent) out1).content().toString(StandardCharsets.UTF_8)
                        + ((HttpContent) out2).content().toString(StandardCharsets.UTF_8)
                        + outLast.content().toString(StandardCharsets.UTF_8);
                assertEquals("part1-part2-part3", combined);
            } finally {
                ReferenceCountUtil.release(outHead);
                ReferenceCountUtil.release(out1);
                ReferenceCountUtil.release(out2);
                ReferenceCountUtil.release(out3);
            }
            assertEquals(0, c1.refCnt());
            assertEquals(0, c2.refCnt());
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    @Test
    void streamHandlerPreservesTrailersOnlyFullHttpResponse() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new FlushCountingHandler(flushCount),
                new ChannelInboundHandlerAdapter());
        EmbeddedChannel upstreamStream = new EmbeddedChannel();
        try {
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/svc/M");
            inbound.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_GRPC);
            CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
            NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                    clientChannel.pipeline().lastContext(), inbound, "grpc://127.0.0.1:8080/svc/M",
                    NettyHttp2UpstreamClient.parseTarget("grpc://127.0.0.1:8080/svc/M"),
                    InboundBodyPipe.empty(1024), true, true, ProxyOptions.NONE, 0, System.nanoTime(), result);
            upstreamStream.pipeline().addLast(new NettyHttp2StreamHandler(client, exchange));

            DefaultFullHttpResponse trailersOnly = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
            trailersOnly.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_GRPC);
            trailersOnly.headers().set(HttpConstants.GRPC_STATUS_HEADER, "7");
            upstreamStream.writeInbound(trailersOnly);

            assertEquals(1, flushCount.get());
            assertTrue(result.isDone());
            FullHttpResponse written = assertInstanceOf(FullHttpResponse.class, clientChannel.readOutbound());
            try {
                assertEquals("7", written.headers().get(HttpConstants.GRPC_STATUS_HEADER));
                assertEquals(0, written.content().readableBytes());
            } finally {
                written.release();
            }
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    private static final class FlushCountingHandler extends ChannelOutboundHandlerAdapter {
        private final AtomicInteger flushes;

        FlushCountingHandler(AtomicInteger flushes) {
            this.flushes = flushes;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ctx.write(msg, promise);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            flushes.incrementAndGet();
            ctx.flush();
        }
    }
}
