package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;

/**
 * 请求体反压：上游出站缓冲积压时暂停客户端读取，上游恢复可写后恢复读取。
 */
final class NettyRequestBackpressureHandler extends ChannelDuplexHandler {

    private static final String HANDLER_NAME = "roverRequestBackpressure";

    private final NettyUpstreamExchange exchange;

    private NettyRequestBackpressureHandler(NettyUpstreamExchange exchange) {
        this.exchange = exchange;
    }

    /** 按上游可写状态暂停或恢复客户端读取；不可写时挂上可写事件监听。 */
    static void apply(NettyUpstreamExchange exchange, Channel upstream) {
        if (exchange.done.get()) {
            return;
        }
        if (upstream.isWritable()) {
            setClientReadPaused(exchange, false);
            return;
        }
        setClientReadPaused(exchange, true);
        upstream.eventLoop().execute(() -> {
            if (exchange.done.get() || upstream.attr(NettyUpstreamClient.EXCHANGE).get() != exchange) {
                return;
            }
            if (upstream.pipeline().get(HANDLER_NAME) == null) {
                upstream.pipeline().addLast(HANDLER_NAME, new NettyRequestBackpressureHandler(exchange));
            }
            if (upstream.isWritable()) {
                setClientReadPaused(exchange, false);
                remove(exchange, upstream);
            }
        });
    }

    /** 交换结束时恢复客户端读取并卸下监听器。 */
    static void cleanup(NettyUpstreamExchange exchange) {
        setClientReadPaused(exchange, false);
        Channel upstream = exchange.upstream;
        upstream.eventLoop().execute(() -> remove(exchange, upstream));
    }

    private static void setClientReadPaused(NettyUpstreamExchange exchange, boolean paused) {
        if (exchange.clientReadPaused == paused) {
            return;
        }
        exchange.clientReadPaused = paused;
        Channel client = exchange.clientCtx.channel();
        if (!client.isActive()) {
            return;
        }
        // 在客户端 EventLoop 上应用最新状态，避免旧任务覆盖新状态。
        client.eventLoop().execute(() -> client.config().setAutoRead(!exchange.clientReadPaused));
    }

    private static void remove(NettyUpstreamExchange exchange, Channel upstream) {
        ChannelHandler handler = upstream.pipeline().get(HANDLER_NAME);
        if (handler != null) {
            upstream.pipeline().remove(handler);
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        if (ctx.channel().isWritable() && exchange.clientReadPaused) {
            setClientReadPaused(exchange, false);
            remove(exchange, ctx.channel());
        }
        ctx.fireChannelWritabilityChanged();
    }
}
