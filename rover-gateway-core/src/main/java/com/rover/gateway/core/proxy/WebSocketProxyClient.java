package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.server.IoTransport;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import java.net.ConnectException;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Dedicated, non-pooled bidirectional WebSocket connections. */
final class WebSocketProxyClient {

    private static final int HANDSHAKE_AGGREGATOR_MAX_BYTES = 8192;
    private static final int DEFAULT_WS_PORT = 80;
    private static final int DEFAULT_WSS_PORT = 443;
    private static final long DRAIN_POLL_INTERVAL_MILLIS = 20L;

    private final int connectTimeoutMillis;
    private final int handshakeTimeoutMillis;
    private final int maxConnections;
    private final int streamIdleTimeoutSeconds;
    /** 单帧载荷上限；超限由解码器按 RFC 以 1009 关闭会话。 */
    private final int maxFramePayloadBytes;
    private final IoTransport ioTransport;
    private final LongLivedRegistry registry;
    private final StreamAdmission admission;
    private final OutboundTlsSupport.Holder outboundTls;
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final Set<WebSocketRelaySession> sessions = ConcurrentHashMap.newKeySet();
    private volatile EventLoopGroup fallbackGroup;

    WebSocketProxyClient(int connectTimeoutMillis, int handshakeTimeoutMillis, LongLivedRegistry registry,
                         StreamAdmission admission, GatewayOptions options) {
        GatewayOptions effective = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.registry = registry;
        this.admission = admission;
        this.outboundTls = OutboundTlsSupport.resolveOrDefault();
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
        this.ioTransport = IoTransport.resolve(effective.ioTransport());
        this.maxConnections = effective.maxWebSocketConnections();
        this.streamIdleTimeoutSeconds = effective.streamIdleTimeoutSeconds();
        this.maxFramePayloadBytes = effective.webSocketMaxFramePayloadBytes();
    }

    int activeConnectionCount() {
        return activeConnections.get();
    }

    int maxFramePayloadBytes() {
        return maxFramePayloadBytes;
    }

    long retryAfterSeconds() {
        return admission.retryAfterSeconds();
    }

    LongLivedRegistry.Registration registerSession(
            WebSocketRelaySession session,
            ProxyOptions.StreamOwner owner,
            String targetUrl,
            Channel upstream) {
        return registry.register(
                LongLivedRegistry.Kind.WEBSOCKET,
                owner,
                LongLivedRegistry.hostPortOf(targetUrl),
                upstream,
                session::sendGoingAway);
    }

    void trackSession(WebSocketRelaySession session) {
        sessions.add(session);
    }

    void removeSession(WebSocketRelaySession session) {
        sessions.remove(session);
    }

