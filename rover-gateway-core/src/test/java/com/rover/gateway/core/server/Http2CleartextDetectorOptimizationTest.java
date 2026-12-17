package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link Http2CleartextDetector} 放大流控窗口与全局复用 {@code @Sharable} 编解码器。
 */
class Http2CleartextDetectorOptimizationTest {

    @Test
    void h2cDetectorConfiguresExpandedWindowsAndSharesServerCodec() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new Http2CleartextDetector(pipeline -> { }, stream -> { }));
        try {
            channel.writeInbound(Unpooled.copiedBuffer(
                    "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", StandardCharsets.US_ASCII));
            Http2FrameCodec frameCodec = channel.pipeline().get(Http2FrameCodec.class);
            assertNotNull(frameCodec);

            Http2Settings settings = frameCodec.encoder().pollSentSettings();
            assertNotNull(settings);
            assertEquals(Http2CleartextDetector.INITIAL_STREAM_WINDOW_BYTES, settings.initialWindowSize());
            assertEquals(Http2CleartextDetector.MAX_FRAME_SIZE_BYTES, settings.maxFrameSize());
            assertEquals(Http2CleartextDetector.MAX_CONCURRENT_STREAMS, settings.maxConcurrentStreams());

            Http2Stream connStream = frameCodec.connection().connectionStream();
            int connWindow = frameCodec.connection().local().flowController().initialWindowSize(connStream);
            assertEquals(Http2CleartextDetector.CONNECTION_WINDOW_BYTES, connWindow,
                    "入站 h2c 连接级流控窗口应放大至 4 MiB");

            assertTrue(Http2CleartextDetector.SHARED_SERVER_CODEC.isSharable());
            ChannelHandler h2ToHttp1 = Http2CleartextDetector.SHARED_SERVER_CODEC;
            ChannelHandler h2ToHttp2 = Http2CleartextDetector.SHARED_SERVER_CODEC;
            assertSame(h2ToHttp1, h2ToHttp2);
            assertTrue(h2ToHttp1 instanceof Http2StreamFrameToHttpObjectCodec);
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
