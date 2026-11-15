package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.flow.FlowControlHandler;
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
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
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

    private static final long CLOSE_HANDSHAKE_TIMEOUT_SECONDS = 5;
    /** RFC 6455 状态码 1001 Going Away：网关停机时通知两端。 */
    private static final int CLOSE_GOING_AWAY = 1001;

    private final int connectTimeoutMillis;
    private final int handshakeTimeoutMillis;
    private final int maxConnections;
    private final int streamIdleTimeoutSeconds;
    /** 单帧载荷上限；超限由解码器按 RFC 以 1009 关闭会话。 */
    private final int maxFramePayloadBytes;
    private final LongLivedRegistry registry;
    private final StreamAdmission admission;
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private volatile EventLoopGroup fallbackGroup;

    WebSocketProxyClient(int connectTimeoutMillis, int handshakeTimeoutMillis, LongLivedRegistry registry,
                         StreamAdmission admission) {
        this.registry = registry;
        this.admission = admission;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
        this.maxConnections = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS,
                GatewayDefaults.defaultMaxWebSocketConnections());
        this.streamIdleTimeoutSeconds = Integer.getInteger(
                GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS);
        this.maxFramePayloadBytes = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES,
                GatewayDefaults.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES);
    }

    int activeConnectionCount() {
        return activeConnections.get();
    }

    /**
     * 停机排空：给每个会话的两端发 Close 1001，等对端应答（由 RelayHandler 收尾），
     * 超时仍未结束的会话在随后的 {@link #close()} 里强制断开。
     */
    void drain(long timeoutMillis) {
        for (Session session : sessions) {
            session.sendGoingAway();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!sessions.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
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
                        .anyMatch(value -> hasToken(value, "upgrade"));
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
        int sessionHandshakeMillis = (int) Math.min(Integer.MAX_VALUE, options.requestTimeoutOr(handshakeTimeoutMillis));
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        if (!"GET".equalsIgnoreCase(request.method().name()) || hasRequestBody(request)) {
            body.abort();
            writeError(clientCtx, HttpResponseStatus.BAD_REQUEST, "WebSocket upgrade requires an empty GET request");
            result.complete(HttpProxyClient.ProxyResult.gateway(400, elapsedMillis(startNanos), false, false));
            return result;
        }
        String version = request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_VERSION);
        if (version != null && !WebSocketVersion.V13.toHttpHeaderValue().equals(version.trim())) {
            // RFC 6455 4.4：版本不支持回 426，并在 Sec-WebSocket-Version 里告知支持的版本。
            body.abort();
            HttpProxyClient.markResponseStarted(clientCtx, 426);
            io.netty.handler.codec.http.DefaultFullHttpResponse upgradeRequired =
                    new io.netty.handler.codec.http.DefaultFullHttpResponse(
                            HttpVersion.HTTP_1_1, HttpResponseStatus.UPGRADE_REQUIRED, Unpooled.EMPTY_BUFFER);
            upgradeRequired.headers()
                    .set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, WebSocketVersion.V13.toHttpHeaderValue())
                    .setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            clientCtx.writeAndFlush(upgradeRequired);
            result.complete(HttpProxyClient.ProxyResult.gateway(426, elapsedMillis(startNanos), false, false));
            return result;
        }
        // 准入：单 IP 并发 + 建连速率。WebSocket 在 Upgrade 头里就知道是长连接，握手前就能拒绝，不碰上游
        StreamAdmission.Decision decision = admission.admit(
                admission.clientIp(clientCtx.channel().remoteAddress(), request.headers()));
        if (!decision.admitted()) {
            body.abort();
            HttpResponseStatus status = HttpProxyClient.rejectionStatus(decision.verdict());
            HttpProxyClient.writeStreamRejection(clientCtx, status,
                    HttpProxyClient.rejectionMessage(decision.verdict()), admission.retryAfterSeconds());
            result.complete(HttpProxyClient.ProxyResult.rejected(status.code(), elapsedMillis(startNanos)));
            return result;
        }
        if (!reserveConnection()) {
            decision.permit().release();
            body.abort();
            HttpProxyClient.writeStreamRejection(clientCtx, HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "WebSocket connection limit reached", admission.retryAfterSeconds());
            result.complete(HttpProxyClient.ProxyResult.rejected(503, elapsedMillis(startNanos)));
            return result;
        }
        Slot slotReleased = new Slot(decision.permit());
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
                upstreamUri, WebSocketVersion.V13, protocols, false, extraHeaders, maxFramePayloadBytes);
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
                                        writeClientError, slotReleased, sessionIdleSeconds,
                                        sessionHandshakeMillis, options));
                    }
                });

        try {
            bootstrap.connect().addListener(connect -> {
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
                            502,
                            elapsedMillis(startNanos), connectionFailure, connectionFailure)
                            .failedAt(HttpProxyClient.failurePhase(cause));
                    if (writeClientError) {
                        HttpProxyClient.writeProxyError(clientCtx, HttpResponseStatus.BAD_GATEWAY,
                                "WebSocket upstream connection failed");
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
            });
        } catch (Exception error) {
            releaseReservation(slotReleased);
            if (writeClientError) {
                HttpProxyClient.writeProxyError(clientCtx, HttpResponseStatus.BAD_GATEWAY,
                        "WebSocket upstream connection failed");
            }
            HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                    502, elapsedMillis(startNanos), true, false).failedAt(HttpProxyClient.failurePhase(error));
            result.complete(writeClientError ? failure : failure.deferError());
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

    private void releaseReservation(Slot slot) {
        if (slot.compareAndSet(false, true)) {
            releaseReservation();
            slot.permit.release();
        }
    }

    /** 一个 WebSocket 会话占的两种名额（总量 + 单 IP）；置位即表示已归还，保证只还一次。 */
    private static final class Slot extends AtomicBoolean {
        private final StreamAdmission.Permit permit;

        private Slot(StreamAdmission.Permit permit) {
            this.permit = permit;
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
        private final Slot slotReleased;
        private final int streamIdleTimeoutSeconds;
        private final int handshakeTimeoutMillis;
        private final ProxyOptions.StreamOwner owner;
        private final ProxyOptions options;
        private ScheduledFuture<?> handshakeTimeout;
        /** 上游握手是否已完成；完成后本处理器只做透传，不再拦截帧。 */
        private boolean handshakeCompleted;
        private Channel upstream;

        private UpstreamHandshakeHandler(
                ChannelHandlerContext clientCtx,
                HttpRequest inboundRequest,
                WebSocketClientHandshaker clientHandshaker,
                CompletableFuture<HttpProxyClient.ProxyResult> result,
                long startNanos,
                String targetUrl,
                boolean writeClientError,
                Slot slotReleased,
                int streamIdleTimeoutSeconds,
                int handshakeTimeoutMillis,
                ProxyOptions options) {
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
            // 握手已完成后本处理器不再介入：帧交给后面的 RelayHandler。
            if (handshakeCompleted) {
                ctx.fireChannelRead(msg);
                return;
            }
            try {
                if (!(msg instanceof FullHttpResponse response)) {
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
                // 握手完成后立刻把自己从上游管道摘掉：本处理器只认 FullHttpResponse，
                // 留在管道里会把后续 WebSocket 帧当成非法握手响应并 fail 掉整条连接，
                // 表现为双向中继都收不到帧。这里只登记一个「帧已见过」标记，
                // 真正的摘除在 channelRead 退出后由 eventLoop 执行，避免在回调中途改动管道。
                this.handshakeCompleted = true;
                upstream.eventLoop().execute(() -> {
                    if (upstream.pipeline().context(UpstreamHandshakeHandler.this) != null) {
                        upstream.pipeline().remove(UpstreamHandshakeHandler.this);
                    }
                });
                upstream.config().setAutoRead(true);
                WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                        "ws://localhost" + inboundRequest.uri(), selectedProtocol, false, maxFramePayloadBytes);
                WebSocketServerHandshaker serverHandshaker = factory.newHandshaker(inboundRequest);
                if (serverHandshaker == null) {
                    fail(ctx, new IOException("unsupported WebSocket version"));
                    return;
                }
                Session session = new Session(upstream, clientCtx.channel(), slotReleased, streamIdleTimeoutSeconds);
                session.registration = registry.register(
                        LongLivedRegistry.Kind.WEBSOCKET, owner, LongLivedRegistry.hostPortOf(targetUrl),
                        upstream, session::sendGoingAway);
                if (session.registration == null) {
                    rejectUnavailableStream();
                    return;
                }
                sessions.add(session);
// 握手用完就摘掉聚合器：它只服务 HTTP 响应聚合，
                // 留着会把后续 WebSocket 帧当成 HTTP 内容吞掉，导致双向都不通。
                HttpObjectAggregator aggregator = upstream.pipeline().get(HttpObjectAggregator.class);
                if (aggregator != null) {
                    upstream.pipeline().remove(aggregator);
                }
                // 101 和首帧可能随同一批字节到达。暂停读取，让已解码的帧排队，等下游握手成功再转发。
                upstream.config().setAutoRead(false);
                ctx.pipeline().replace(this, null, new FlowControlHandler());
                if (streamIdleTimeoutSeconds > 0) {
                    upstream.pipeline().addLast(new IdleStateHandler(
                            streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
                }
upstream.pipeline().addLast(new RelayHandler(session, clientCtx.channel()));
                session.watchChannelClosures();
                clientCtx.channel().eventLoop().execute(() -> handshakeClient(ctx, serverHandshaker, session));
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }

        private void handshakeClient(ChannelHandlerContext ctx, WebSocketServerHandshaker handshaker, Session session) {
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
                    HttpProxyClient.markResponseStarted(clientCtx, 101);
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
                    downstream.pipeline().addLast(new RelayHandler(session, upstream));
                    session.established = true;
                    cancelHandshakeTimeout();
                    options.established();
                    result.complete(HttpProxyClient.ProxyResult.upstream(101, elapsedMillis(startNanos)));
                    upstream.eventLoop().execute(() -> upstream.config().setAutoRead(downstream.isWritable()));
                    log.debug("WebSocket proxy established target={}, active={}",
                            HttpProxyClient.redactTargetUrl(targetUrl), activeConnections.get());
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
            releaseSlot();
            cancelHandshakeTimeout();
            if (clientCtx.channel().isActive()) {
                HttpProxyClient.writeStreamRejection(clientCtx, HttpResponseStatus.SERVICE_UNAVAILABLE,
                        "Stream route is no longer available", admission.retryAfterSeconds());
            }
            result.complete(HttpProxyClient.ProxyResult.rejected(503, elapsedMillis(startNanos)));
            upstream.close();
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
                HttpProxyClient.ProxyResult failure = HttpProxyClient.ProxyResult.gateway(
                        502, elapsedMillis(startNanos), connectionFailure, connectionFailure)
                        .failedAt(HttpProxyClient.failurePhase(cause));
                result.complete(writeClientError ? failure : failure.deferError());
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

    private void prepareClientPipeline(ChannelHandlerContext clientCtx, int streamIdleTimeoutSeconds) {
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
        // 升级之后这条连接不再走 HTTP 请求生命周期：把 HTTP 请求处理器摘掉。
        // 否则它会先于 RelayHandler 消费 WebSocketFrame（按 HttpContent 语义处理并释放），
        // 两个方向的中继都收不到帧。
        removeIfPresent(pipeline, com.rover.gateway.core.server.GatewayHttpServerHandler.class);
        if (streamIdleTimeoutSeconds > 0) {
            pipeline.addLast("roverWebSocketIdle",
                    new IdleStateHandler(streamIdleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
        }
    }

    private static void removeIfPresent(ChannelPipeline pipeline,
                                        Class<? extends ChannelHandler> type) {
        ChannelHandler handler = pipeline.get(type);
        if (handler != null) {
            pipeline.remove(handler);
        }
    }

    private final class Session {
        private final Channel upstream;
        private final Channel downstream;
        private final Slot slotReleased;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean closeFrameRelayed = new AtomicBoolean();
        private final AtomicBoolean draining = new AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicInteger drainAcks =
                new java.util.concurrent.atomic.AtomicInteger();
        /** 客户端侧握手完成、编码器就位之后才能写 Close 帧。 */
        private volatile boolean established;

        /** 停机、实例下线、路由撤销时给两端各发一个 Close 1001，之后收到两端应答（或超时）再关。 */
        private void sendGoingAway() {
            if (closed.get() || !draining.compareAndSet(false, true)) {
                return;
            }
            if (!established) {
                close();
                return;
            }
            closeFrameRelayed.set(true);
            for (Channel channel : new Channel[] {downstream, upstream}) {
                if (channel.isActive()) {
                    channel.writeAndFlush(new CloseWebSocketFrame(CLOSE_GOING_AWAY, "gateway draining"));
                }
            }
            // 对端不回 Close 也不能一直挂着：到点强制回收。
            try {
                downstream.eventLoop().schedule(this::close, CLOSE_HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (RuntimeException eventLoopTerminated) {
                close();
            }
        }

        // 任一方向有帧就算会话活跃：只推送或只上传的连接，另一侧的 channel 本来就读不到数据。
        private volatile long lastActivityNanos = System.nanoTime();

        private void touch() {
            lastActivityNanos = System.nanoTime();
        }

        private boolean idleLongerThan(long timeoutSeconds) {
            return System.nanoTime() - lastActivityNanos >= TimeUnit.SECONDS.toNanos(timeoutSeconds);
        }

        /** 本会话生效的空闲超时（路由级覆盖后的值），0 表示不限制。 */
        private final int idleSeconds;
        private volatile LongLivedRegistry.Registration registration;

        private Session(Channel upstream, Channel downstream, Slot slotReleased, int idleSeconds) {
            this.idleSeconds = idleSeconds;
            this.upstream = upstream;
            this.downstream = downstream;
            this.slotReleased = slotReleased;
        }

        private void watchChannelClosures() {
            upstream.closeFuture().addListener(ignored -> close());
            downstream.closeFuture().addListener(ignored -> close());
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            sessions.remove(this);
            LongLivedRegistry.Registration registered = registration;
            if (registered != null) {
                registered.release();
            }
            upstream.close();
            downstream.close();
            releaseReservation(slotReleased);
        }
    }

    private final class RelayHandler extends ChannelInboundHandlerAdapter {
        private final Session session;
        private final Channel peer;

        private RelayHandler(Session session, Channel peer) {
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
                    ctx.executor().schedule(session::close, CLOSE_HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
}
