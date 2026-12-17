package com.rover.gateway.core.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.Unpooled;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.util.AsciiString;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link GatewayAlpnHandler} 在协商 {@code h2} 时放大流控窗口与复用全局 {@code @Sharable} 编解码器。
 */
class GatewayAlpnHandlerOptimizationTest {

    @Test
    void alpnH2ConfiguresExpandedWindowsAndSharesServerCodec() throws Exception {
        GatewayAlpnHandler alpn = new GatewayAlpnHandler(pipeline -> { }, stream -> { });
        EmbeddedChannel channel = new EmbeddedChannel(alpn);
        try {
            alpn.configurePipeline(channel.pipeline().context(alpn), ApplicationProtocolNames.HTTP_2);
            Http2FrameCodec frameCodec = channel.pipeline().get(Http2FrameCodec.class);
            assertNotNull(frameCodec);

            Http2Settings settings = frameCodec.encoder().pollSentSettings();
            assertNotNull(settings);
            assertEquals(GatewayAlpnHandler.INITIAL_STREAM_WINDOW_BYTES, settings.initialWindowSize());
            assertEquals(GatewayAlpnHandler.MAX_FRAME_SIZE_BYTES, settings.maxFrameSize());
            assertEquals(GatewayAlpnHandler.MAX_CONCURRENT_STREAMS, settings.maxConcurrentStreams());

            Http2Stream connStream = frameCodec.connection().connectionStream();
            int connWindow = frameCodec.connection().local().flowController().initialWindowSize(connStream);
            assertEquals(GatewayAlpnHandler.CONNECTION_WINDOW_BYTES, connWindow,
                    "入站 h2 ALPN 连接级流控窗口应放大至 4 MiB");
            assertTrue(GatewayAlpnHandler.SHARED_SERVER_CODEC.isSharable());
            RecvByteBufAllocator.Handle handle1 = GatewayAlpnHandler.STREAM_RECV_ALLOCATOR.newHandle();
            RecvByteBufAllocator.Handle handle2 = GatewayAlpnHandler.STREAM_RECV_ALLOCATOR.newHandle();
            assertInstanceOf(RecvByteBufAllocator.ExtendedHandle.class, handle1);
            assertSame(handle1, handle2, "入站 ALPN 子流应复用无状态零分配 ExtendedHandle 单例");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void sharedServerCodecEncodesResponsesTrailersAndTrailersOnlyDirectly() {
        EmbeddedChannel channel = new EmbeddedChannel(GatewayAlpnHandler.SHARED_SERVER_CODEC);
        try {
            // 1. 常规响应 + 带 Trailers 的末块（含混合大小写头与禁传头过滤）
            DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            head.headers().set("Content-Type", "application/grpc");
            head.headers().set(HttpHeaderNames.TRANSFER_ENCODING, "chunked");
            head.headers().set("X-Custom-Resp", "v1");
            assertTrue(channel.writeOutbound(head));

            DefaultLastHttpContent last = new DefaultLastHttpContent(
                    Unpooled.copiedBuffer("body", StandardCharsets.UTF_8));
            last.trailingHeaders().set("Grpc-Status", "0");
            last.trailingHeaders().set("X-Trailer-Tag", "ok");
            assertTrue(channel.writeOutbound(last));

            Http2HeadersFrame f1 = assertInstanceOf(Http2HeadersFrame.class, channel.readOutbound());
            Http2DataFrame f2 = assertInstanceOf(Http2DataFrame.class, channel.readOutbound());
            Http2HeadersFrame f3 = assertInstanceOf(Http2HeadersFrame.class, channel.readOutbound());
            try {
                assertFalse(f1.isEndStream());
                assertEquals("200", f1.headers().status().toString());
                assertEquals("application/grpc", f1.headers().get("content-type").toString());
                assertEquals("v1", f1.headers().get("x-custom-resp").toString());
                assertNull(f1.headers().get("transfer-encoding"));

                assertFalse(f2.isEndStream());
                assertEquals("body", f2.content().toString(StandardCharsets.UTF_8));

                assertTrue(f3.isEndStream());
                assertEquals("0", f3.headers().get("grpc-status").toString());
                assertEquals("ok", f3.headers().get("x-trailer-tag").toString());
            } finally {
                f2.release();
            }

            // 2. 单帧 Trailers-Only 响应
            DefaultFullHttpResponse trailersOnly = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
            trailersOnly.headers().set("content-type", "application/grpc");
            trailersOnly.headers().set("grpc-status", "7");
            assertTrue(channel.writeOutbound(trailersOnly));

            Http2HeadersFrame only = assertInstanceOf(Http2HeadersFrame.class, channel.readOutbound());
            assertTrue(only.isEndStream());
            assertEquals("7", only.headers().get("grpc-status").toString());
            assertSame(GatewayAlpnHandler.CONTENT_TYPE_GRPC, only.headers().get(HttpHeaderNames.CONTENT_TYPE));
            assertNull(channel.readOutbound());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void sharedServerCodecDecodesInboundHttp2PreservingLowercaseAsciiHeadersAndGrpcConstants() {
        EmbeddedChannel channel = new EmbeddedChannel(GatewayAlpnHandler.SHARED_SERVER_CODEC);
        try {
            AsciiString customLowerKey = AsciiString.cached("x-tenant-id");
            DefaultHttp2Headers h2Req = new DefaultHttp2Headers();
            h2Req.method(HttpMethod.POST.asciiName());
            h2Req.scheme(GatewayAlpnHandler.SCHEME_HTTPS);
            h2Req.authority(AsciiString.cached("grpc.example.com"));
            h2Req.path(AsciiString.cached("/demo.Echo/Unary"));
            h2Req.add(HttpHeaderNames.CONTENT_TYPE, new String("application/grpc"));
            h2Req.add(HttpHeaderNames.TE, new String("trailers"));
            h2Req.add(customLowerKey, AsciiString.cached("tenant-a"));
            h2Req.add(HttpHeaderNames.COOKIE, AsciiString.cached("a=1"));
            h2Req.add(HttpHeaderNames.COOKIE, AsciiString.cached("b=2"));

            assertTrue(channel.writeInbound(new DefaultHttp2HeadersFrame(h2Req, false)));
            HttpRequest decoded = assertInstanceOf(HttpRequest.class, channel.readInbound());
            assertEquals(HttpMethod.POST, decoded.method());
            assertEquals("/demo.Echo/Unary", decoded.uri());
            assertEquals("grpc.example.com", decoded.headers().get(HttpHeaderNames.HOST));
            assertEquals("a=1; b=2", decoded.headers().get(HttpHeaderNames.COOKIE));
            assertEquals("chunked", decoded.headers().get(HttpHeaderNames.TRANSFER_ENCODING));
            assertTrue(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(decoded.headers()),
                    "入站 HTTP/2 请求头应保留全小写 AsciiString 快路径标记");

            CharSequence decodedCustomKey = null;
            CharSequence decodedContentTypeVal = null;
            CharSequence decodedTeVal = null;
            Iterator<Map.Entry<CharSequence, CharSequence>> it = decoded.headers().iteratorCharSequence();
            while (it.hasNext()) {
                Map.Entry<CharSequence, CharSequence> entry = it.next();
                if (customLowerKey.contentEquals(entry.getKey())) {
                    decodedCustomKey = entry.getKey();
                } else if (HttpHeaderNames.CONTENT_TYPE.contentEquals(entry.getKey())) {
                    decodedContentTypeVal = entry.getValue();
                } else if (HttpHeaderNames.TE.contentEquals(entry.getKey())) {
                    decodedTeVal = entry.getValue();
                }
            }
            assertSame(customLowerKey, decodedCustomKey, "入站全小写 AsciiString 头名应零拷贝原样保留");
            assertSame(GatewayAlpnHandler.CONTENT_TYPE_GRPC, decodedContentTypeVal);
            assertSame(GatewayAlpnHandler.TE_TRAILERS, decodedTeVal);

            // 外部插件写入任意头后自动撤销全小写快路径，确保后续走安全大小写转换
            decoded.headers().set("X-Plugin-Added", "1");
            assertFalse(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(decoded.headers()));

            // 空尾 DATA 帧复用 EMPTY_LAST_CONTENT，非空尾 DATA 帧复用 EmptyHttpHeaders
            assertTrue(channel.writeInbound(new DefaultHttp2DataFrame(
                    Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8), true)));
            LastHttpContent last = assertInstanceOf(LastHttpContent.class, channel.readInbound());
            try {
                assertSame(EmptyHttpHeaders.INSTANCE, last.trailingHeaders());
                assertEquals("ok", last.content().toString(StandardCharsets.UTF_8));
            } finally {
                last.release();
            }

            // END_STREAM 请求 HEADERS 直出 FullHttpRequest 且零空尾头分配
            DefaultHttp2Headers getH2 = new DefaultHttp2Headers();
            getH2.method(HttpMethod.GET.asciiName()).scheme("http").authority("svc").path("/health");
            assertTrue(channel.writeInbound(new DefaultHttp2HeadersFrame(getH2, true)));
            FullHttpRequest full = assertInstanceOf(FullHttpRequest.class, channel.readInbound());
            try {
                assertSame(EmptyHttpHeaders.INSTANCE, full.trailingHeaders());
                assertTrue(GatewayAlpnHandler.isAllLowercaseAsciiHeaders(full.headers()));
            } finally {
                full.release();
            }

            // 响应编码命中全小写追踪头 + 预编译 grpc-status: 0 常量
            GatewayAlpnHandler.LowercaseTrackingHttpHeaders tracked =
                    GatewayAlpnHandler.newLowercaseTrackingHeaders(4);
            AsciiString respKey = AsciiString.cached("x-upstream-trace");
            tracked.addTrustedLowercase(respKey, AsciiString.cached("t1"));
            tracked.addTrustedLowercase(GatewayAlpnHandler.GRPC_STATUS_HEADER, new String("0"));
            tracked.finishTrustedWrite();
            DefaultFullHttpResponse trackedResp = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER,
                    tracked, EmptyHttpHeaders.INSTANCE);
            assertTrue(channel.writeOutbound(trackedResp));
            Http2HeadersFrame encoded = assertInstanceOf(Http2HeadersFrame.class, channel.readOutbound());
            assertSame(GatewayAlpnHandler.GRPC_STATUS_OK,
                    encoded.headers().get(GatewayAlpnHandler.GRPC_STATUS_HEADER));
            assertEquals("t1", encoded.headers().get(respKey).toString());
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
