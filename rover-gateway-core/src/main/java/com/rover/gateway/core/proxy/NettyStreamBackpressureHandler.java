package com.rover.gateway.core.proxy;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * SSE 慢客户端反压处理器：根据下游可写状态联动控制上游 {@code autoRead}。
 */
final class NettyStreamBackpressureHandler extends ChannelInboundHandlerAdapter {

    private static final String HANDLER_NAME = "roverSseBackpressure";

    private final NettyUpstreamExchange exchange;

    private NettyStreamBackpressureHandler(NettyUpstreamExchange exchange) {
        this.exchange = exchange;
    }

    static void install(NettyUpstreamExchange exchange) {
        NettyStreamBackpressureHandler handler = new NettyStreamBackpressureHandler(exchange);
        exchange.backpressureHandler = handler;
        exchange.clientCtx.channel().eventLoop().execute(() -> {
            if (exchange.done.get()) {
                return;
            }
            if (exchange.clientCtx.pipeline().get(HANDLER_NAME) == null) {
                exchange.clientCtx.pipeline().addLast(HANDLER_NAME, handler);
                handler.updateReadState();
            }
        });
    }

    static void remove(NettyUpstreamExchange exchange) {
        if (!exchange.eventStream) {
            return;
        }
        exchange.clientCtx.channel().eventLoop().execute(() -> {
            NettyStreamBackpressureHandler handler = exchange.backpressureHandler;
            if (handler != null && exchange.clientCtx.pipeline().context(handler) != null) {
                exchange.clientCtx.pipeline().remove(handler);
            }
        });
    }

    private void updateReadState() {
        exchange.upstream.eventLoop().execute(() -> {
            // 异步任务可能晚于流结束，不能修改已归池或已被下次请求借走的连接。
            if (!exchange.done.get()
                    && exchange.upstream.attr(NettyUpstreamClient.EXCHANGE).get() == exchange) {
                exchange.upstream.config().setAutoRead(exchange.clientCtx.channel().isWritable());
            }
        });
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        updateReadState();
        ctx.fireChannelWritabilityChanged();
    }
}
