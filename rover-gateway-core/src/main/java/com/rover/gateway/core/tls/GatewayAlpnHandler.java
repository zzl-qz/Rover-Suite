package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * TLS 握手完成后的 ALPN 协议分流处理器：
 * <ul>
 *   <li>协商为 {@code h2}：装配 {@code Http2FrameCodec + Http2MultiplexHandler}，每条流通过
 *       {@code Http2StreamFrameToHttpObjectCodec(true)} 复用现有 HTTP 过滤器与代理管道；</li>
 *   <li>协商为 {@code http/1.1} 或对端未发 ALPN：回退至标准 HTTP/1.1 管道。</li>
 * </ul>
 */
@Slf4j
public final class GatewayAlpnHandler extends ApplicationProtocolNegotiationHandler {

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
            ctx.pipeline().addLast("h2FrameCodec", Http2FrameCodecBuilder.forServer().build());
            ctx.pipeline().addLast("h2Multiplex", new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel streamChannel) {
                    streamChannel.pipeline().addLast("h2ToHttp", new Http2StreamFrameToHttpObjectCodec(true));
                    http2StreamConfigurer.accept(streamChannel);
                }
            }));
            return;
        }
        if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
            http1PipelineConfigurer.accept(ctx.pipeline());
            return;
        }
        throw new IllegalStateException("不支持的 ALPN 协议: " + protocol);
    }

    @Override
    protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("入站 TLS 握手失败: remote={}, reason={}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }
}
