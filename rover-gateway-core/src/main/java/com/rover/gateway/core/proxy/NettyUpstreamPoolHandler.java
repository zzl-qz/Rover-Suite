package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.channel.pool.ChannelPoolHandler;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.timeout.IdleStateHandler;
import java.util.concurrent.TimeUnit;

/** 上游连接池回调：新建连接时装配管道，归还连接时清理上一单残留交换状态。 */
final class NettyUpstreamPoolHandler implements ChannelPoolHandler {

    private final NettyUpstreamClient client;
    private final int idleTimeoutSeconds;

    NettyUpstreamPoolHandler(NettyUpstreamClient client, int idleTimeoutSeconds) {
        this.client = client;
        this.idleTimeoutSeconds = idleTimeoutSeconds;
    }

    @Override
    public void channelCreated(Channel ch) {
        ch.pipeline().addLast(new IdleStateHandler(idleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
        ch.pipeline().addLast(new OutboundIdleCloser());
        ch.pipeline().addLast(new HttpClientCodec());
        ch.pipeline().addLast(new NettyUpstreamResponseHandler(client));
    }

    @Override
    public void channelAcquired(Channel ch) {
    }

    @Override
    public void channelReleased(Channel ch) {
        ch.attr(NettyUpstreamClient.EXCHANGE).set(null);
    }
}
