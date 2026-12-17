package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.tls.GatewayAlpnHandler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * HTTP/2 与 gRPC Wave 2 热路径优化单元测试：覆盖原生 {@link Http2HeadersFrame}/{@link Http2DataFrame} 直发直收、
 * 零分配子流 {@link RecvByteBufAllocator}、{@code voidPromise()}、出/入站 flush 合并、
 * Trailers / Trailers-Only / 1xx / RST_STREAM 处理。
 */
class Http2HotPathOptimizationTest {

    @Test
    void clientFrameCodecConfiguresExpandedFlowWindowAndZeroAllocStreamAllocator() {
        Http2FrameCodec codec = NettyHttp2UpstreamClient.buildClientFrameCodec();
        EmbeddedChannel channel = new EmbeddedChannel(codec);
        try {
            Http2Settings sent = codec.encoder().pollSentSettings();
            assertEquals(1024 * 1024, sent.initialWindowSize());
            assertEquals(65_536, sent.maxFrameSize());
            assertEquals(1024L, sent.maxConcurrentStreams());

            RecvByteBufAllocator allocator = GatewayAlpnHandler.STREAM_RECV_ALLOCATOR;
            RecvByteBufAllocator.Handle h1 = allocator.newHandle();
            RecvByteBufAllocator.Handle h2 = allocator.newHandle();
            assertInstanceOf(RecvByteBufAllocator.ExtendedHandle.class, h1);
            assertSame(h1, h2, "子流 RecvByteBufAllocator 必须复用全局无状态单例 ExtendedHandle");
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
    void directOutboundHeadersBuildLowercaseRfc7540HeadersAndEmptyBodyDetection() {
        EmbeddedChannel clientChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultHttpRequest getReq = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ping");
            getReq.headers().set(HttpHeaderNames.HOST, "gw.local");
            getReq.headers().set("Content-Type", "application/json");
            getReq.headers().set("Authorization", "Bearer tok");
            getReq.headers().set("X-Trace-Tag", "fast");
            getReq.headers().set(HttpHeaderNames.CONNECTION, "keep-alive");
            getReq.headers().set("Proxy-Connection", "keep-alive");
            getReq.headers().set("HTTP2-Settings", "AAMAAABk");
            getReq.headers().set(HttpHeaderNames.TE, "gzip");
            getReq.headers().set("x-http2-stream-id", "99");

            assertTrue(NettyHttp2StreamHandler.isEmptyHttp2Request(getReq, false));
            assertFalse(NettyHttp2StreamHandler.isEmptyHttp2Request(getReq, true));

            DefaultHttpRequest postZero = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/zero");
            postZero.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            assertTrue(NettyHttp2StreamHandler.isEmptyHttp2Request(postZero, false));

            DefaultHttpRequest postChunked = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/stream");
            postChunked.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            assertFalse(NettyHttp2StreamHandler.isEmptyHttp2Request(postChunked, false));

            ParsedTarget target = NettyHttp2UpstreamClient.parseTarget("h2://backend.example.com/ping?a=1");
            Http2Headers out = NettyHttp2StreamHandler.buildHttp2OutboundHeaders(
                    clientChannel.pipeline().firstContext(), getReq, target, null, false);

            assertEquals("GET", out.method().toString());
            assertEquals("https", out.scheme().toString());
            assertEquals("backend.example.com", out.authority().toString());
            assertEquals("/ping?a=1", out.path().toString());
            assertEquals("application/json", out.get("content-type").toString());
            assertEquals("Bearer tok", out.get("authorization").toString());
            assertEquals("fast", out.get("x-trace-tag").toString());
            assertEquals("gw.local", out.get("x-forwarded-host").toString());
            assertNotNull(out.get("x-request-id"));
            assertNull(out.get("host"));
            assertNull(out.get("connection"));
            assertNull(out.get("proxy-connection"));
            assertNull(out.get("http2-settings"));
            assertNull(out.get("te"), "非 trailers 的 TE 头必须被过滤");
            assertNull(out.get("x-http2-stream-id"));

            // 验证全部头名均严格为全小写（RFC 7540 §8.1.2）
            out.forEach(e -> {
                String key = e.getKey().toString();
                assertEquals(key.toLowerCase(), key, "HTTP/2 出站头名必须全小写: " + key);
            });

            // 常见混合大小写头应零分配命中共享 AsciiString 常量
            assertSame(HttpHeaderNames.CONTENT_TYPE, NettyHttp2StreamHandler.toLowerCaseHeaderName("Content-Type"));
            assertSame(HttpHeaderNames.AUTHORIZATION, NettyHttp2StreamHandler.toLowerCaseHeaderName("Authorization"));
            String alreadyLower = "x-already-lower";
            assertSame(alreadyLower, NettyHttp2StreamHandler.toLowerCaseHeaderName(alreadyLower));

            // gRPC 请求强制携带 te: trailers
            Http2Headers grpcOut = NettyHttp2StreamHandler.buildHttp2OutboundHeaders(
                    clientChannel.pipeline().firstContext(), getReq, target, null, true);
            assertEquals("trailers", grpcOut.get("te").toString());
            assertSame(GatewayAlpnHandler.TE_TRAILERS, grpcOut.get(HttpHeaderNames.TE));

            // 入站 HTTP/2 全小写 AsciiString 头 O(1) 透传 + 预编译 gRPC 常量复用
            GatewayAlpnHandler.LowercaseTrackingHttpHeaders tracked =
                    GatewayAlpnHandler.newLowercaseTrackingHeaders(4);
            AsciiString passthroughKey = AsciiString.cached("x-h2-fast-key");
            tracked.addTrustedLowercase(HttpHeaderNames.CONTENT_TYPE, new String("application/grpc"));
            tracked.addTrustedLowercase(passthroughKey, AsciiString.cached("val-1"));
            tracked.finishTrustedWrite();
            DefaultHttpRequest h2Inbound = new DefaultHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/svc/Call", tracked);
            assertTrue(NettyHttp2UpstreamClient.isGrpcRequestFast(h2Inbound));
            Http2Headers fastOut = NettyHttp2StreamHandler.buildHttp2OutboundHeaders(
                    clientChannel.pipeline().firstContext(), h2Inbound, target, null, true);
            assertSame(GatewayAlpnHandler.CONTENT_TYPE_GRPC, fastOut.get(HttpHeaderNames.CONTENT_TYPE));
            assertSame(GatewayAlpnHandler.TE_TRAILERS, fastOut.get(HttpHeaderNames.TE));
            CharSequence outboundFastKey = null;
            for (java.util.Map.Entry<CharSequence, CharSequence> e : fastOut) {
                if (passthroughKey.contentEquals(e.getKey())) {
                    outboundFastKey = e.getKey();
                    break;
                }
            }
            assertSame(passthroughKey, outboundFastKey, "已校验全小写 AsciiString 头名应直接 O(1) 原样透传");

            // 若过滤器/插件中途注入混合大小写头，自动退回小写规范化，保证 RFC 7540 合规
            h2Inbound.headers().set("X-Plugin-Mixed", "ok");
            assertFalse(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(h2Inbound.headers()));
            Http2Headers safeOut = NettyHttp2StreamHandler.buildHttp2OutboundHeaders(
                    clientChannel.pipeline().firstContext(), h2Inbound, target, null, true);
            assertEquals("ok", safeOut.get("x-plugin-mixed").toString());
            assertNull(safeOut.get("X-Plugin-Mixed"));
        } finally {
            clientChannel.finishAndReleaseAll();
        }
    }

    @Test
    void outboundBodyStreamingWritesDirectHttp2FramesWithVoidPromiseAndCoalescedFlush() {
        AtomicInteger flushes = new AtomicInteger();
        AtomicInteger nonVoidPromises = new AtomicInteger();
        EmbeddedChannel stream = new EmbeddedChannel(new WriteTrackingHandler(flushes, nonVoidPromises));
        EmbeddedChannel clientChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
            NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                    clientChannel.pipeline().firstContext(), inbound, "h2c://127.0.0.1:8080/upload",
                    NettyHttp2UpstreamClient.parseTarget("h2c://127.0.0.1:8080/upload"),
                    InboundBodyPipe.empty(1024), true, false, ProxyOptions.NONE, 0,
                    System.nanoTime(), new CompletableFuture<>());

            DefaultHttpContent c1 = new DefaultHttpContent(Unpooled.copiedBuffer("abc-", StandardCharsets.UTF_8));
            DefaultHttpContent c2 = new DefaultHttpContent(Unpooled.copiedBuffer("def-", StandardCharsets.UTF_8));
            NettyHttp2StreamHandler.writeOutboundChunkOnEventLoop(exchange, stream, c1, 64 * 1024);
            NettyHttp2StreamHandler.writeOutboundChunkOnEventLoop(exchange, stream, c2, 64 * 1024);
            assertEquals(0, flushes.get(), "未达阈值且未到 readComplete 时不应提前 flush");

            NettyHttp2StreamHandler.flushOutboundIfPending(exchange, stream);
            assertEquals(1, flushes.get(), "channelReadComplete 对应 flushSink 应合并刷出 1 次");

            DefaultLastHttpContent lastWithTrailers = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("end", StandardCharsets.UTF_8));
            lastWithTrailers.trailingHeaders().set("X-Req-Trailer", "ok");
            lastWithTrailers.trailingHeaders().set(HttpHeaderNames.CONNECTION, "close");
            NettyHttp2StreamHandler.writeOutboundChunkOnEventLoop(exchange, stream, lastWithTrailers, 64 * 1024);

