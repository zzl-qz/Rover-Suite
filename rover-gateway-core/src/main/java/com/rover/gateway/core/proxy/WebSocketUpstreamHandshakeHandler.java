package com.rover.gateway.core.proxy;

import com.rover.gateway.core.server.GatewayHttpServerHandler;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.ConnectException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * WebSocket 上游握手处理器：完成上游 101 升级、透传非 101 拒绝，并在下游握手成功后切入双向中继。
 */
@Slf4j
final class WebSocketUpstreamHandshakeHandler extends ChannelInboundHandlerAdapter {

    private static final int SWITCHING_PROTOCOLS = 101;

    private final WebSocketProxyClient client;
    private final ChannelHandlerContext clientCtx;
    private final HttpRequest inboundRequest;
    private final WebSocketClientHandshaker clientHandshaker;
    private final CompletableFuture<HttpProxyClient.ProxyResult> result;
    private final long startNanos;
    private final String targetUrl;
    private final boolean writeClientError;
    private final AtomicBoolean completed = new AtomicBoolean();
    private final WebSocketRelaySession.Slot slotReleased;
    private final int streamIdleTimeoutSeconds;
    private final int handshakeTimeoutMillis;
    private final ProxyOptions.StreamOwner owner;
    private final ProxyOptions options;
    private ScheduledFuture<?> handshakeTimeout;
    private Channel upstream;

    WebSocketUpstreamHandshakeHandler(
            WebSocketProxyClient client,
            ChannelHandlerContext clientCtx,
            HttpRequest inboundRequest,
            WebSocketClientHandshaker clientHandshaker,
            CompletableFuture<HttpProxyClient.ProxyResult> result,
            long startNanos,
            String targetUrl,
            boolean writeClientError,
            WebSocketRelaySession.Slot slotReleased,
            int streamIdleTimeoutSeconds,
            int handshakeTimeoutMillis,
            ProxyOptions options) {
        this.client = client;
        this.options = options;
        this.owner = options.owner();
        this.clientCtx = clientCtx;
        this.inboundRequest = inboundRequest;
        this.clientHandshaker = clientHandshaker;
        this.result = result;
        this.startNanos = startNanos;
        this.targetUrl = targetUrl;
        this.writeClientError = writeClientError;
        this.slotReleased = slotReleased;
        this.streamIdleTimeoutSeconds = streamIdleTimeoutSeconds;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        upstream = ctx.channel();
        handshakeTimeout = ctx.executor().schedule(
                () -> fail(ctx, new TimeoutException("WebSocket handshake timed out")),
                handshakeTimeoutMillis,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            if (!(msg instanceof FullHttpResponse response)) {
                fail(ctx, new IOException("invalid WebSocket handshake response"));
                return;
            }
            if (response.status().code() != SWITCHING_PROTOCOLS) {
                forwardHandshakeRejection(response);
                upstream.close();
                return;
            }
            try {
                clientHandshaker.finishHandshake(upstream, response);
            } catch (Exception error) {
                fail(ctx, error);
                return;
            }
            String selectedProtocol = clientHandshaker.actualSubprotocol();
            WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                    "ws://localhost" + inboundRequest.uri(),
                    selectedProtocol,
                    false,
                    client.maxFramePayloadBytes());
            WebSocketServerHandshaker serverHandshaker = factory.newHandshaker(inboundRequest);
            if (serverHandshaker == null) {
                fail(ctx, new IOException("unsupported WebSocket version"));
                return;
            }

            WebSocketRelaySession session = new WebSocketRelaySession(
                    client, upstream, clientCtx.channel(), slotReleased, streamIdleTimeoutSeconds);
            session.registration = client.registerSession(session, owner, targetUrl, upstream);
            if (session.registration == null) {
                rejectUnavailableStream();
                return;
            }
            client.trackSession(session);
            // 101 和首帧可能随同一批字节到达。暂停读取，让已解码的帧排队，等下游握手成功再转发。
            upstream.config().setAutoRead(false);
            ctx.pipeline().replace(this, null, new FlowControlHandler());
            if (streamIdleTimeoutSeconds > 0) {
                upstream.pipeline().addLast(new IdleStateHandler(
                        streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
            }
            upstream.pipeline().addLast(new WebSocketRelayHandler(session, clientCtx.channel()));
            session.watchChannelClosures();
            clientCtx.channel().eventLoop().execute(() -> handshakeClient(ctx, serverHandshaker, session));
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        fail(ctx, cause);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (!completed.get()) {
            fail(ctx, new IOException("upstream closed during WebSocket handshake"));
        }
        ctx.fireChannelInactive();
    }

    private void handshakeClient(
            ChannelHandlerContext ctx,
            WebSocketServerHandshaker handshaker,
            WebSocketRelaySession session) {
        Channel downstream = clientCtx.channel();
        if (!downstream.isActive() || !upstream.isActive() || result.isDone()) {
            session.close();
            return;
        }
        // 入站是流式 HttpRequest，结束块已经被消费。完整请求避免 Netty 再次等 LastHttpContent。
        FullHttpRequest handshakeRequest = clientHandshakeRequest(inboundRequest);
        try {
            prepareClientPipeline(clientCtx, streamIdleTimeoutSeconds);
            ChannelFuture handshakeFuture = handshaker.handshake(downstream, handshakeRequest);
            if (!handshakeFuture.isDone() || handshakeFuture.isSuccess()) {
                ProxyHeaderSupport.markResponseStarted(clientCtx, SWITCHING_PROTOCOLS);
            }
            handshakeFuture.addListener(handshake -> {
                if (!handshake.isSuccess()) {
                    fail(ctx, handshake.cause());
                    session.close();
                    return;
                }
                if (!completed.compareAndSet(false, true)) {
                    session.close();
                    return;
                }
                downstream.pipeline().addLast(new WebSocketRelayHandler(session, upstream));
                session.established = true;
                cancelHandshakeTimeout();
                options.established();
                result.complete(HttpProxyClient.ProxyResult.upstream(
                        SWITCHING_PROTOCOLS, ProxyHeaderSupport.elapsedMillis(startNanos)));
                upstream.eventLoop().execute(() -> upstream.config().setAutoRead(downstream.isWritable()));
                log.debug("WebSocket proxy established target={}, active={}",
                        ProxyHeaderSupport.redactTargetUrl(targetUrl), client.activeConnectionCount());
            });
        } catch (RuntimeException error) {
            fail(ctx, error);
            session.close();
        } finally {
            handshakeRequest.release();
        }
    }

    private void rejectUnavailableStream() {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        client.releaseReservation(slotReleased);
        cancelHandshakeTimeout();
        if (clientCtx.channel().isActive()) {
            ProxyHeaderSupport.writeStreamRejection(
                    clientCtx,
                    HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "Stream route is no longer available",
                    client.retryAfterSeconds());
        }
        result.complete(HttpProxyClient.ProxyResult.rejected(
                503, ProxyHeaderSupport.elapsedMillis(startNanos)));
        upstream.close();
    }

    private void forwardHandshakeRejection(FullHttpResponse response) {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        client.releaseReservation(slotReleased);
        cancelHandshakeTimeout();
        DefaultFullHttpResponse copy = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, response.status(), response.content().retainedDuplicate());
        for (Map.Entry<String, String> header : response.headers()) {
            if (!header.getKey().equalsIgnoreCase(HttpHeaderNames.CONNECTION.toString())
                    && !header.getKey().equalsIgnoreCase(HttpHeaderNames.TRANSFER_ENCODING.toString())) {
                copy.headers().add(header.getKey(), header.getValue());
            }
        }
        copy.headers().set(HttpHeaderNames.CONNECTION, "close");
        ProxyHeaderSupport.markResponseStarted(clientCtx, response.status().code());
        clientCtx.writeAndFlush(copy).addListener(ChannelFutureListener.CLOSE);
        result.complete(HttpProxyClient.ProxyResult.upstream(
                response.status().code(), ProxyHeaderSupport.elapsedMillis(startNanos)));
    }

    private void fail(ChannelHandlerContext ctx, Throwable cause) {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        client.releaseReservation(slotReleased);
        cancelHandshakeTimeout();
        if (upstream != null) {
            upstream.close();
        }
        long elapsed = ProxyHeaderSupport.elapsedMillis(startNanos);
        if (!ProxyHeaderSupport.isResponseStarted(clientCtx)) {
            boolean connectionFailure = cause instanceof ConnectException
                    || cause instanceof TimeoutException
                    || cause.getClass().getName().contains("ConnectTimeout");
            if (writeClientError) {
                ProxyHeaderSupport.writeProxyError(
                        clientCtx, HttpResponseStatus.BAD_GATEWAY, "WebSocket upstream handshake failed");
            }
            HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                            502, elapsed, connectionFailure, connectionFailure)
                    .failedAt(HttpProxyClient.failurePhase(cause));
            result.complete(writeClientError ? failure : failure.deferError());
        } else {
            clientCtx.close();
            result.complete(HttpProxyClient.ProxyResult.gateway(502, elapsed, false, false));
        }
    }

