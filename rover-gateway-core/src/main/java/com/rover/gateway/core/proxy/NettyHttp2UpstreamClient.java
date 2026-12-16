package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.server.IoTransport;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty HTTP/2 与 gRPC 出站多路复用客户端：
 * <ul>
 *   <li>支持明文 Prior Knowledge（{@code h2c://} / {@code grpc://}）与 TLS ALPN {@code h2}（{@code h2://} / {@code grpcs://}）；</li>
 *   <li>按 {@code (EventLoop, host, port, tls)} 复用单条父连接承载并发多流，自动合并并发建连请求并响应 {@code GOAWAY} 平滑重连；</li>
 *   <li>与入站共用 EventLoop，支持 gRPC 一元、服务端流、客户端流与双向流实时透传及 Trailing Headers 完整保真。</li>
 * </ul>
 */
@Slf4j
final class NettyHttp2UpstreamClient {

    /** gRPC 状态码：DEADLINE_EXCEEDED（对应 504 网关超时）。 */
    private static final int GRPC_STATUS_DEADLINE_EXCEEDED = 4;
    /** gRPC 状态码：UNAVAILABLE（对应 502 上游不可达）。 */
    private static final int GRPC_STATUS_UNAVAILABLE = 14;

    private final int connectTimeoutMillis;
    private final int idleTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;
    private final AtomicLong requestTimeoutMillis;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final IoTransport ioTransport;
    private final OutboundTlsSupport.Holder outboundTls;
    private final ConcurrentHashMap<ConnectionKey, CompletableFuture<Channel>> connections = new ConcurrentHashMap<>();
    private volatile EventLoopGroup fallbackGroup;

    NettyHttp2UpstreamClient(int connectTimeoutMillis, int requestTimeoutMillis, GatewayOptions options) {
        GatewayOptions effective = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.requestTimeoutMillis = new AtomicLong(requestTimeoutMillis);
        this.idleTimeoutSeconds = effective.outboundIdleTimeoutSeconds();
        this.streamIdleTimeoutSeconds = effective.streamIdleTimeoutSeconds();
        this.ioTransport = IoTransport.resolve(effective.ioTransport());
        this.outboundTls = OutboundTlsSupport.resolveOrDefault();
    }

    int getInFlightCount() {
        return inFlight.get();
    }

    void setRequestTimeoutMillis(long timeoutMillis) {
        this.requestTimeoutMillis.set(timeoutMillis);
    }

    /** 发起一次 HTTP/2 / gRPC 多路复用出站流转发。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options) {
        long startNanos = System.nanoTime();
        ProxyOptions effectiveOptions = options == null ? ProxyOptions.NONE : options;
        boolean grpc = ProxyHeaderSupport.isGrpcRequest(request);
        String effectiveTargetUrl;
        URI uri;
        try {
            effectiveTargetUrl = ProxyHeaderSupport.resolveTargetUrl(targetUrl, effectiveOptions.rewrittenRequestUri());
            uri = parseTarget(effectiveTargetUrl);
        } catch (Exception err) {
            if (writeClientError) {
                body.abort();
            }
            return CompletableFuture.completedFuture(
                    handleError(clientCtx, err, targetUrl, startNanos, writeClientError, grpc));
        }

        boolean tls = GatewaySystemProperties.isTlsScheme(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        EventLoop loop = outboundLoop(clientCtx);
        ConnectionKey key = new ConnectionKey(loop, uri.getHost(), port, tls);

        inFlight.incrementAndGet();
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        AtomicReference<StreamExchange> exchangeRef = new AtomicReference<>();

        body.whenAborted(() -> onInboundAborted(exchangeRef, loop, result, body, startNanos));
        if (result.isDone()) {
            return result;
        }

        acquireParentChannel(key).whenComplete((parent, err) -> {
            if (err != null) {
                if (writeClientError) {
                    body.abort();
                }
                finish(result, handleError(clientCtx, err, effectiveTargetUrl, startNanos, writeClientError, grpc));
                return;
            }
            openStreamAndSend(
                    key, parent, clientCtx, request, effectiveTargetUrl, uri, port, tls,
                    grpc, body, writeClientError, effectiveOptions, startNanos, result, exchangeRef);
        });
        return result;
    }

    /** 关闭全部 HTTP/2 父连接与备用事件循环组。 */
    void close() {
        for (CompletableFuture<Channel> future : connections.values()) {
            future.whenComplete((ch, err) -> {
                if (ch != null && ch.isOpen()) {
                    ch.close();
                }
            });
        }
        connections.clear();
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
    }

    void succeed(StreamExchange exchange, int statusCode) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        ProxyHeaderSupport.clearResponseStarted(exchange.clientCtx);
        finish(exchange.result, HttpProxyClient.ProxyResult.upstream(
                statusCode, ProxyHeaderSupport.elapsedMillis(exchange.startNanos)));
    }

    void fail(StreamExchange exchange, Throwable cause) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        if (exchange.stream != null && exchange.stream.isActive()) {
            exchange.stream.close();
        }
        if (exchange.writeClientError || ProxyHeaderSupport.isResponseStarted(exchange.clientCtx)) {
            exchange.body.abort();
        }
        finish(exchange.result, handleError(
                exchange.clientCtx, cause, exchange.targetUrl,
                exchange.startNanos, exchange.writeClientError, exchange.grpc));
    }

    void touchStreamIdleTimeout(StreamExchange exchange) {
        int idleSeconds = exchange.streamIdleSeconds;
        if (idleSeconds <= 0 || exchange.done.get() || exchange.stream == null) {
            return;
        }
        ScheduledFuture<?> previous = exchange.streamIdleTimeout;
        if (previous != null) {
            previous.cancel(false);
        }
        exchange.streamIdleTimeout = exchange.stream.eventLoop().schedule(
                () -> fail(exchange, new TimeoutException("HTTP/2 stream idle timeout")),
                idleSeconds,
                TimeUnit.SECONDS);
    }

    private void openStreamAndSend(
            ConnectionKey key,
            Channel parent,
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            URI uri,
            int port,
            boolean tls,
            boolean grpc,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options,
            long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result,
            AtomicReference<StreamExchange> exchangeRef) {
        if (result.isDone()) {
            return;
        }
        if (!parent.isActive()) {
            evictConnection(key, parent);
            if (writeClientError) {
                body.abort();
            }
            finish(result, handleError(clientCtx, new IOException("HTTP/2 parent connection closed"),
                    targetUrl, startNanos, writeClientError, grpc));
            return;
        }

        StreamExchange exchange = new StreamExchange(
                clientCtx, request, targetUrl, body, writeClientError, grpc,
                options, options.streamIdleOr(streamIdleTimeoutSeconds), startNanos, result);
        exchangeRef.set(exchange);

        Http2StreamChannelBootstrap streamBootstrap = new Http2StreamChannelBootstrap(parent);
        streamBootstrap.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                ch.pipeline()
                        .addLast("h2ToHttp", new Http2StreamFrameToHttpObjectCodec(false))
                        .addLast("h2Stream", new NettyHttp2StreamHandler(NettyHttp2UpstreamClient.this, exchange));
            }
        });

        streamBootstrap.open().addListener((io.netty.util.concurrent.Future<Http2StreamChannel> f) -> {
            if (!f.isSuccess()) {
                evictConnection(key, parent);
                fail(exchange, f.cause());
                return;
            }
            Http2StreamChannel stream = f.getNow();
            exchange.stream = stream;
            if (exchange.done.get() || body.isAborted()) {
                stream.close();
                return;
            }

            long timeoutMs = options.requestTimeoutOr(requestTimeoutMillis.get());
            if (!grpc && timeoutMs > 0) {
                exchange.timeout = stream.eventLoop().schedule(
                        () -> fail(exchange, new TimeoutException("HTTP/2 upstream request timeout")),
                        timeoutMs,
                        TimeUnit.MILLISECONDS);
            } else if (grpc && timeoutMs > 0) {
                exchange.timeout = stream.eventLoop().schedule(
                        () -> fail(exchange, new TimeoutException("gRPC request deadline exceeded")),
                        timeoutMs,
                        TimeUnit.MILLISECONDS);
            }

            DefaultHttpRequest outbound = ProxyHeaderSupport.buildHttp2OutboundRequest(
                    clientCtx, request, uri, port, tls, options.requestContext());
            stream.writeAndFlush(outbound).addListener((ChannelFutureListener) wf -> {
                if (!wf.isSuccess()) {
                    fail(exchange, wf.cause());
                }
            });

            body.attach(chunk -> writeChunkToStream(exchange, stream, chunk));
        });
    }

    private void writeChunkToStream(StreamExchange exchange, Http2StreamChannel stream, HttpContent chunk) {
        if (exchange.done.get() || !stream.isActive()) {
            chunk.release();
            return;
        }
        boolean last = chunk instanceof LastHttpContent;
        boolean flushNow = last || exchange.grpc || chunk.content().readableBytes() > 0;
        Runnable send = () -> {
            if (exchange.done.get() || !stream.isActive()) {
                chunk.release();
                return;
            }
            if (flushNow) {
                stream.writeAndFlush(chunk).addListener((ChannelFutureListener) f -> {
                    if (!f.isSuccess()) {
                        fail(exchange, f.cause());
                    }
                });
            } else {
                stream.write(chunk);
            }
        };
        if (stream.eventLoop().inEventLoop()) {
            send.run();
        } else {
            stream.eventLoop().execute(send);
        }
    }

    private CompletableFuture<Channel> acquireParentChannel(ConnectionKey key) {
        CompletableFuture<Channel> existing = connections.get(key);
        if (existing != null) {
            if (!existing.isDone()) {
                return existing;
            }
            Channel ch = existing.getNow(null);
            if (ch != null && ch.isActive()) {
                return existing;
            }
            connections.remove(key, existing);
        }

        CompletableFuture<Channel> created = new CompletableFuture<>();
        CompletableFuture<Channel> raced = connections.putIfAbsent(key, created);
        if (raced != null) {
            return raced;
        }
        connectParentChannel(key, created);
        return created;
    }

    private void connectParentChannel(ConnectionKey key, CompletableFuture<Channel> readyFuture) {
        Bootstrap bootstrap = new Bootstrap()
                .group(key.loop)
                .channel(ioTransport.clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(key.host, key.port)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (idleTimeoutSeconds > 0) {
                            ch.pipeline().addLast("h2Idle", new IdleStateHandler(0, 0, idleTimeoutSeconds));
                        }
                        if (key.tls) {
                            ch.pipeline().addLast("ssl", outboundTls.newHttp2SslHandler(ch.alloc(), key.host, key.port));
                            ch.pipeline().addLast("alpn", new ClientAlpnHandler(key, readyFuture));
                        } else {
                            installClientHttp2Pipeline(ch, key, readyFuture);
                        }
                    }
                });

        bootstrap.connect().addListener((ChannelFutureListener) cf -> {
            if (!cf.isSuccess()) {
                connections.remove(key, readyFuture);
                readyFuture.completeExceptionally(cf.cause());
            }
        });
    }

    private void installClientHttp2Pipeline(Channel ch, ConnectionKey key, CompletableFuture<Channel> readyOnActive) {
        ch.pipeline().addLast("h2FrameCodec", Http2FrameCodecBuilder.forClient().build());
        ch.pipeline().addLast("h2Multiplex", new Http2MultiplexHandler(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
            }
        }));
        ch.pipeline().addLast("h2ParentLifecycle", new ParentLifecycleHandler(key, readyOnActive));
    }

    private void evictConnection(ConnectionKey key, Channel ch) {
        CompletableFuture<Channel> current = connections.get(key);
        if (current != null && current.isDone() && current.getNow(null) == ch) {
            connections.remove(key, current);
        }
    }

    private void onInboundAborted(
            AtomicReference<StreamExchange> exchangeRef,
            EventLoop loop,
            CompletableFuture<HttpProxyClient.ProxyResult> result,
            InboundBodyPipe body,
            long startNanos) {
        StreamExchange exchange = exchangeRef.get();
        if (exchange != null && exchange.done.compareAndSet(false, true)) {
            exchange.cancelTimeouts();
            Http2StreamChannel stream = exchange.stream;
            if (stream != null) {
                loop.execute(() -> {
                    if (stream.isActive()) {
                        stream.close();
                    }
                });
            }
        }
        int code = body != null && body.overflowed() ? 413 : 499;
        finish(result, new HttpProxyClient.ProxyResult(
                code, ProxyHeaderSupport.elapsedMillis(startNanos),
                false, false, "GATEWAY", "REQUEST_BODY", code == 413));
    }

    private HttpProxyClient.ProxyResult handleError(
            ChannelHandlerContext ctx,
            Throwable err,
            String targetUrl,
            long startNanos,
            boolean writeClientError,
            boolean grpc) {
        Throwable cause = unwrap(err);
        String safeTarget = ProxyHeaderSupport.redactTargetUrl(targetUrl);
        Integer startedStatus = ProxyHeaderSupport.responseStatus(ctx);
        if (ProxyHeaderSupport.clearResponseStarted(ctx)) {
            if (ctx.channel().isActive()) {
                ctx.close();
            }
            return classify(cause, startNanos).partialResponse(startedStatus);
        }
        if (!writeClientError) {
            return classify(cause, startNanos).deferError();
        }
        long elapsed = ProxyHeaderSupport.elapsedMillis(startNanos);
        String phase = HttpProxyClient.failurePhase(cause);
        if (cause instanceof TimeoutException) {
            log.warn("HTTP/2 proxy timeout, targetUrl={}", safeTarget);
            writeErrorResponse(ctx, grpc, HttpResponseStatus.GATEWAY_TIMEOUT,
                    GRPC_STATUS_DEADLINE_EXCEEDED, "后端请求超时");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true).failedAt(phase);
        }
        if (cause instanceof HttpProxyClient.ResponseTooLargeException) {
            log.warn("HTTP/2 proxy response too large, targetUrl={}", safeTarget);
            writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY,
                    GRPC_STATUS_UNAVAILABLE, "后端响应体超过网关上限");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, false, false).failedAt(phase);
        }
        if (cause instanceof ConnectException || cause instanceof IllegalArgumentException || isConnectTimeout(cause)) {
            log.warn("HTTP/2 proxy connect failed, targetUrl={}", safeTarget, cause);
            writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY,
                    GRPC_STATUS_UNAVAILABLE, "后端连接失败");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
        }
        log.warn("HTTP/2 proxy IO error, targetUrl={}", safeTarget, cause);
        writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY,
                GRPC_STATUS_UNAVAILABLE, "后端响应异常");
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
    }

    private static void writeErrorResponse(
            ChannelHandlerContext ctx,
            boolean grpc,
            HttpResponseStatus httpStatus,
            int grpcStatusCode,
            String message) {
        if (grpc && ProxyHeaderSupport.isHttp2Channel(ctx)) {
            ProxyHeaderSupport.writeGrpcError(ctx, grpcStatusCode, message);
            return;
        }
        ProxyHeaderSupport.writeProxyError(ctx, httpStatus, message);
    }

    private void finish(CompletableFuture<HttpProxyClient.ProxyResult> result, HttpProxyClient.ProxyResult value) {
        if (result.complete(value)) {
            inFlight.updateAndGet(v -> Math.max(0, v - 1));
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

    private static URI parseTarget(String targetUrl) {
        URI uri = URI.create(targetUrl);
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("missing host");
        }
        GatewaySystemProperties.requireUpstreamScheme(uri.getScheme(), targetUrl, "netty");
        return uri;
    }

    private static boolean isConnectTimeout(Throwable cause) {
        return cause != null && cause.getClass().getName().contains("ConnectTimeout");
    }

    private static HttpProxyClient.ProxyResult classify(Throwable cause, long startNanos) {
        long elapsed = ProxyHeaderSupport.elapsedMillis(startNanos);
        String phase = HttpProxyClient.failurePhase(cause);
        if (cause instanceof TimeoutException) {
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true).failedAt(phase);
        }
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
    }

    private static Throwable unwrap(Throwable err) {
        Throwable cause = err;
        while (cause.getCause() != null
                && (cause instanceof ConnectTimeoutException
                        || cause.getClass().getName().contains("Completion"))) {
            cause = cause.getCause();
        }
        return cause == null ? err : cause;
    }

    private final class ClientAlpnHandler extends ApplicationProtocolNegotiationHandler {
        private final ConnectionKey key;
        private final CompletableFuture<Channel> readyFuture;

        ClientAlpnHandler(ConnectionKey key, CompletableFuture<Channel> readyFuture) {
            super(ApplicationProtocolNames.HTTP_1_1);
            this.key = key;
            this.readyFuture = readyFuture;
        }

        @Override
        protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
            if (!ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                connections.remove(key, readyFuture);
                IOException err = new IOException("upstream TLS ALPN did not negotiate h2: " + protocol);
                readyFuture.completeExceptionally(err);
                ctx.close();
                return;
            }
            installClientHttp2Pipeline(ctx.channel(), key, null);
            readyFuture.complete(ctx.channel());
        }

        @Override
        protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
            connections.remove(key, readyFuture);
            readyFuture.completeExceptionally(cause);
            ctx.close();
        }
    }

    private final class ParentLifecycleHandler extends ChannelInboundHandlerAdapter {
        private final ConnectionKey key;
        private final CompletableFuture<Channel> readyOnActive;

        ParentLifecycleHandler(ConnectionKey key, CompletableFuture<Channel> readyOnActive) {
            this.key = key;
            this.readyOnActive = readyOnActive;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            // 位于 h2FrameCodec 之后：此时 24 字节 HTTP/2 客户端前言与初始 SETTINGS 已写出，可安全开流
            if (readyOnActive != null) {
                readyOnActive.complete(ctx.channel());
            }
            ctx.fireChannelActive();
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Http2GoAwayFrame) {
                log.debug("收到上游 HTTP/2 GOAWAY，摘除父连接等待存量流自然结束: target={}:{}", key.host, key.port);
                evictConnection(key, ctx.channel());
            }
            ReferenceCountUtil.release(msg);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt instanceof IdleStateEvent) {
                evictConnection(key, ctx.channel());
                ctx.close();
                return;
            }
            ctx.fireUserEventTriggered(evt);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            evictConnection(key, ctx.channel());
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            evictConnection(key, ctx.channel());
            log.debug("出站 HTTP/2 父连接异常: target={}:{}, reason={}", key.host, key.port, cause.getMessage());
            ctx.close();
        }
    }

    private record ConnectionKey(EventLoop loop, String host, int port, boolean tls) {
    }

    static final class StreamExchange {
        final ChannelHandlerContext clientCtx;
        final HttpRequest inbound;
        final String targetUrl;
        final InboundBodyPipe body;
        final boolean writeClientError;
        final boolean grpc;
        final ProxyOptions options;
        final int streamIdleSeconds;
        final long startNanos;
        final CompletableFuture<HttpProxyClient.ProxyResult> result;
        final AtomicBoolean done = new AtomicBoolean();
        volatile Http2StreamChannel stream;
        volatile ScheduledFuture<?> timeout;
        volatile ScheduledFuture<?> streamIdleTimeout;
        volatile int statusCode = 502;
        volatile boolean streaming;
        int received;

        StreamExchange(
                ChannelHandlerContext clientCtx,
                HttpRequest inbound,
                String targetUrl,
                InboundBodyPipe body,
                boolean writeClientError,
                boolean grpc,
                ProxyOptions options,
                int streamIdleSeconds,
                long startNanos,
                CompletableFuture<HttpProxyClient.ProxyResult> result) {
            this.clientCtx = clientCtx;
            this.inbound = inbound;
            this.targetUrl = targetUrl;
            this.body = body;
            this.writeClientError = writeClientError;
            this.grpc = grpc;
            this.options = options;
            this.streamIdleSeconds = streamIdleSeconds;
            this.startNanos = startNanos;
            this.result = result;
        }

        void cancelTimeouts() {
            ScheduledFuture<?> reqTimeout = timeout;
            if (reqTimeout != null) {
                reqTimeout.cancel(false);
            }
            ScheduledFuture<?> idleTimeout = streamIdleTimeout;
            if (idleTimeout != null) {
                idleTimeout.cancel(false);
            }
        }
    }
}
