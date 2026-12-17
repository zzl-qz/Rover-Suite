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
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.ssl.ApplicationProtocolNames;
import java.nio.charset.StandardCharsets;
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
            assertNull(channel.readOutbound());
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