    private void cancelHandshakeTimeout() {
        ScheduledFuture<?> timeout = handshakeTimeout;
        if (timeout != null) {
            timeout.cancel(false);
        }
    }

    /** 拷一份空 body 的完整请求，只给服务端握手读头。 */
    private static FullHttpRequest clientHandshakeRequest(HttpRequest request) {
        DefaultFullHttpRequest full = new DefaultFullHttpRequest(
                request.protocolVersion(),
                request.method(),
                request.uri(),
                Unpooled.EMPTY_BUFFER);
        full.headers().set(request.headers());
        return full;
    }

    private static void prepareClientPipeline(ChannelHandlerContext clientCtx, int streamIdleTimeoutSeconds) {
        var pipeline = clientCtx.pipeline();
        if (pipeline.get("inboundIdleCloser") != null) {
            pipeline.remove("inboundIdleCloser");
        }
        IdleStateHandler existingIdleHandler = pipeline.get(IdleStateHandler.class);
        if (existingIdleHandler != null) {
            pipeline.remove(existingIdleHandler);
        }
        removeIfPresent(pipeline, HttpObjectAggregator.class);
        removeIfPresent(pipeline, HttpServerKeepAliveHandler.class);
        // 升级之后这条连接不再走 HTTP 请求生命周期：把 HTTP 请求处理器摘掉，
        // 避免它在 RelayHandler 之前消费 WebSocketFrame。
        removeIfPresent(pipeline, GatewayHttpServerHandler.class);
        if (streamIdleTimeoutSeconds > 0) {
            pipeline.addLast("roverWebSocketIdle",
                    new IdleStateHandler(streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
        }
    }

    private static void removeIfPresent(ChannelPipeline pipeline, Class<? extends ChannelHandler> type) {
        ChannelHandler handler = pipeline.get(type);
        if (handler != null) {
            pipeline.remove(handler);
        }
    }
}
