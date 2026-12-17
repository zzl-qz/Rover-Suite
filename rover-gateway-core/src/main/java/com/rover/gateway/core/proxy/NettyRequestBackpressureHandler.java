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
            if (exchange.clientReadPaused) {
                setClientReadPaused(exchange, false);
            }
            return;
        }
        setClientReadPaused(exchange, true);
        if (upstream.eventLoop().inEventLoop()) {
            installIfStillUnwritable(exchange, upstream);
            return;
        }
        upstream.eventLoop().execute(() -> installIfStillUnwritable(exchange, upstream));
    }

    /** 交换结束时恢复客户端读取并卸下监听器；未触发过背压时 O(1) 零分配直接返回。 */
    static void cleanup(NettyUpstreamExchange exchange) {
        if (exchange.clientReadPaused) {
            setClientReadPaused(exchange, false);
        }
        if (!exchange.requestBackpressureInstalled) {
            return;
        }
        Channel upstream = exchange.upstream;
        if (upstream == null) {
            exchange.requestBackpressureInstalled = false;
            return;
        }
        if (upstream.eventLoop().inEventLoop()) {
            remove(exchange, upstream);
            return;
        }
        upstream.eventLoop().execute(() -> remove(exchange, upstream));
    }

    private static void installIfStillUnwritable(NettyUpstreamExchange exchange, Channel upstream) {
        if (exchange.done.get() || upstream.attr(NettyUpstreamClient.EXCHANGE).get() != exchange) {
            return;
        }
        if (!exchange.requestBackpressureInstalled && upstream.pipeline().get(HANDLER_NAME) == null) {
            exchange.requestBackpressureInstalled = true;
            upstream.pipeline().addLast(HANDLER_NAME, new NettyRequestBackpressureHandler(exchange));
        }
        if (upstream.isWritable()) {
            setClientReadPaused(exchange, false);
            remove(exchange, upstream);
        }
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
        if (client.eventLoop().inEventLoop()) {
            client.config().setAutoRead(!exchange.clientReadPaused);
            return;
        }
        client.eventLoop().execute(() -> client.config().setAutoRead(!exchange.clientReadPaused));
    }

    private static void remove(NettyUpstreamExchange exchange, Channel upstream) {
        exchange.requestBackpressureInstalled = false;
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
