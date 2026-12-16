package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;

/**
 * 出站 HTTP/2 流响应处理器：
 * <ul>
 *   <li>支持标准 HTTP/2 响应、gRPC 一元/服务端流/客户端流/双向流实时逐帧透传；</li>
 *   <li>完整保留 HTTP/2 trailing HEADERS（如 {@code grpc-status}、{@code grpc-message} 与自定义 trailer）；</li>
 *   <li>兼容单帧 Trailers-Only 响应（如 gRPC 立即错误帧 {@code HEADERS + END_STREAM}）。</li>
 * </ul>
 */
final class NettyHttp2StreamHandler extends ChannelInboundHandlerAdapter {

    private final NettyHttp2UpstreamClient client;
    private final NettyHttp2UpstreamClient.StreamExchange exchange;

    NettyHttp2StreamHandler(
            NettyHttp2UpstreamClient client,
            NettyHttp2UpstreamClient.StreamExchange exchange) {
        this.client = client;
        this.exchange = exchange;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (exchange.done.get()) {
            ReferenceCountUtil.release(msg);
            return;
        }
        try {
            if (msg instanceof Http2ResetFrame reset) {
                client.fail(exchange, new IOException("upstream HTTP/2 RST_STREAM errorCode=" + reset.errorCode()));
                return;
            }
            if (msg instanceof HttpObject object && object.decoderResult().isFailure()) {
                client.fail(exchange, new IOException("upstream HTTP/2 decode failed", object.decoderResult().cause()));
                return;
            }
            if (msg instanceof FullHttpResponse full) {
                handleFullResponse(full);
                return;
            }
            if (msg instanceof HttpResponse response) {
                handleResponseHead(response);
                return;
            }
            if (msg instanceof HttpContent content) {
                handleResponseContent(content);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        client.fail(exchange, cause);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (!exchange.done.get()) {
            client.fail(exchange, new IOException("upstream HTTP/2 stream closed unexpectedly"));
        }
    }

    private void handleFullResponse(FullHttpResponse full) {
        exchange.statusCode = full.status().code();
        int size = full.content().readableBytes();
        boolean trailersEmpty = full.trailingHeaders().isEmpty();
        if (size == 0 && trailersEmpty) {
            // 单帧 Trailers-Only 响应（如 gRPC 立即返回 grpc-status）：原样回写单帧 HEADERS(END_STREAM)
            ProxyHeaderSupport.writeTrailersOnlyResponse(
                    exchange.clientCtx, full, exchange.options.responseHeaderOps());
            client.succeed(exchange, exchange.statusCode);
            return;
        }
        handleResponseHead(full);
        handleResponseContent(full);
    }

    private void handleResponseHead(HttpResponse response) {
        exchange.statusCode = response.status().code();
        exchange.streaming = exchange.grpc || ProxyHeaderSupport.isEventStream(exchange.inbound, response);
        if (exchange.streaming) {
            client.touchStreamIdleTimeout(exchange);
            if (exchange.statusCode < 500) {
                exchange.options.established();
            }
        }
        ProxyHeaderSupport.writeNettyResponseHeaders(
                exchange.clientCtx, response, exchange.streaming, exchange.options.responseHeaderOps());
    }

    private void handleResponseContent(HttpContent content) {
        int size = content.content().readableBytes();
        if (!exchange.streaming && exchange.received + size > GatewayDefaults.MAX_RESPONSE_BODY_BYTES) {
            client.fail(exchange, new HttpProxyClient.ResponseTooLargeException(
                    GatewayDefaults.MAX_RESPONSE_BODY_BYTES));
            return;
        }
        exchange.received += size;
        if (exchange.streaming) {
            client.touchStreamIdleTimeout(exchange);
        }
        boolean last = content instanceof LastHttpContent;
        if (size > 0) {
            ByteBuf chunk = content.content().retain();
            ProxyHeaderSupport.writeOnEventLoop(
                    exchange.clientCtx,
                    new DefaultHttpContent(chunk),
                    last || exchange.streaming);
        }
        if (last) {
            LastHttpContent trailing = ProxyHeaderSupport.copyLastContent((LastHttpContent) content);
            ProxyHeaderSupport.writeOnEventLoop(exchange.clientCtx, trailing, true);
            client.succeed(exchange, exchange.statusCode);
        }
    }
}