    /**
     * 停机排空：给每个会话的两端发 Close 1001，等对端应答（由 RelayHandler 收尾），
     * 超时仍未结束的会话在随后的 {@link #close()} 里强制断开。
     */
    void drain(long timeoutMillis) {
        for (WebSocketRelaySession session : sessions) {
            session.sendGoingAway();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!sessions.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(DRAIN_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static boolean isWebSocketRequest(HttpRequest request) {
        return request != null
                && "websocket".equalsIgnoreCase(request.headers().get(HttpHeaderNames.UPGRADE, "").trim())
                && request.headers().getAll(HttpHeaderNames.CONNECTION).stream()
                        .anyMatch(value -> ProxyHeaderSupport.hasToken(value, "upgrade"));
    }

    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options) {
        long startNanos = System.nanoTime();
        // 路由级覆盖：空闲超时（0=不限）和握手超时
        int sessionIdleSeconds = options.streamIdleOr(streamIdleTimeoutSeconds);
        int sessionHandshakeMillis = (int) Math.min(
                Integer.MAX_VALUE, options.requestTimeoutOr(handshakeTimeoutMillis));
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();

        if (!validateHandshakeRequest(clientCtx, request, body, startNanos, result)) {
            return result;
        }

        // 准入：单 IP 并发 + 建连速率。WebSocket 在 Upgrade 头里就知道是长连接，握手前就能拒绝，不碰上游
        WebSocketRelaySession.Slot slotReleased = admitAndReserve(clientCtx, request, body, startNanos, result);
        if (slotReleased == null) {
            return result;
        }

        AtomicReference<Channel> upstreamRef = new AtomicReference<>();
        watchClientDisconnect(clientCtx, upstreamRef, slotReleased, startNanos, result);

        URI upstreamUri = resolveWebSocketUri(targetUrl, clientCtx, slotReleased, startNanos, result);
        if (upstreamUri == null) {
            return result;
        }

        connectUpstream(clientCtx, request, targetUrl, upstreamUri, writeClientError, options,
                slotReleased, sessionIdleSeconds, sessionHandshakeMillis, startNanos, upstreamRef, result);
        return result;
    }

    void close() {
        for (WebSocketRelaySession session : sessions) {
            session.close();
        }
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
    }

    void releaseReservation(WebSocketRelaySession.Slot slot) {
        if (slot.compareAndSet(false, true)) {
            activeConnections.updateAndGet(value -> Math.max(0, value - 1));
            slot.permit.release();
        }
    }

    private boolean validateHandshakeRequest(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            InboundBodyPipe body,
            long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        if (!"GET".equalsIgnoreCase(request.method().name()) || hasRequestBody(request)) {
            body.abort();
            writeError(clientCtx, HttpResponseStatus.BAD_REQUEST,
                    "WebSocket upgrade requires an empty GET request");
            result.complete(HttpProxyClient.ProxyResult.gateway(
                    400, ProxyHeaderSupport.elapsedMillis(startNanos), false, false));
            return false;
        }
        String version = request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_VERSION);
        if (version != null && !WebSocketVersion.V13.toHttpHeaderValue().equals(version.trim())) {
            // RFC 6455 4.4：版本不支持回 426，并在 Sec-WebSocket-Version 里告知支持的版本。
            body.abort();
            ProxyHeaderSupport.markResponseStarted(clientCtx, 426);
            DefaultFullHttpResponse upgradeRequired = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.UPGRADE_REQUIRED, Unpooled.EMPTY_BUFFER);
            upgradeRequired.headers()
                    .set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, WebSocketVersion.V13.toHttpHeaderValue())
                    .setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            clientCtx.writeAndFlush(upgradeRequired);
            result.complete(HttpProxyClient.ProxyResult.gateway(
                    426, ProxyHeaderSupport.elapsedMillis(startNanos), false, false));
            return false;
        }
        return true;
    }

    private WebSocketRelaySession.Slot admitAndReserve(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            InboundBodyPipe body,
            long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        StreamAdmission.Decision decision = admission.admit(
                admission.clientIp(clientCtx.channel().remoteAddress(), request.headers()));
        if (!decision.admitted()) {
            body.abort();
            HttpResponseStatus status = ProxyHeaderSupport.rejectionStatus(decision.verdict());
            ProxyHeaderSupport.writeStreamRejection(
                    clientCtx, status,
                    ProxyHeaderSupport.rejectionMessage(decision.verdict()),
                    admission.retryAfterSeconds());
            result.complete(HttpProxyClient.ProxyResult.rejected(
                    status.code(), ProxyHeaderSupport.elapsedMillis(startNanos)));
            return null;
        }
        if (!reserveConnection()) {
            decision.permit().release();
            body.abort();
            ProxyHeaderSupport.writeStreamRejection(
                    clientCtx, HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "WebSocket connection limit reached", admission.retryAfterSeconds());
            result.complete(HttpProxyClient.ProxyResult.rejected(
                    503, ProxyHeaderSupport.elapsedMillis(startNanos)));
            return null;
        }
        return new WebSocketRelaySession.Slot(decision.permit());
    }

    private void watchClientDisconnect(
            ChannelHandlerContext clientCtx,
            AtomicReference<Channel> upstreamRef,
            WebSocketRelaySession.Slot slotReleased,
            long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        clientCtx.channel().closeFuture().addListener(ignored -> {
            Channel upstream = upstreamRef.get();
            if (!result.isDone()) {
                releaseReservation(slotReleased);
                if (upstream != null) {
                    upstream.close();
                }
                result.complete(HttpProxyClient.ProxyResult.gateway(
                        499, ProxyHeaderSupport.elapsedMillis(startNanos), false, false));
            }
        });
    }

    private URI resolveWebSocketUri(
            String targetUrl,
            ChannelHandlerContext clientCtx,
            WebSocketRelaySession.Slot slotReleased,
            long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        try {
            URI target = URI.create(targetUrl);
            String scheme = target.getScheme();
            if (scheme == null || target.getHost() == null) {
                throw new IllegalArgumentException(
                        "WebSocket proxy supports http/https (ws/wss) upstreams only");
            }
            if ("http".equalsIgnoreCase(scheme) || "ws".equalsIgnoreCase(scheme)) {
                return URI.create("ws" + targetUrl.substring(targetUrl.indexOf(':')));
            }
            if ("https".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)) {
                return URI.create("wss" + targetUrl.substring(targetUrl.indexOf(':')));
            }
            throw new IllegalArgumentException(
                    "WebSocket proxy supports http/https (ws/wss) upstreams only");
        } catch (Exception error) {
            releaseReservation(slotReleased);
            writeError(clientCtx, HttpResponseStatus.BAD_GATEWAY, "Invalid WebSocket upstream");
            result.complete(HttpProxyClient.ProxyResult.gateway(
                    502, ProxyHeaderSupport.elapsedMillis(startNanos), false, false));
            return null;
        }
    }

    private void connectUpstream(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            URI upstreamUri,
            boolean writeClientError,
            ProxyOptions options,
            WebSocketRelaySession.Slot slotReleased,
            int sessionIdleSeconds,
            int sessionHandshakeMillis,
            long startNanos,
            AtomicReference<Channel> upstreamRef,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        HttpHeaders extraHeaders = ProxyHeaderSupport.copyWebSocketHandshakeHeaders(request.headers());
        String protocols = request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL);
        WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                upstreamUri, WebSocketVersion.V13, protocols, false, extraHeaders, maxFramePayloadBytes);
        EventLoop loop = outboundLoop(clientCtx);
        boolean tls = "wss".equalsIgnoreCase(upstreamUri.getScheme());
        int port = upstreamUri.getPort() > 0
                ? upstreamUri.getPort()
                : (tls ? DEFAULT_WSS_PORT : DEFAULT_WS_PORT);
        Bootstrap bootstrap = new Bootstrap()
                .group(loop)
                .channel(ioTransport.clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(upstreamUri.getHost(), port)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        if (tls) {
                            channel.pipeline().addLast(
                                    "ssl", outboundTls.newSslHandler(channel.alloc(), upstreamUri.getHost(), port));
                        }
                        channel.pipeline()
                                .addLast(new HttpClientCodec())
                                .addLast(new HttpObjectAggregator(HANDSHAKE_AGGREGATOR_MAX_BYTES))
                                .addLast(new WebSocketUpstreamHandshakeHandler(
                                        WebSocketProxyClient.this,
                                        clientCtx, request, handshaker, result, startNanos, targetUrl,
                                        writeClientError, slotReleased, sessionIdleSeconds,
                                        sessionHandshakeMillis, options));
                    }
                });

        try {
            bootstrap.connect().addListener(connect -> onUpstreamConnect(
                    connect, clientCtx, handshaker, writeClientError,
                    slotReleased, startNanos, upstreamRef, result));
        } catch (Exception error) {
            releaseReservation(slotReleased);
            if (writeClientError) {
                ProxyHeaderSupport.writeProxyError(
                        clientCtx, HttpResponseStatus.BAD_GATEWAY, "WebSocket upstream connection failed");
            }
            HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                            502, ProxyHeaderSupport.elapsedMillis(startNanos), true, false)
                    .failedAt(HttpProxyClient.failurePhase(error));
            result.complete(writeClientError ? failure : failure.deferError());
        }
    }

    private void onUpstreamConnect(
            io.netty.util.concurrent.Future<? super Void> connect,
            ChannelHandlerContext clientCtx,
            WebSocketClientHandshaker handshaker,
            boolean writeClientError,
            WebSocketRelaySession.Slot slotReleased,
            long startNanos,
            AtomicReference<Channel> upstreamRef,
            CompletableFuture<HttpProxyClient.ProxyResult> result) {
        if (!connect.isSuccess()) {
            releaseReservation(slotReleased);
            if (result.isDone()) {
                return;
            }
            Throwable cause = connect.cause();
            boolean connectionFailure = cause instanceof ConnectException
                    || cause instanceof TimeoutException
                    || cause.getClass().getName().contains("ConnectTimeout");
            HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                            502, ProxyHeaderSupport.elapsedMillis(startNanos),
                            connectionFailure, connectionFailure)
                    .failedAt(HttpProxyClient.failurePhase(cause));
            if (writeClientError) {
                ProxyHeaderSupport.writeProxyError(
                        clientCtx, HttpResponseStatus.BAD_GATEWAY, "WebSocket upstream connection failed");
            }
            result.complete(writeClientError ? failure : failure.deferError());
            return;
        }
        Channel upstream = ((ChannelFuture) connect).channel();
        upstreamRef.set(upstream);
        if (result.isDone()) {
            upstream.close();
            return;
        }
        handshaker.handshake(upstream).addListener(handshake -> {
            if (!handshake.isSuccess() && !result.isDone()) {
                upstream.close();
            }
        });
    }

    private boolean reserveConnection() {
        while (true) {
            int current = activeConnections.get();
            if (current >= maxConnections) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private EventLoop outboundLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (ioTransport.sameFamily(loop)) {
            return loop;
        }
        return fallbackGroup().next();
    }

    private synchronized EventLoopGroup fallbackGroup() {
        if (fallbackGroup == null) {
            fallbackGroup = ioTransport.newGroup(1);
        }
        return fallbackGroup;
    }

    private static boolean hasRequestBody(HttpRequest request) {
        return request instanceof FullHttpRequest full && full.content().isReadable()
                || request.headers().getInt(HttpHeaderNames.CONTENT_LENGTH, 0) > 0
                || request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
    }

    private static void writeError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        ProxyHeaderSupport.markResponseStarted(ctx, status.code());
        ProxyHeaderSupport.writeProxyError(ctx, status, message);
    }
}
