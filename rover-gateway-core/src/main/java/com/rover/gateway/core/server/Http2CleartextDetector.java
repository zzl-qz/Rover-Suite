package com.rover.gateway.core.server;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

/**
 * 明文端口 HTTP/1.1 与 HTTP/2 Prior Knowledge（{@code h2c} / 明文 gRPC）首包协议探测器。
 *
 * <p>仅窥视 TCP 连接首个数据包的前 24 字节（RFC 9113 连接前言 {@code PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n}）：
 * <ul>
 *   <li>命中 24 字节前言：原地替换为 {@code Http2FrameCodec + Http2MultiplexHandler}，每条流通过
 *       {@code Http2StreamFrameToHttpObjectCodec(true)} 接入统一过滤与代理链；</li>
 *   <li>任意首字节失配（如 {@code GET}/{@code POST}/{@code PUT}）：立即替换为标准 HTTP/1.1 管道并自我摘除，
 *       对常规 HTTP/1.1 连接零后续开销。</li>
 * </ul>
 */
final class Http2CleartextDetector extends ByteToMessageDecoder {

    private static final byte[] HTTP2_PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final Consumer<ChannelPipeline> http1PipelineConfigurer;
    private final Consumer<Channel> http2StreamConfigurer;

    Http2CleartextDetector(
            Consumer<ChannelPipeline> http1PipelineConfigurer,
            Consumer<Channel> http2StreamConfigurer) {
        this.http1PipelineConfigurer = Checks.isNotNull(
                http1PipelineConfigurer,
                () -> new IllegalArgumentException("http1PipelineConfigurer 不能为空"));
        this.http2StreamConfigurer = Checks.isNotNull(
                http2StreamConfigurer,
                () -> new IllegalArgumentException("http2StreamConfigurer 不能为空"));
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        int readable = in.readableBytes();
        if (readable == 0) {
            return;
        }
        int compareLen = Math.min(readable, HTTP2_PREFACE.length);
        int readerIdx = in.readerIndex();
        for (int i = 0; i < compareLen; i++) {
            if (in.getByte(readerIdx + i) != HTTP2_PREFACE[i]) {
                switchToHttp1(ctx);
                return;
            }
        }
        if (readable < HTTP2_PREFACE.length) {
            return;
        }
        switchToHttp2(ctx);
    }

    private void switchToHttp1(ChannelHandlerContext ctx) {
        ChannelPipeline pipeline = ctx.pipeline();
        http1PipelineConfigurer.accept(pipeline);
        pipeline.remove(this);
    }

    private void switchToHttp2(ChannelHandlerContext ctx) {
        ChannelPipeline pipeline = ctx.pipeline();
        pipeline.addLast("h2FrameCodec", Http2FrameCodecBuilder.forServer().build());
        pipeline.addLast("h2Multiplex", new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel streamChannel) {
                streamChannel.pipeline().addLast("h2ToHttp", new Http2StreamFrameToHttpObjectCodec(true));
                http2StreamConfigurer.accept(streamChannel);
            }
        }));
        pipeline.remove(this);
    }
}
