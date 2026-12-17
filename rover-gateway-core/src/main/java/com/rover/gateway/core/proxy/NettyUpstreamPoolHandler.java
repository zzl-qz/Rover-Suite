package com.rover.gateway.core.proxy;

import com.rover.gateway.core.tls.OutboundTlsSupport;
import io.netty.channel.Channel;
import io.netty.channel.pool.ChannelPoolHandler;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.timeout.IdleStateHandler;
import java.util.concurrent.TimeUnit;

/** 上游连接池回调：新建连接时装配管道（HTTPS 上游自动挂载出站 TLS），归还连接时清理残留交换状态。 */
final class NettyUpstreamPoolHandler implements ChannelPoolHandler {

    static final int HTTP_MAX_INITIAL_LINE_LENGTH = 4096;
    static final int HTTP_MAX_HEADER_SIZE = 8192;
    static final int HTTP_MAX_CHUNK_SIZE = 65_536;

    private final NettyUpstreamClient client;
    private final int idleTimeoutSeconds;
    private final OutboundTlsSupport.Holder outboundTls;
    private final String host;
    private final int port;

    NettyUpstreamPoolHandler(NettyUpstreamClient client, int idleTimeoutSeconds) {
        this(client, idleTimeoutSeconds, null, null, 0);
    }

    NettyUpstreamPoolHandler(
            NettyUpstreamClient client,
            int idleTimeoutSeconds,
            OutboundTlsSupport.Holder outboundTls,
            String host,
            int port) {
        this.client = client;
        this.idleTimeoutSeconds = idleTimeoutSeconds;
        this.outboundTls = outboundTls;
        this.host = host;
        this.port = port;
    }

    @Override
    public void channelCreated(Channel ch) {
        if (outboundTls != null) {
            ch.pipeline().addLast("ssl", outboundTls.newSslHandler(ch.alloc(), host, port));
        }
        ch.pipeline().addLast(new IdleStateHandler(idleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
        ch.pipeline().addLast(new OutboundIdleCloser());
        ch.pipeline().addLast(new HttpClientCodec(
                HTTP_MAX_INITIAL_LINE_LENGTH, HTTP_MAX_HEADER_SIZE, HTTP_MAX_CHUNK_SIZE));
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