            assertEquals(2, flushes.get(), "末块与请求 trailers 应合并 1 次 flush");
            assertEquals(0, nonVoidPromises.get(), "出站所有 DATA/HEADERS 帧均应复用 voidPromise()");

            Http2DataFrame f1 = assertInstanceOf(Http2DataFrame.class, stream.readOutbound());
            Http2DataFrame f2 = assertInstanceOf(Http2DataFrame.class, stream.readOutbound());
            Http2DataFrame f3 = assertInstanceOf(Http2DataFrame.class, stream.readOutbound());
            Http2HeadersFrame f4 = assertInstanceOf(Http2HeadersFrame.class, stream.readOutbound());
            try {
                assertFalse(f1.isEndStream());
                assertEquals("abc-", f1.content().toString(StandardCharsets.UTF_8));
                assertFalse(f2.isEndStream());
                assertEquals("def-", f2.content().toString(StandardCharsets.UTF_8));
                assertFalse(f3.isEndStream());
                assertEquals("end", f3.content().toString(StandardCharsets.UTF_8));
                assertTrue(f4.isEndStream());
                assertEquals("ok", f4.headers().get("x-req-trailer").toString());
                assertNull(f4.headers().get("connection"));
            } finally {
                f1.release();
                f2.release();
                f3.release();
            }
            assertEquals(0, c1.refCnt());
            assertEquals(0, c2.refCnt());
        } finally {
            stream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
        }
    }

    @Test
    void streamHandlerCoalescesDirectHttp2UnaryResponseAndUsesVoidPromise() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        AtomicInteger nonVoidPromises = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new WriteTrackingHandler(flushCount, nonVoidPromises),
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

            Http2Headers h100 = new DefaultHttp2Headers().status("100");
            Http2Headers h200 = new DefaultHttp2Headers().status("200").set("content-type", "text/plain");
            DefaultHttp2DataFrame data = new DefaultHttp2DataFrame(
                    Unpooled.copiedBuffer("hello-direct", StandardCharsets.UTF_8), true);

            upstreamStream.writeInbound(
                    new DefaultHttp2HeadersFrame(h100, false),
                    new DefaultHttp2HeadersFrame(h200, false),
                    data);

            assertEquals(1, flushCount.get(), "同批 HEADERS + 末帧 DATA 应合并为单次 flush");
            assertEquals(0, nonVoidPromises.get(), "回写客户端应全程复用 voidPromise()");
            assertTrue(result.isDone());
            assertEquals(200, result.join().statusCode());

            Object first = clientChannel.readOutbound();
            Object second = clientChannel.readOutbound();
            Object third = clientChannel.readOutbound();
            try {
                HttpResponse resp = assertInstanceOf(HttpResponse.class, first);
                assertEquals("text/plain", resp.headers().get(HttpHeaderNames.CONTENT_TYPE));
                LastHttpContent last = assertInstanceOf(LastHttpContent.class, second);
                assertEquals("hello-direct", last.content().toString(StandardCharsets.UTF_8));
                assertSame(EmptyHttpHeaders.INSTANCE, last.trailingHeaders());
                assertNull(third);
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
    void streamHandlerCoalescesUnaryGrpcFramesAndPreservesTrailers() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        AtomicInteger nonVoidPromises = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new WriteTrackingHandler(flushCount, nonVoidPromises),
                new ChannelInboundHandlerAdapter());
        EmbeddedChannel upstreamStream = new EmbeddedChannel();
        try {
            DefaultHttpRequest inbound = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/svc/Unary");
            inbound.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_GRPC);
            CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
            NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                    clientChannel.pipeline().lastContext(), inbound, "grpc://127.0.0.1:8080/svc/Unary",
                    NettyHttp2UpstreamClient.parseTarget("grpc://127.0.0.1:8080/svc/Unary"),
                    InboundBodyPipe.empty(1024), true, true, ProxyOptions.NONE, 0, System.nanoTime(), result);
            upstreamStream.pipeline().addLast(new NettyHttp2StreamHandler(client, exchange));

            Http2Headers init = new DefaultHttp2Headers()
                    .status("200")
                    .set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_GRPC);
            DefaultHttp2DataFrame data = new DefaultHttp2DataFrame(
                    Unpooled.copiedBuffer("grpc-payload", StandardCharsets.UTF_8), false);
            Http2Headers trailers = new DefaultHttp2Headers()
                    .set(GatewayAlpnHandler.GRPC_STATUS_HEADER, "0")
                    .set(GatewayAlpnHandler.GRPC_MESSAGE_HEADER, "ok")
                    .set(AsciiString.cached("x-trailer-ok"), "yes")
                    .set(HttpHeaderNames.CONNECTION, "keep-alive");

            upstreamStream.writeInbound(
                    new DefaultHttp2HeadersFrame(init, false),
                    data,
                    new DefaultHttp2HeadersFrame(trailers, true));

            assertEquals(1, flushCount.get(), "同批 gRPC HEADERS + DATA + TRAILERS 应合并为 1 次 flush");
            assertEquals(0, nonVoidPromises.get());
            assertTrue(result.isDone());
            assertEquals(200, result.join().statusCode());

            Object outHead = clientChannel.readOutbound();
            Object outBody = clientChannel.readOutbound();
            Object outTrailers = clientChannel.readOutbound();
            try {
                HttpResponse resp = assertInstanceOf(HttpResponse.class, outHead);
                assertTrue(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(resp.headers()));
                assertSame(GatewayAlpnHandler.CONTENT_TYPE_GRPC,
                        resp.headers().valueCharSequenceIterator(HttpHeaderNames.CONTENT_TYPE).next());
                HttpContent bodyChunk = assertInstanceOf(HttpContent.class, outBody);
                assertEquals("grpc-payload", bodyChunk.content().toString(StandardCharsets.UTF_8));
                LastHttpContent last = assertInstanceOf(LastHttpContent.class, outTrailers);
                assertTrue(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(last.trailingHeaders()));
                assertSame(GatewayAlpnHandler.GRPC_STATUS_OK,
                        last.trailingHeaders().valueCharSequenceIterator(GatewayAlpnHandler.GRPC_STATUS_HEADER).next());
                assertEquals("0", last.trailingHeaders().get(HttpConstants.GRPC_STATUS_HEADER));
                assertEquals("ok", last.trailingHeaders().get(HttpConstants.GRPC_MESSAGE_HEADER));
                assertEquals("yes", last.trailingHeaders().get("x-trailer-ok"));
                assertFalse(last.trailingHeaders().contains(HttpHeaderNames.CONNECTION));
            } finally {
                ReferenceCountUtil.release(outHead);
                ReferenceCountUtil.release(outBody);
                ReferenceCountUtil.release(outTrailers);
            }
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    @Test
    void streamHandlerPassesThroughMultiChunkDataWithReadCompleteCoalescedFlush() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        AtomicInteger nonVoidPromises = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new WriteTrackingHandler(flushCount, nonVoidPromises),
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

            ByteBuf b1 = Unpooled.copiedBuffer("part1-", StandardCharsets.UTF_8);
            ByteBuf b2 = Unpooled.copiedBuffer("part2-", StandardCharsets.UTF_8);
            upstreamStream.writeInbound(
                    new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("200"), false),
                    new DefaultHttp2DataFrame(b1, false),
                    new DefaultHttp2DataFrame(b2, false));

            assertEquals(1, flushCount.get(), "同批多个非末块 DATA 应在 channelReadComplete 合并为 1 次 flush");

            ByteBuf b3 = Unpooled.copiedBuffer("part3", StandardCharsets.UTF_8);
            upstreamStream.writeInbound(new DefaultHttp2DataFrame(b3, true));

            assertEquals(2, flushCount.get(), "末块写入触发第 2 次 flush，channelReadComplete 不重复 flush");
            assertEquals(0, nonVoidPromises.get());
            assertTrue(result.isDone());

            Object outHead = clientChannel.readOutbound();
            Object out1 = clientChannel.readOutbound();
            Object out2 = clientChannel.readOutbound();
            Object out3 = clientChannel.readOutbound();
            try {
                assertInstanceOf(HttpResponse.class, outHead);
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
            assertEquals(0, b1.refCnt());
            assertEquals(0, b2.refCnt());
            assertEquals(0, b3.refCnt());
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    @Test
    void streamHandlerPreservesTrailersOnlyResponseAndHandlesRstStream() {
        NettyHttp2UpstreamClient client = new NettyHttp2UpstreamClient(1000, 3000, GatewayOptions.defaults());
        AtomicInteger flushCount = new AtomicInteger();
        AtomicInteger nonVoidPromises = new AtomicInteger();
        EmbeddedChannel clientChannel = new EmbeddedChannel(
                new WriteTrackingHandler(flushCount, nonVoidPromises),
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

            Http2Headers trailersOnly = new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", HttpConstants.MEDIA_TYPE_GRPC)
                    .set(HttpConstants.GRPC_STATUS_HEADER, "7");
            upstreamStream.writeInbound(new DefaultHttp2HeadersFrame(trailersOnly, true));

            assertEquals(1, flushCount.get());
            assertEquals(0, nonVoidPromises.get());
            assertTrue(result.isDone());
            FullHttpResponse written = assertInstanceOf(FullHttpResponse.class, clientChannel.readOutbound());
            try {
                assertEquals("7", written.headers().get(HttpConstants.GRPC_STATUS_HEADER));
                assertEquals(0, written.content().readableBytes());
                assertSame(EmptyHttpHeaders.INSTANCE, written.trailingHeaders());
            } finally {
                written.release();
            }

            // 验证上游 RST_STREAM 触发失败收尾并返回 502
            EmbeddedChannel rstClient = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            EmbeddedChannel rstUpstream = new EmbeddedChannel();
            try {
                CompletableFuture<HttpProxyClient.ProxyResult> rstResult = new CompletableFuture<>();
                NettyHttp2StreamHandler.StreamExchange rstExchange = new NettyHttp2StreamHandler.StreamExchange(
                        rstClient.pipeline().firstContext(), inbound, "h2c://127.0.0.1:8080/rst",
                        NettyHttp2UpstreamClient.parseTarget("h2c://127.0.0.1:8080/rst"),
                        InboundBodyPipe.empty(1024), true, false, ProxyOptions.NONE, 0,
                        System.nanoTime(), rstResult);
                rstUpstream.pipeline().addLast(new NettyHttp2StreamHandler(client, rstExchange));
                rstUpstream.writeInbound(new DefaultHttp2ResetFrame(Http2Error.INTERNAL_ERROR));
                assertTrue(rstResult.isDone());
                assertEquals(502, rstResult.join().statusCode());
            } finally {
                rstUpstream.finishAndReleaseAll();
                rstClient.finishAndReleaseAll();
            }
        } finally {
            upstreamStream.finishAndReleaseAll();
            clientChannel.finishAndReleaseAll();
            client.close();
        }
    }

    private static final class WriteTrackingHandler extends ChannelOutboundHandlerAdapter {
        private final AtomicInteger flushes;
        private final AtomicInteger nonVoidPromises;

        WriteTrackingHandler(AtomicInteger flushes, AtomicInteger nonVoidPromises) {
            this.flushes = flushes;
            this.nonVoidPromises = nonVoidPromises;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (!promise.isVoid()) {
                nonVoidPromises.incrementAndGet();
            }
            ctx.write(msg, promise);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            flushes.incrementAndGet();
            ctx.flush();
        }
    }
}
