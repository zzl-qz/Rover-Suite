package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.server.IoTransport;
import com.rover.gateway.core.tls.GatewayAlpnHandler;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timeout;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.ConnectException;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty HTTP/2 与 gRPC 出站多路复用客户端：
 * <ul>
 *   <li>支持明文 Prior Knowledge（{@code h2c://} / {@code grpc://}）与 TLS ALPN {@code h2}（{@code h2://} / {@code grpcs://}）；</li>
 *   <li>按 {@code (EventLoop, host, port, tls)} 复用单条父连接与缓存的 {@link Http2StreamChannelBootstrap}
 *       （配置零分配子流 {@code RecvByteBufAllocator}），活跃父连接命中时走同步直连快路径并响应 {@code GOAWAY} 平滑重连；</li>
 *   <li>与入站共用 EventLoop，彻底绕过出站 HTTP/1.1 编解码器，直接收发原生 {@code Http2HeadersFrame}/
 *       {@code Http2DataFrame} 并复用 {@code voidPromise()} 与批量 {@code flush()} 合并。</li>
 * </ul>
 */
@Slf4j
final class NettyHttp2UpstreamClient {

    /** 单条出站 HTTP/2 流初始流控窗口：1 MiB（默认 65 KiB 的 16 倍）。 */
    static final int INITIAL_STREAM_WINDOW_BYTES = 1024 * 1024;
    /** 出站 HTTP/2 连接级流控窗口：4 MiB。 */
    static final int CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
    /** 出站单帧最大载荷：64 KiB。 */
    static final int MAX_FRAME_SIZE_BYTES = 65_536;
    /** 单父连接最大并发流数。 */
    static final long MAX_CONCURRENT_STREAMS = 1024L;
    /** 出站请求体单流每累计 64 KiB 主动 flush 一次，兼顾大包合并与流控及时推进。 */
    static final int OUTBOUND_FLUSH_BYTES = 64 * 1024;

    private static final int RCVBUF_MIN_BYTES = 2048;
    private static final int RCVBUF_INITIAL_BYTES = 16 * 1024;
    private static final int RCVBUF_MAX_BYTES = 64 * 1024;
    private static final WriteBufferWaterMark WRITE_BUFFER_WATER_MARK =
            new WriteBufferWaterMark(64 * 1024, 256 * 1024);

    /** gRPC 状态码：DEADLINE_EXCEEDED（对应 504 网关超时）。 */
    private static final int GRPC_STATUS_DEADLINE_EXCEEDED = 4;
    /** gRPC 状态码：UNAVAILABLE（对应 502 上游不可达）。 */
    private static final int GRPC_STATUS_UNAVAILABLE = 14;
    private static final ChannelHandler DISCARD_INBOUND_STREAM_HANDLER = new DiscardInboundStreamHandler();

    private final int connectTimeoutMillis;
    private final int idleTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;
    private final AtomicLong requestTimeoutMillis;
    private final LongAdder inFlight = new LongAdder();
    private final IoTransport ioTransport;
    private final OutboundTlsSupport.Holder outboundTls;
    private final ConcurrentHashMap<ConnectionKey, ParentConnection> connections = new ConcurrentHashMap<>();
    private final UpstreamTimeoutWheel timeoutWheel;
    private volatile EventLoopGroup fallbackGroup;

    NettyHttp2UpstreamClient(int connectTimeoutMillis, int requestTimeoutMillis, GatewayOptions options) {
        GatewayOptions effective = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.requestTimeoutMillis = new AtomicLong(requestTimeoutMillis);
        this.idleTimeoutSeconds = effective.outboundIdleTimeoutSeconds();
        this.streamIdleTimeoutSeconds = effective.streamIdleTimeoutSeconds();
        this.ioTransport = IoTransport.resolve(effective.ioTransport());
        this.outboundTls = OutboundTlsSupport.resolveOrDefault();
        this.timeoutWheel = new UpstreamTimeoutWheel(
                "rover-http2-timeout",
                UpstreamTimeoutWheel.DEFAULT_TICK_MILLIS,
                UpstreamTimeoutWheel.DEFAULT_TICKS_PER_WHEEL);
    }

    int getInFlightCount() {
        return Math.max(0, (int) inFlight.sum());
    }

    void setRequestTimeoutMillis(long timeoutMillis) {
        this.requestTimeoutMillis.set(timeoutMillis);
    }

    /** 发起一次 HTTP/2 / gRPC 多路复用出站流转发。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx, HttpRequest request, String targetUrl,
            InboundBodyPipe body, boolean writeClientError, ProxyOptions options) {
        long startNanos = System.nanoTime();
        ProxyOptions effectiveOptions = options == null ? ProxyOptions.NONE : options;
        boolean grpc = isGrpcRequestFast(request);
        String effectiveTargetUrl;
        ParsedTarget target;
        try {
            effectiveTargetUrl = ProxyHeaderSupport.resolveTargetUrl(targetUrl, effectiveOptions.rewrittenRequestUri());
            target = parseTarget(effectiveTargetUrl);
        } catch (Exception err) {
            if (writeClientError) {
                body.abort();
            }
            return CompletableFuture.completedFuture(
                    handleError(clientCtx, err, targetUrl, startNanos, writeClientError, grpc));
        }

        EventLoop loop = outboundLoop(clientCtx);
        ConnectionKey key = new ConnectionKey(loop, target.host(), target.port(), target.tls());

        inFlight.increment();
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        NettyHttp2StreamHandler.StreamExchange exchange = new NettyHttp2StreamHandler.StreamExchange(
                clientCtx, request, effectiveTargetUrl, target, body, writeClientError, grpc,
                effectiveOptions, effectiveOptions.streamIdleOr(streamIdleTimeoutSeconds), startNanos, result);

        body.whenAborted(() -> onInboundAborted(exchange, loop));
        if (exchange.done.get()) {
            return result;
        }

        // 活跃父连接同步直连快路径：跳过 CompletableFuture.whenComplete 包装分配
        ParentConnection parent = connections.get(key);
        if (parent == null || !parent.isReady()) {
            parent = acquireParentConnection(key);
        }
        if (parent.isReady()) {
            openStreamAndSend(key, parent, exchange);
            return result;
        }

        ParentConnection pending = parent;
        pending.readyFuture.whenComplete((ch, err) -> {
            if (exchange.done.get()) {
                return;
            }
            if (err != null) {
                fail(exchange, err);
                return;
            }
            openStreamAndSend(key, pending, exchange);
        });
        return result;
    }

    /** 关闭全部 HTTP/2 父连接、共享时间轮与备用事件循环组。 */
    void close() {
        for (ParentConnection conn : connections.values()) {
            Channel ch = conn.channel;
            if (ch != null) {
                if (ch.isOpen()) {
                    ch.close();
                }
            } else {
                conn.readyFuture.whenComplete((c, err) -> {
                    if (c != null && c.isOpen()) {
                        c.close();
                    }
                });
            }
        }
        connections.clear();
        timeoutWheel.stop();
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
    }

    void succeed(NettyHttp2StreamHandler.StreamExchange exchange, int statusCode) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        ProxyHeaderSupport.clearResponseStarted(exchange.clientCtx);
        finish(exchange.result, HttpProxyClient.ProxyResult.upstream(
                statusCode, ProxyHeaderSupport.elapsedMillis(exchange.startNanos)));
    }

    void fail(NettyHttp2StreamHandler.StreamExchange exchange, Throwable cause) {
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

    void touchStreamIdleTimeout(NettyHttp2StreamHandler.StreamExchange exchange) {
        int idleSeconds = exchange.streamIdleSeconds;
        if (idleSeconds <= 0 || exchange.done.get() || exchange.stream == null) {
            return;
        }
        Timeout previous = exchange.streamIdleTimeout;
        if (previous != null) {
            previous.cancel();
        }
        try {
            exchange.streamIdleTimeout = scheduleStreamTimeout(
                    exchange, idleSeconds, TimeUnit.SECONDS, "HTTP/2 stream idle timeout");
        } catch (IllegalStateException timerStopped) {
            fail(exchange, timerStopped);
        }
    }

    private void openStreamAndSend(
            ConnectionKey key, ParentConnection parentConn, NettyHttp2StreamHandler.StreamExchange exchange) {
        if (exchange.done.get()) {
            return;
        }
        Channel parent = parentConn.channel;
        Http2StreamChannelBootstrap streamBootstrap = parentConn.streamBootstrap;
        if (parent == null || streamBootstrap == null || !parent.isActive()) {
            connections.remove(key, parentConn);
            fail(exchange, new IOException("HTTP/2 parent connection closed"));
            return;
        }

        Future<Http2StreamChannel> openFuture = streamBootstrap.open();
        if (openFuture.isDone() && parent.eventLoop().inEventLoop()) {
            onStreamOpened(key, parentConn, exchange, openFuture);
        } else {
            openFuture.addListener((Future<Http2StreamChannel> f) ->
                    onStreamOpened(key, parentConn, exchange, f));
        }
    }

    private void onStreamOpened(
            ConnectionKey key,
            ParentConnection parentConn,
            NettyHttp2StreamHandler.StreamExchange exchange,
            Future<Http2StreamChannel> f) {
        if (!f.isSuccess()) {
            connections.remove(key, parentConn);
            fail(exchange, f.cause());
            return;
        }
        Http2StreamChannel stream = f.getNow();
        exchange.stream = stream;
        if (exchange.done.get() || exchange.body.isAborted()) {
            stream.close();
            return;
        }
        if (!stream.isActive()) {
            connections.remove(key, parentConn);
            fail(exchange, new IOException("HTTP/2 stream closed before send"));
            return;
        }

        stream.pipeline().addLast("h2Stream", new NettyHttp2StreamHandler(this, exchange));

        long timeoutMs = exchange.options.requestTimeoutOr(requestTimeoutMillis.get());
        if (timeoutMs > 0) {
            String msg = exchange.grpc ? "gRPC request deadline exceeded" : "HTTP/2 upstream request timeout";
            try {
                exchange.timeout = scheduleStreamTimeout(exchange, timeoutMs, TimeUnit.MILLISECONDS, msg);
            } catch (IllegalStateException timerStopped) {
                fail(exchange, timerStopped);
                return;
            }
        }

        Http2Headers outboundHeaders = NettyHttp2StreamHandler.buildHttp2OutboundHeaders(
                exchange.clientCtx, exchange.inbound, exchange.target,
                exchange.options.requestContext(), exchange.grpc);
        if (NettyHttp2StreamHandler.isEmptyHttp2Request(exchange.inbound, exchange.grpc)) {
            exchange.outboundFlushed = true;
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(outboundHeaders, true), stream.voidPromise());
            exchange.body.attachDiscard();
            return;
        }

        stream.write(new DefaultHttp2HeadersFrame(outboundHeaders, false), stream.voidPromise());
        exchange.body.attach(new InboundBodyPipe.Sink() {
            @Override
            public void accept(HttpContent chunk) {
                writeChunkToStream(exchange, stream, chunk);
            }

            @Override
            public void flush() {
                flushStreamOutbound(exchange, stream);
            }
        });
        // 若 body 尚未有可排空分片（如双向流 gRPC 或慢客户端），或已写入非末块但未 flush，立刻刷出避免死锁
        if (!exchange.done.get() && stream.isActive()
                && (!exchange.outboundFlushed || exchange.pendingOutboundBytes > 0)) {
            exchange.pendingOutboundBytes = 0;
            exchange.outboundFlushed = true;
            stream.flush();
        }
    }

    private void writeChunkToStream(
            NettyHttp2StreamHandler.StreamExchange exchange, Http2StreamChannel stream, HttpContent chunk) {
        if (exchange.done.get() || !stream.isActive()) {
            chunk.release();
            return;
        }
        if (stream.eventLoop().inEventLoop()) {
            NettyHttp2StreamHandler.writeOutboundChunkOnEventLoop(exchange, stream, chunk, OUTBOUND_FLUSH_BYTES);
        } else {
            stream.eventLoop().execute(() ->
                    NettyHttp2StreamHandler.writeOutboundChunkOnEventLoop(exchange, stream, chunk, OUTBOUND_FLUSH_BYTES));
        }
    }

    private void flushStreamOutbound(
            NettyHttp2StreamHandler.StreamExchange exchange, Http2StreamChannel stream) {
        if (exchange.done.get() || !stream.isActive()) {
            return;
        }
        if (stream.eventLoop().inEventLoop()) {
            NettyHttp2StreamHandler.flushOutboundIfPending(exchange, stream);
        } else {
            stream.eventLoop().execute(() -> NettyHttp2StreamHandler.flushOutboundIfPending(exchange, stream));
        }
    }

    private Timeout scheduleStreamTimeout(
            NettyHttp2StreamHandler.StreamExchange exchange, long delay, TimeUnit unit, String message) {
        return timeoutWheel.scheduleOnEventLoop(
                exchange.stream.eventLoop(), delay, unit, exchange.done::get,
                () -> fail(exchange, new TimeoutException(message)));
    }

    private ParentConnection acquireParentConnection(ConnectionKey key) {
        while (true) {
            ParentConnection existing = connections.get(key);
            if (existing != null) {
                if (!existing.readyFuture.isDone() || existing.isReady()) {
                    return existing;
                }
                connections.remove(key, existing);
            }
            ParentConnection created = new ParentConnection();
            ParentConnection raced = connections.putIfAbsent(key, created);
            if (raced == null) {
                connectParentChannel(key, created);
                return created;
            }
            if (!raced.readyFuture.isDone() || raced.isReady()) {
                return raced;
            }
            connections.remove(key, raced);
        }
    }

    private void connectParentChannel(ConnectionKey key, ParentConnection parentConn) {
        Bootstrap bootstrap = new Bootstrap()
                .group(key.loop)
                .channel(ioTransport.clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.RCVBUF_ALLOCATOR,
                        new AdaptiveRecvByteBufAllocator(RCVBUF_MIN_BYTES, RCVBUF_INITIAL_BYTES, RCVBUF_MAX_BYTES))
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK, WRITE_BUFFER_WATER_MARK)
                .remoteAddress(key.host, key.port)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        if (idleTimeoutSeconds > 0) {
                            ch.pipeline().addLast("h2Idle", new IdleStateHandler(0, 0, idleTimeoutSeconds));
                        }
                        if (key.tls) {
                            ch.pipeline().addLast("ssl", outboundTls.newHttp2SslHandler(ch.alloc(), key.host, key.port));
                            ch.pipeline().addLast("alpn", new ClientAlpnHandler(key, parentConn));
                        } else {
                            installClientHttp2Pipeline(ch, key, parentConn, true);
                        }
                    }
                });

        bootstrap.connect().addListener((ChannelFutureListener) cf -> {
            if (!cf.isSuccess()) {
                connections.remove(key, parentConn);
                parentConn.failReady(cf.cause());
            }
        });
    }

    private Http2FrameCodec installClientHttp2Pipeline(
            Channel ch, ConnectionKey key, ParentConnection parentConn, boolean markReadyOnActive) {
        Http2FrameCodec frameCodec = buildClientFrameCodec();
        ch.pipeline().addLast("h2FrameCodec", frameCodec);
        ch.pipeline().addLast("h2Multiplex", new Http2MultiplexHandler(DISCARD_INBOUND_STREAM_HANDLER));
        ch.pipeline().addLast("h2ParentLifecycle",
                new ParentLifecycleHandler(key, parentConn, frameCodec, markReadyOnActive));
        return frameCodec;
    }

    static Http2FrameCodec buildClientFrameCodec() {
        Http2Settings settings = Http2Settings.defaultSettings()
                .initialWindowSize(INITIAL_STREAM_WINDOW_BYTES)
                .maxFrameSize(MAX_FRAME_SIZE_BYTES)
                .maxConcurrentStreams(MAX_CONCURRENT_STREAMS);
        return Http2FrameCodecBuilder.forClient().initialSettings(settings).build();
    }

    private static void expandConnectionWindow(Channel ch, Http2FrameCodec frameCodec) {
        Http2Stream connectionStream = frameCodec.connection().connectionStream();
        int currentWindow = frameCodec.connection().local().flowController().initialWindowSize(connectionStream);
        int delta = CONNECTION_WINDOW_BYTES - currentWindow;
        if (delta > 0) {
            ch.writeAndFlush(new DefaultHttp2WindowUpdateFrame(delta), ch.voidPromise());
        }
    }

    private void onInboundAborted(NettyHttp2StreamHandler.StreamExchange exchange, EventLoop loop) {
        if (exchange.done.compareAndSet(false, true)) {
            exchange.cancelTimeouts();
            Http2StreamChannel stream = exchange.stream;
            if (stream != null) {
                Runnable closeTask = () -> {
                    if (stream.isActive()) {
                        stream.close();
                    }
                };
                if (loop.inEventLoop()) {
                    closeTask.run();
                } else {
                    try {
                        loop.execute(closeTask);
                    } catch (RejectedExecutionException ignored) {
                        closeTask.run();
                    }
                }
            }
        }
        int code = exchange.body != null && exchange.body.overflowed() ? 413 : 499;
        finish(exchange.result, new HttpProxyClient.ProxyResult(
                code, ProxyHeaderSupport.elapsedMillis(exchange.startNanos),
                false, false, "GATEWAY", "REQUEST_BODY", code == 413));
    }

    private HttpProxyClient.ProxyResult handleError(
            ChannelHandlerContext ctx, Throwable err, String targetUrl,
            long startNanos, boolean writeClientError, boolean grpc) {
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
            writeErrorResponse(ctx, grpc, HttpResponseStatus.GATEWAY_TIMEOUT, GRPC_STATUS_DEADLINE_EXCEEDED, "后端请求超时");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true).failedAt(phase);
        }
        if (cause instanceof HttpProxyClient.ResponseTooLargeException) {
            log.warn("HTTP/2 proxy response too large, targetUrl={}", safeTarget);
            writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY, GRPC_STATUS_UNAVAILABLE, "后端响应体超过网关上限");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, false, false).failedAt(phase);
        }
        if (cause instanceof ConnectException || cause instanceof IllegalArgumentException || isConnectTimeout(cause)) {
            log.warn("HTTP/2 proxy connect failed, targetUrl={}", safeTarget, cause);
            writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY, GRPC_STATUS_UNAVAILABLE, "后端连接失败");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
        }
        log.warn("HTTP/2 proxy IO error, targetUrl={}", safeTarget, cause);
        writeErrorResponse(ctx, grpc, HttpResponseStatus.BAD_GATEWAY, GRPC_STATUS_UNAVAILABLE, "后端响应异常");
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
    }

    private static void writeErrorResponse(
            ChannelHandlerContext ctx, boolean grpc, HttpResponseStatus httpStatus, int grpcStatusCode, String message) {
        if (grpc && ProxyHeaderSupport.isHttp2Channel(ctx)) {
            ProxyHeaderSupport.writeGrpcError(ctx, grpcStatusCode, message);
            return;
        }
        ProxyHeaderSupport.writeProxyError(ctx, httpStatus, message);
    }

    private void finish(CompletableFuture<HttpProxyClient.ProxyResult> result, HttpProxyClient.ProxyResult value) {
        if (result.complete(value)) {
            inFlight.decrement();
        }
    }

    private EventLoop outboundLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        return ioTransport.sameFamily(loop) ? loop : fallbackGroup().next();
    }

    private synchronized EventLoopGroup fallbackGroup() {
        if (fallbackGroup == null) {
            fallbackGroup = ioTransport.newGroup(1);
        }
        return fallbackGroup;
    }

    /** 基于 {@link ParsedTarget#parse(String)} 轻量解析 HTTP/2 与 gRPC 目标 URL，消灭热路径 {@link URI#create}。 */
    static ParsedTarget parseTarget(String targetUrl) {
        return NettyHttp2StreamHandler.parseTarget(targetUrl);
    }

    /** 零分配判断入站请求是否为 gRPC（直接比较 CharSequence/AsciiString，避免 get()+toLowerCase() 分配）。 */
    static boolean isGrpcRequestFast(HttpRequest request) {
        if (request == null) {
            return false;
        }
        Iterator<? extends CharSequence> values =
                request.headers().valueCharSequenceIterator(HttpHeaderNames.CONTENT_TYPE);
        if (!values.hasNext()) {
            return false;
        }
        CharSequence ct = values.next();
        if (ct == null) {
            return false;
        }
        AsciiString grpcMedia = GatewayAlpnHandler.CONTENT_TYPE_GRPC;
        if (ct == grpcMedia || grpcMedia.contentEquals(ct)) {
            return true;
        }
        int start = 0;
        int end = ct.length();
        while (start < end && ct.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && ct.charAt(end - 1) <= ' ') {
            end--;
        }
        int len = end - start;
        int grpcLen = grpcMedia.length();
        if (len < grpcLen || !AsciiString.regionMatchesAscii(ct, true, start, grpcMedia, 0, grpcLen)) {
            return false;
        }
        if (len == grpcLen) {
            return true;
        }
        char sep = ct.charAt(start + grpcLen);
        return sep == '+' || sep == ';';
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
                && (cause instanceof ConnectTimeoutException || cause.getClass().getName().contains("Completion"))) {
            cause = cause.getCause();
        }
        return cause == null ? err : cause;
    }

    @ChannelHandler.Sharable
    private static final class DiscardInboundStreamHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ReferenceCountUtil.release(msg);
        }
    }

    static final class ParentConnection {
        final CompletableFuture<Channel> readyFuture = new CompletableFuture<>();
        volatile Channel channel;
        volatile Http2StreamChannelBootstrap streamBootstrap;

        boolean isReady() {
            Channel ch = channel;
            return ch != null && ch.isActive() && streamBootstrap != null;
        }

        void markReady(Channel ch) {
            this.streamBootstrap = new Http2StreamChannelBootstrap(ch)
                    .option(ChannelOption.RCVBUF_ALLOCATOR, GatewayAlpnHandler.STREAM_RECV_ALLOCATOR);
            this.channel = ch;
            this.readyFuture.complete(ch);
        }

        void failReady(Throwable cause) {
            this.readyFuture.completeExceptionally(cause);
        }
    }

    private final class ClientAlpnHandler extends ApplicationProtocolNegotiationHandler {
        private final ConnectionKey key;
        private final ParentConnection parentConn;

        ClientAlpnHandler(ConnectionKey key, ParentConnection parentConn) {
            super(ApplicationProtocolNames.HTTP_1_1);
            this.key = key;
            this.parentConn = parentConn;
        }

        @Override
        protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
            if (!ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                connections.remove(key, parentConn);
                parentConn.failReady(new IOException("upstream TLS ALPN did not negotiate h2: " + protocol));
                ctx.close();
                return;
            }
            Http2FrameCodec frameCodec = installClientHttp2Pipeline(ctx.channel(), key, parentConn, false);
            expandConnectionWindow(ctx.channel(), frameCodec);
            parentConn.markReady(ctx.channel());
        }

        @Override
        protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
            connections.remove(key, parentConn);
            parentConn.failReady(cause);
            ctx.close();
        }
    }

    private final class ParentLifecycleHandler extends ChannelInboundHandlerAdapter {
        private final ConnectionKey key;
        private final ParentConnection parentConn;
        private final Http2FrameCodec frameCodec;
        private final boolean markReadyOnActive;

        ParentLifecycleHandler(
                ConnectionKey key, ParentConnection parentConn,
                Http2FrameCodec frameCodec, boolean markReadyOnActive) {
            this.key = key;
            this.parentConn = parentConn;
            this.frameCodec = frameCodec;
            this.markReadyOnActive = markReadyOnActive;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            // 位于 h2FrameCodec 之后：此时 24 字节 HTTP/2 客户端前言与初始 SETTINGS 已写出，放大连接窗口后可安全开流
            if (markReadyOnActive) {
                expandConnectionWindow(ctx.channel(), frameCodec);
                parentConn.markReady(ctx.channel());
            }
            ctx.fireChannelActive();
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Http2GoAwayFrame) {
                log.debug("收到上游 HTTP/2 GOAWAY，摘除父连接等待存量流自然结束: target={}:{}", key.host, key.port);
                connections.remove(key, parentConn);
            }
            ReferenceCountUtil.release(msg);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt instanceof IdleStateEvent) {
                connections.remove(key, parentConn);
                ctx.close();
                return;
            }
            ctx.fireUserEventTriggered(evt);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            connections.remove(key, parentConn);
            if (!parentConn.readyFuture.isDone()) {
                parentConn.failReady(new IOException("HTTP/2 parent connection closed"));
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            connections.remove(key, parentConn);
            if (!parentConn.readyFuture.isDone()) {
                parentConn.failReady(cause);
            }
            log.debug("出站 HTTP/2 父连接异常: target={}:{}, reason={}", key.host, key.port, cause.getMessage());
            ctx.close();
        }
    }

    private record ConnectionKey(EventLoop loop, String host, int port, boolean tls) {
    }
}
