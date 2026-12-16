package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;

/**
 * WebSocket 双向帧中继处理器：转发数据帧、协调 Close 握手与排空应答、联动反压与空闲超时。
 */
@Slf4j
final class WebSocketRelayHandler extends ChannelInboundHandlerAdapter {

    private final WebSocketRelaySession session;
    private final Channel peer;

    WebSocketRelayHandler(WebSocketRelaySession session, Channel peer) {
        this.session = session;
        this.peer = peer;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof WebSocketFrame)) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (session.draining.get() && msg instanceof CloseWebSocketFrame) {
            // 停机排空中：这是对网关 Close 1001 的应答，不再转给对端，两端都应答后收尾。
            ReferenceCountUtil.release(msg);
            if (session.drainAcks.incrementAndGet() >= 2) {
                session.close();
            }
            return;
        }
        if (!peer.isActive()) {
            ReferenceCountUtil.release(msg);
            session.close();
            return;
        }
        session.touch();
        boolean closeFrame = msg instanceof CloseWebSocketFrame;
        ChannelFuture write = peer.writeAndFlush(msg);
        if (closeFrame) {
            // 第一个 Close 只转发，要等对端回 Close 再收尾；第二个 Close 是应答，转发完即可关闭。
            if (session.closeFrameRelayed.compareAndSet(false, true)) {
                ctx.executor().schedule(
                        session::close,
                        WebSocketRelaySession.CLOSE_HANDSHAKE_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS);
            } else {
                write.addListener(ignored -> session.close());
            }
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        peer.eventLoop().execute(() -> peer.config().setAutoRead(ctx.channel().isWritable()));
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (event instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE
                && session.idleSeconds > 0) {
            if (session.idleLongerThan(session.idleSeconds)) {
                session.close();
            }
            return;
        }
        ctx.fireUserEventTriggered(event);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        session.close();
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("WebSocket relay closed: {}", cause.toString());
        session.close();
    }
}
