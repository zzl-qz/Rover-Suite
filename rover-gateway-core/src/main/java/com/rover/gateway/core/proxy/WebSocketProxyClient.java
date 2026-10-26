package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;

/** Dedicated, non-pooled bidirectional WebSocket connections. */
@Slf4j
final class WebSocketProxyClient {

    private static final int MAX_FRAME_PAYLOAD_BYTES = 1_048_576;

    private final int connectTimeoutMillis;
    private final int handshakeTimeoutMillis;
    private final int maxConnections;
    private final int streamIdleTimeoutSeconds;
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private volatile EventLoopGroup fallbackGroup;

    WebSocketProxyClient(int connectTimeoutMillis, int handshakeTimeoutMillis) {
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
        this.maxConnections = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS,
                GatewayDefaults.defaultMaxWebSocketConnections());
        this.streamIdleTimeoutSeconds = Integer.getInteger(
                GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS);
    }

    static boolean isWebSocketRequest(HttpRequest request) {
        return request != null
                && "websocket".equalsIgnoreCase(request.headers().get(HttpHeaderNames.UPGRADE, "").trim())
                && hasToken(request.headers().get(HttpHeaderNames.CONNECTION), "upgrade");
    }

    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError) {
        long startNanos = System.nanoTime();
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        if (!"GET".equalsIgnoreCase(request.method().name()) || hasRequestBody(request)) {
            body.abort();
            writeError(clientCtx, HttpResponseStatus.BAD_REQUEST, "WebSocket upgrade requires an empty GET request");
            result.complete(HttpProxyClient.ProxyResult.gateway(400, elapsedMillis(startNanos), false, false));
            return result;
        }
        if (!reserveConnection()) {
            writeError(clientCtx, HttpResponseStatus.SERVICE_UNAVAILABLE, "WebSocket connection limit reached");
            result.complete(HttpProxyClient.ProxyResult.gateway(503, elapsedMillis(startNanos), false, false));
            return result;
        }
        AtomicBoolean slotReleased = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Channel> upstreamRef = new java.util.concurrent.atomic.AtomicReference<>();
        clientCtx.channel().closeFuture().addListener(ignored -> {
            Channel upstream = upstreamRef.get();
            if (!result.isDone()) {
                releaseReservation(slotReleased);
                if (upstream != null) {
                    upstream.close();
                }
                result.complete(HttpProxyClient.ProxyResult.gateway(499, elapsedMillis(startNanos), false, false));
            }
        });

        URI upstreamUri;
        try {
            URI target = URI.create(targetUrl);
            if (!"http".equalsIgnoreCase(target.getScheme()) || target.getHost() == null) {
                throw new IllegalArgumentException("WebSocket proxy currently supports http:// (ws://) upstreams only");
            }
            upstreamUri = URI.create("ws" + targetUrl.substring(targetUrl.indexOf(':')));
        } catch (Exception error) {
            releaseReservation(slotReleased);
            writeError(clientCtx, HttpResponseStatus.BAD_GATEWAY, "Invalid WebSocket upstream");
            result.complete(HttpProxyClient.ProxyResult.gateway(502, elapsedMillis(startNanos), false, false));
            return result;
        }

        HttpHeaders extraHeaders = copyHandshakeHeaders(request.headers());
        String protocols = request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL);
        WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                upstreamUri, WebSocketVersion.V13, protocols, false, extraHeaders, MAX_FRAME_PAYLOAD_BYTES);
        EventLoop loop = outboundLoop(clientCtx);
        int port = upstreamUri.getPort() > 0 ? upstreamUri.getPort() : 80;
        Bootstrap bootstrap = new Bootstrap()
                .group(loop)
                .channel(IoTransport.current().clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(upstreamUri.getHost(), port)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline()
                                .addLast(new HttpClientCodec())
                                .addLast(new HttpObjectAggregator(8192))
                                .addLast(new UpstreamHandshakeHandler(
                                        clientCtx, request, handshaker, result, startNanos, targetUrl,
                                        writeClientError, slotReleased, streamIdleTimeoutSeconds,
                                        handshakeTimeoutMillis));
                    }
                });

        try {
            bootstrap.connect().addListener(connect -> {
                if (!connect.isSuccess()) {
                    releaseReservation(slotReleased);
                    Throwable cause = connect.cause();
                    boolean connectionFailure = cause instanceof ConnectException
                            || cause instanceof TimeoutException
                            || cause.getClass().getName().contains("ConnectTimeout");
                    HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                            connectionFailure ? 502 : 502,
                            elapsedMillis(startNanos), connectionFailure, connectionFailure)
                            .failedAt(HttpProxyClient.failurePhase(cause));
                    if (writeClientError) {
                        HttpProxyClient.writeProxyError(clientCtx, HttpResponseStatus.BAD_GATEWAY,
                                "WebSocket upstream connection failed");
                    }
                    result.complete(failure);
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
            });
        } catch (Exception error) {
            releaseReservation(slotReleased);
            if (writeClientError) {
                HttpProxyClient.writeProxyError(clientCtx, HttpResponseStatus.BAD_GATEWAY,
                        "WebSocket upstream connection failed");
            }
            result.complete(HttpProxyClient.ProxyResult.gateway(502, elapsedMillis(startNanos), true, false)
                    .failedAt(HttpProxyClient.failurePhase(error)));
        }
        return result;
    }

    void close() {
        for (Session session : sessions) {
            session.close();
        }
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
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

    private void releaseReservation() {
        activeConnections.updateAndGet(value -> Math.max(0, value - 1));
    }

    private void releaseReservation(AtomicBoolean slotReleased) {
        if (slotReleased.compareAndSet(false, true)) {
            releaseReservation();
        }
    }

    private EventLoop outboundLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (IoTransport.current().sameFamily(loop)) {
            return loop;
        }
        return fallbackGroup().next();
    }

    private synchronized EventLoopGroup fallbackGroup() {
        if (fallbackGroup == null) {
            fallbackGroup = IoTransport.current().newGroup(1);
        }
        return fallbackGroup;
    }

    private static boolean hasRequestBody(HttpRequest request) {
        return request instanceof FullHttpRequest full && full.content().isReadable()
                || request.headers().getInt(HttpHeaderNames.CONTENT_LENGTH, 0) > 0
                || request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING);
    }

    private static HttpHeaders copyHandshakeHeaders(HttpHeaders source) {
        HttpHeaders copy = new io.netty.handler.codec.http.DefaultHttpHeaders();
        for (Map.Entry<String, String> header : source) {
            String name = header.getKey();
            if (name.equalsIgnoreCase(HttpHeaderNames.HOST.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.CONNECTION.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.UPGRADE.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.CONTENT_LENGTH.toString())
                    || name.equalsIgnoreCase(HttpHeaderNames.TRANSFER_ENCODING.toString())
                    || name.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-")) {
                continue;
            }
            copy.add(name, header.getValue());
        }
        return copy;
    }

    private static boolean hasToken(String value, String expected) {
        if (value == null) {
            return false;
        }
        for (String token : value.split(",")) {
            if (expected.equalsIgnoreCase(token.trim())) {
                return true;
            }
        }
        return false;
    }

    private static void writeError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        HttpProxyClient.markResponseStarted(ctx, status.code());
        HttpProxyClient.writeProxyError(ctx, status, message);
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
    }

    private final class UpstreamHandshakeHandler extends ChannelInboundHandlerAdapter {
        private final ChannelHandlerContext clientCtx;
        private final HttpRequest inboundRequest;
        private final WebSocketClientHandshaker clientHandshaker;
        private final CompletableFuture<HttpProxyClient.ProxyResult> result;
        private final long startNanos;
        private final String targetUrl;
        private final boolean writeClientError;
        private final AtomicBoolean completed = new AtomicBoolean();
        private final AtomicBoolean slotReleased;
        private final int streamIdleTimeoutSeconds;
        private final int handshakeTimeoutMillis;
        private ScheduledFuture<?> handshakeTimeout;
        private Channel upstream;

        private UpstreamHandshakeHandler(
                ChannelHandlerContext clientCtx,
                HttpRequest inboundRequest,
                WebSocketClientHandshaker clientHandshaker,
                CompletableFuture<HttpProxyClient.ProxyResult> result,
                long startNanos,
                String targetUrl,
                boolean writeClientError,
                AtomicBoolean slotReleased,
                int streamIdleTimeoutSeconds,
                int handshakeTimeoutMillis) {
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
                    ReferenceCountUtil.release(msg);
                    fail(ctx, new IOException("invalid WebSocket handshake response"));
                    return;
                }
                if (response.status().code() != 101) {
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
                        "ws://localhost" + inboundRequest.uri(), selectedProtocol, false, MAX_FRAME_PAYLOAD_BYTES);
                WebSocketServerHandshaker serverHandshaker = factory.newHandshaker(inboundRequest);
                if (serverHandshaker == null) {
                    fail(ctx, new IOException("unsupported WebSocket version"));
                    return;
                }
                Session session = new Session(upstream, clientCtx.channel(), slotReleased);
                sessions.add(session);
                if (streamIdleTimeoutSeconds > 0) {
                    upstream.pipeline().addLast(new IdleStateHandler(
                            streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
                }
                upstream.pipeline().addLast(new RelayHandler(session, upstream, clientCtx.channel()));
                clientCtx.channel().eventLoop().execute(() -> {
                    if (!clientCtx.channel().isActive()) {
                        session.close();
                        fail(ctx, new IOException("WebSocket client disconnected during handshake"));
                        return;
                    }
                    prepareClientPipeline(clientCtx);
                    HttpProxyClient.markResponseStarted(clientCtx, 101);
                    serverHandshaker.handshake(clientCtx.channel(), inboundRequest).addListener(handshake -> {
                        if (!handshake.isSuccess()) {
                            session.close();
                            fail(ctx, handshake.cause());
                            return;
                        }
                        if (!completed.compareAndSet(false, true)) {
                            session.close();
                            return;
                        }
                        clientCtx.pipeline().addLast(new RelayHandler(session, clientCtx.channel(), upstream));
                        result.complete(HttpProxyClient.ProxyResult.upstream(101, elapsedMillis(startNanos)));
                        cancelHandshakeTimeout();
                        log.debug("WebSocket proxy established target={}, active={}",
                                HttpProxyClient.redactTargetUrl(targetUrl), activeConnections.get());
                    });
                });
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private void forwardHandshakeRejection(FullHttpResponse response) {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            releaseSlot();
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
            HttpProxyClient.markResponseStarted(clientCtx, response.status().code());
            clientCtx.writeAndFlush(copy).addListener(ChannelFutureListener.CLOSE);
            result.complete(HttpProxyClient.ProxyResult.upstream(
                    response.status().code(), elapsedMillis(startNanos)));
        }

        private void fail(ChannelHandlerContext ctx, Throwable cause) {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            releaseSlot();
            cancelHandshakeTimeout();
            if (upstream != null) {
                upstream.close();
            }
            if (!HttpProxyClient.isResponseStarted(clientCtx)) {
                boolean connectionFailure = cause instanceof ConnectException
                        || cause instanceof TimeoutException
                        || cause.getClass().getName().contains("ConnectTimeout");
                if (writeClientError) {
                    HttpProxyClient.writeProxyError(clientCtx, HttpResponseStatus.BAD_GATEWAY,
                            "WebSocket upstream handshake failed");
                }
                result.complete(HttpProxyClient.ProxyResult.gateway(
                        502, elapsedMillis(startNanos), connectionFailure, connectionFailure)
                        .failedAt(HttpProxyClient.failurePhase(cause)));
            } else {
                clientCtx.close();
                result.complete(HttpProxyClient.ProxyResult.gateway(502, elapsedMillis(startNanos), false, false));
            }
        }

        private void releaseSlot() {
            releaseReservation(slotReleased);
        }

        private void cancelHandshakeTimeout() {
            ScheduledFuture<?> timeout = handshakeTimeout;
            if (timeout != null) {
                timeout.cancel(false);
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
    }

    private void prepareClientPipeline(ChannelHandlerContext clientCtx) {
        var pipeline = clientCtx.pipeline();
        if (pipeline.get("inboundIdleCloser") != null) {
            pipeline.remove("inboundIdleCloser");
        }
        IdleStateHandler existingIdleHandler = pipeline.get(IdleStateHandler.class);
        if (existingIdleHandler != null) {
            pipeline.remove(existingIdleHandler);
        }
        if (streamIdleTimeoutSeconds > 0) {
            pipeline.addLast("roverWebSocketIdle",
                    new IdleStateHandler(streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
        }
    }

    private final class Session {
        private final Channel upstream;
        private final Channel downstream;
        private final AtomicBoolean slotReleased;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Session(Channel upstream, Channel downstream, AtomicBoolean slotReleased) {
            this.upstream = upstream;
            this.downstream = downstream;
            this.slotReleased = slotReleased;
            upstream.closeFuture().addListener(ignored -> close());
            downstream.closeFuture().addListener(ignored -> close());
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            sessions.remove(this);
            upstream.close();
            downstream.close();
            if (slotReleased.compareAndSet(false, true)) {
                releaseReservation();
            }
        }
    }

    private final class RelayHandler extends ChannelInboundHandlerAdapter {
        private final Session session;
        private final Channel peer;

        private RelayHandler(Session session, Channel source, Channel peer) {
            this.session = session;
            this.peer = peer;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof WebSocketFrame)) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (!peer.isActive()) {
                ReferenceCountUtil.release(msg);
                session.close();
                return;
            }
            ChannelFuture write = peer.writeAndFlush(msg);
            if (msg instanceof CloseWebSocketFrame) {
                write.addListener(ignored -> session.close());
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
                    && streamIdleTimeoutSeconds > 0) {
                session.close();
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
}
