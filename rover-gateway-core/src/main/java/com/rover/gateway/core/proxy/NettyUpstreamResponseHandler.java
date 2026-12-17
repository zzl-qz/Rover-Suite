package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;

/**
 * Netty 出站连接上的响应处理器：流式透传 HTTP/SSE 响应头与内容块，严格管理引用计数与背压。
 */
final class NettyUpstreamResponseHandler extends ChannelInboundHandlerAdapter {

    private final NettyUpstreamClient client;

    NettyUpstreamResponseHandler(NettyUpstreamClient client) {
        this.client = client;
    }

    /** 流式接收上游响应，并立刻将头和 body 转写给客户端。 */
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        NettyUpstreamExchange exchange = ctx.channel().attr(NettyUpstreamClient.EXCHANGE).get();
        if (exchange == null) {
            ReferenceCountUtil.release(msg);
            return;
        }
        try {
            if (msg instanceof HttpObject object && object.decoderResult().isFailure()) {
                client.fail(exchange, new IOException("upstream HTTP decode failed", object.decoderResult().cause()));
                return;
            }
            if (msg instanceof HttpResponse response) {
                handleResponseHead(exchange, response);
                if (!(msg instanceof HttpContent)) {
                    return;
                }
            }
            if (msg instanceof HttpContent content) {
                handleResponseContent(exchange, content);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        NettyUpstreamExchange exchange = ctx.channel().attr(NettyUpstreamClient.EXCHANGE).get();
        if (exchange != null && exchange.pendingResponseFlush && !exchange.done.get()) {
            exchange.pendingResponseFlush = false;
            ProxyHeaderSupport.flushOnEventLoop(exchange.clientCtx);
        }
        super.channelReadComplete(ctx);
    }

    /** 将上游 Channel 的 I/O 异常归入当前交换。 */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        NettyUpstreamExchange exchange = ctx.channel().attr(NettyUpstreamClient.EXCHANGE).get();
        if (exchange != null) {
            client.fail(exchange, cause);
        } else {
            ctx.close();
        }
    }

    /** 上游连接意外关闭时，结束尚未完成的交换。 */
    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        NettyUpstreamExchange exchange = ctx.channel().attr(NettyUpstreamClient.EXCHANGE).get();
        if (exchange != null && !exchange.done.get()) {
            client.fail(exchange, new IOException("upstream connection closed during response"));
        }
    }

    private void handleResponseHead(NettyUpstreamExchange exchange, HttpResponse response) {
        exchange.statusCode = response.status().code();
        exchange.keepAlive = HttpUtil.isKeepAlive(response);
        exchange.eventStream = ProxyHeaderSupport.isEventStream(exchange.inbound, response);
        if (exchange.eventStream && !admitAndRegisterEventStream(exchange)) {
            return;
        }
        ProxyHeaderSupport.writeNettyResponseHeaders(
                exchange.clientCtx, response, exchange.eventStream, exchange.options.responseHeaderOps());
        if (!exchange.eventStream) {
            exchange.pendingResponseFlush = true;
        }
    }

    private boolean admitAndRegisterEventStream(NettyUpstreamExchange exchange) {
        if (!exchange.admitted) {
            // 没带 Accept 头的订阅：到响应头才知道是流，这里补做准入
            StreamAdmission.Decision decision = client.admitClient(exchange.clientCtx, exchange.inbound);
            if (!decision.admitted()) {
                client.rejectStream(exchange,
                        ProxyHeaderSupport.rejectionStatus(decision.verdict()),
                        ProxyHeaderSupport.rejectionMessage(decision.verdict()));
                return false;
            }
            StreamAdmission.Permit permit = decision.permit();
            exchange.permit = permit;
            exchange.result.whenComplete((ignored, error) -> permit.release());
            exchange.admitted = true;
        }
        if (!client.reserveStream(exchange)) {
            client.rejectStream(exchange, HttpResponseStatus.SERVICE_UNAVAILABLE, "Event stream limit reached");
            return false;
        }
        exchange.registration = client.registerSseStream(exchange);
        if (exchange.registration == null) {
            client.rejectStream(exchange, HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "Stream route is no longer available");
            return false;
        }
        exchange.cancelTimeouts();
        client.touchStreamIdleTimeout(exchange);
        NettyStreamBackpressureHandler.install(exchange);
        exchange.firstByteMillis = ProxyHeaderSupport.elapsedMillis(exchange.startNanos);
        if (exchange.statusCode < 500) {
            // 握手成功就是上游健康的证据，不用等流结束（可能是几小时后）
            exchange.options.established();
        }
        exchange.options.streamStarted();
        return true;
    }

    private void handleResponseContent(NettyUpstreamExchange exchange, HttpContent content) {
        int size = content.content().readableBytes();
        if (!exchange.eventStream && exchange.received + size > GatewayDefaults.MAX_RESPONSE_BODY_BYTES) {
            client.fail(exchange, new HttpProxyClient.ResponseTooLargeException(
                    GatewayDefaults.MAX_RESPONSE_BODY_BYTES));
            return;
        }
        exchange.received += size;
        if (exchange.eventStream) {
            client.touchStreamIdleTimeout(exchange);
        }
        boolean last = content instanceof LastHttpContent;
        if (last) {
            LastHttpContent lastContent = (LastHttpContent) content;
            LastHttpContent frame;
            if (size > 0) {
                if (lastContent.trailingHeaders().isEmpty()) {
                    frame = !(lastContent instanceof HttpResponse)
                            ? (LastHttpContent) content.retain()
                            : new DefaultLastHttpContent(content.content().retain(), EmptyHttpHeaders.INSTANCE);
                } else {
                    frame = ProxyHeaderSupport.copyLastContent(lastContent, content.content().retain());
                }
            } else {
                frame = ProxyHeaderSupport.copyLastContent(lastContent);
            }
            exchange.pendingResponseFlush = false;
            ProxyHeaderSupport.writeFinalOnEventLoop(
                    exchange.clientCtx, frame, exchange.options.requestContext());
            client.succeed(exchange, exchange.statusCode, exchange.keepAlive);
            return;
        }
        if (size > 0) {
            // 非 last 块直接透传 retain，避免二次包装 new DefaultHttpContent。
            Object frame = content instanceof HttpResponse
                    ? new DefaultHttpContent(content.content().retain())
                    : content.retain();
            if (exchange.eventStream) {
                ProxyHeaderSupport.writeOnEventLoop(exchange.clientCtx, frame, true);
            } else {
                ProxyHeaderSupport.writeChunkOnEventLoop(exchange.clientCtx, frame);
                exchange.pendingResponseFlush = true;
            }
        }
    }
}
