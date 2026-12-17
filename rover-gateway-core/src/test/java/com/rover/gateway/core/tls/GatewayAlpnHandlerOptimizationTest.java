package com.rover.gateway.core.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.ssl.ApplicationProtocolNames;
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
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
