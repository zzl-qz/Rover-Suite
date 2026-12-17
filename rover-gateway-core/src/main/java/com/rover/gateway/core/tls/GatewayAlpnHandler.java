package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * TLS 握手完成后的 ALPN 协议分流处理器：
 * <ul>
 *   <li>协商为 {@code h2}：装配 {@code Http2FrameCodec + Http2MultiplexHandler}，每条流复用全局
 *       {@code @Sharable} 单例 {@code Http2StreamFrameToHttpObjectCodec(true)} 接入现有 HTTP 过滤器与代理管道；</li>
 *   <li>协商为 {@code http/1.1} 或对端未发 ALPN：回退至标准 HTTP/1.1 管道。</li>
 * </ul>
 */
@Slf4j
public final class GatewayAlpnHandler extends ApplicationProtocolNegotiationHandler {

    /** 单条入站 HTTP/2 流初始流控窗口：1 MiB（默认 65 KiB 的 16 倍）。 */
    static final int INITIAL_STREAM_WINDOW_BYTES = 1024 * 1024;
    /** 入站 HTTP/2 连接级流控窗口：4 MiB。 */
    static final int CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
    /** 入站单帧最大载荷：64 KiB。 */
    static final int MAX_FRAME_SIZE_BYTES = 65_536;
    /** 单连接最大并发流数。 */
    static final long MAX_CONCURRENT_STREAMS = 1024L;
    /** 全局复用 @Sharable 入站 HTTP/2 <-> HTTP/1.1 帧转换编解码器，消除每条流重复分配。 */
    static final Http2StreamFrameToHttpObjectCodec SHARED_SERVER_CODEC =
            new Http2StreamFrameToHttpObjectCodec(true);

    private final Consumer<ChannelPipeline> http1PipelineConfigurer;
    private final Consumer<Channel> http2StreamConfigurer;

    public GatewayAlpnHandler(
            Consumer<ChannelPipeline> http1PipelineConfigurer,
            Consumer<Channel> http2StreamConfigurer) {
        super(ApplicationProtocolNames.HTTP_1_1);
        this.http1PipelineConfigurer = Checks.isNotNull(
                http1PipelineConfigurer,
                () -> new IllegalArgumentException("http1PipelineConfigurer 不能为空"));
        this.http2StreamConfigurer = Checks.isNotNull(
                http2StreamConfigurer,
                () -> new IllegalArgumentException("http2StreamConfigurer 不能为空"));
    }

    @Override
    protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
        if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
            ChannelPipeline pipeline = ctx.pipeline();
            Http2FrameCodec frameCodec = buildServerFrameCodec();
            pipeline.addLast("h2FrameCodec", frameCodec);
            pipeline.addLast("h2Multiplex", new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel streamChannel) {
                    streamChannel.pipeline().addLast("h2ToHttp", SHARED_SERVER_CODEC);
                    http2StreamConfigurer.accept(streamChannel);
                }
            }));
            expandConnectionWindow(pipeline, frameCodec);
            return;
        }
        if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
            http1PipelineConfigurer.accept(ctx.pipeline());
            return;
        }
        throw new IllegalStateException("不支持的 ALPN 协议: " + protocol);
    }

    static Http2FrameCodec buildServerFrameCodec() {
        Http2Settings settings = Http2Settings.defaultSettings()
                .initialWindowSize(INITIAL_STREAM_WINDOW_BYTES)
                .maxFrameSize(MAX_FRAME_SIZE_BYTES)
                .maxConcurrentStreams(MAX_CONCURRENT_STREAMS);
        return Http2FrameCodecBuilder.forServer()
                .initialSettings(settings)
                .build();
    }

    private static void expandConnectionWindow(ChannelPipeline pipeline, Http2FrameCodec frameCodec) {
        Http2Stream connectionStream = frameCodec.connection().connectionStream();
        int currentWindow = frameCodec.connection().local().flowController().initialWindowSize(connectionStream);
        int delta = CONNECTION_WINDOW_BYTES - currentWindow;
        if (delta > 0) {
            pipeline.writeAndFlush(new DefaultHttp2WindowUpdateFrame(delta));
        }
    }

    @Override
    protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("入站 TLS 握手失败: remote={}, reason={}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }
}
