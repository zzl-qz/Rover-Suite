package com.rover.gateway.core.proxy;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.pool.ChannelHealthChecker;
import io.netty.channel.pool.ChannelPool;
import io.netty.channel.pool.ChannelPoolHandler;
import io.netty.channel.pool.FixedChannelPool;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * Netty 出站：和入站共用 EventLoop，响应 ByteBuf 直接往下写，不再绕 JDK HttpClient。
 * JDK 那条还在 HttpProxyClient 里，outbound=jdk 可切回去。
 */
@Slf4j
final class NettyUpstreamClient {

    static final AttributeKey<Exchange> EXCHANGE = AttributeKey.valueOf("rover.netty.exchange");
    /**
     * 请求体每累计这么多字节就 flush 一次上游。
     *
     * <p>不在最后一片之前一直压着：慢客户端 + 慢上游时整段 body（最大 1MB）
     * 会全堆在出站缓冲里，上游也拿不到任何字节去做前置校验。
     */
    static final int REQUEST_FLUSH_BYTES = 8 * 1024;
    private static final AttributeKey<Integer> RESPONSE_STATUS = AttributeKey.valueOf("rover.proxy.responseStatus");
    private static final AttributeKey<Boolean> RESPONSE_STARTED =
            AttributeKey.valueOf("rover.proxy.responseStarted");
    private final int connectTimeoutMillis;
    private final int maxConnectionsPerEventLoop;
    private final int maxPendingAcquires;
    private final int idleTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;
    private final AtomicLong requestTimeoutMillis;
    private final AtomicInteger inFlight = new AtomicInteger();
    /** 活跃 SSE 流数，和普通请求的在途闸门分开计数。 */
    private final AtomicInteger activeStreams = new AtomicInteger();
    private final int maxStreams;
    private final LongLivedRegistry registry;
    private final StreamAdmission admission;
    private final ConcurrentHashMap<PoolKey, FixedChannelPool> pools = new ConcurrentHashMap<>();
    private volatile EventLoopGroup fallbackGroup;

    /** 初始化出站连接池的容量、连接超时和请求超时配置。 */
    NettyUpstreamClient(int connectTimeoutMillis, int requestTimeoutMillis, LongLivedRegistry registry,
                        StreamAdmission admission) {
        this.registry = registry;
        this.admission = admission;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.requestTimeoutMillis = new AtomicLong(requestTimeoutMillis);
        this.maxConnectionsPerEventLoop = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_CONNECTIONS_PER_EVENT_LOOP,
                GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP);
        this.maxPendingAcquires = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_PENDING_ACQUIRES,
                GatewayDefaults.MAX_PENDING_ACQUIRES);
        this.idleTimeoutSeconds = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.OUTBOUND_IDLE_TIMEOUT_SECONDS,
                GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS);
        this.streamIdleTimeoutSeconds = Integer.getInteger(
                GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS);
        this.maxStreams = GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_SSE_CONNECTIONS,
                GatewayDefaults.defaultMaxSseConnections());
        log.info("Netty 出站连接池: maxConnectionsPerEventLoop={}, maxPendingAcquires={}, idleTimeoutSeconds={}, "
                        + "maxSseConnections={}",
                maxConnectionsPerEventLoop, maxPendingAcquires, idleTimeoutSeconds, maxStreams);
    }

    /** 当前活跃的 SSE 流数。 */
    int getActiveStreamCount() {
        return activeStreams.get();
    }

    /** 占一个 SSE 名额；超限返回 false，调用方负责拒绝。 */
    private boolean reserveStream(Exchange exchange) {
        while (true) {
            int current = activeStreams.get();
            if (current >= maxStreams) {
                return false;
            }
            if (activeStreams.compareAndSet(current, current + 1)) {
                exchange.streamReserved.set(true);
                return true;
            }
        }
    }

    private void releaseStream(Exchange exchange) {
        LongLivedRegistry.Registration registration = exchange.registration;
        if (registration != null) {
            registration.release();
        }
        if (exchange.streamReserved.compareAndSet(true, false)) {
            activeStreams.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    /**
     * 网关主动结束一条 SSE（实例下线、被隔离、路由撤销）：给客户端发正常的结束块再拆上游，
     * 浏览器看到的是一次干净的流结束，EventSource 会自动重连并按最新路由走，
     * 而不是 ERR_INCOMPLETE_CHUNKED_ENCODING。
     */
    private void endStreamGracefully(Exchange exchange) {
        if (exchange.done.get()) {
            return;
        }
        writeOn(exchange.clientCtx, LastHttpContent.EMPTY_LAST_CONTENT, true);
        succeed(exchange, exchange.statusCode, false);
    }

    /**
     * SSE 名额已满：上游响应头还没写给客户端，直接回 503 + Retry-After 并断开上游。
     * 和 Envoy 的 circuit breaker 溢出、Nginx limit_conn 一样，是限流而不是上游故障，不触发重试和熔断。
     */
    private void rejectStream(Exchange exchange, HttpResponseStatus status, String message) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        cancelTimeout(exchange);
        releaseStream(exchange);
        exchange.body.abort();
        log.warn("Reject SSE stream: reason={}, target={}",
                message, HttpProxyClient.redactTargetUrl(exchange.targetUrl));
        if (exchange.clientCtx.channel().isActive()) {
            HttpProxyClient.writeStreamRejection(exchange.clientCtx, status,
                    message, admission.retryAfterSeconds());
        }
        release(exchange, true);
        finish(exchange.result, HttpProxyClient.ProxyResult.rejected(
                status.code(), elapsedMillis(exchange.startNanos)));
    }

    /**
     * 还没碰上游就把明确要事件流的请求拒掉（单 IP 超限 / 建连过快）。
     * 重连风暴里这一步把「几千个握手」挡在网关，不会放大成对后端的几千个请求。
     *
     * @return 通过时的名额（连接结束时释放）；被拒时已写好响应，返回 null
     */
    private StreamAdmission.Decision admitClient(ChannelHandlerContext clientCtx, HttpRequest request) {
        return admission.admit(admission.clientIp(clientCtx.channel().remoteAddress(), request.headers()));
    }

    private HttpProxyClient.ProxyResult rejectBeforeUpstream(
            ChannelHandlerContext clientCtx, InboundBodyPipe body, StreamAdmission.Verdict verdict, long startNanos) {
        body.abort();
        HttpResponseStatus status = HttpProxyClient.rejectionStatus(verdict);
        log.warn("Reject event-stream request before upstream: reason={}", verdict);
        if (clientCtx.channel().isActive()) {
            HttpProxyClient.writeStreamRejection(
                    clientCtx, status, HttpProxyClient.rejectionMessage(verdict), admission.retryAfterSeconds());
        }
        return HttpProxyClient.ProxyResult.rejected(status.code(), elapsedMillis(startNanos));
    }

    /** 返回当前正在处理的出站请求数。 */
    int getInFlightCount() {
        return inFlight.get();
    }

    /** 热更新单个上游请求允许占用的最长时间。 */
    void setRequestTimeoutMillis(long timeoutMillis) {
        this.requestTimeoutMillis.set(timeoutMillis);
    }

    /** 兼容完整请求：先把 body 包成管道，再走统一的流式转发。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            FullHttpRequest request,
            String targetUrl) {
        return forwardAsync(
                clientCtx,
                request,
                targetUrl,
                InboundBodyPipe.fromFull(request, GatewayDefaults.MAX_REQUEST_BODY_BYTES));
    }

    /** 转发已经拆成请求头和 body 管道的入站请求。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body) {
        return forwardAsync(clientCtx, request, targetUrl, body, true);
    }

    /** 校验目标、借连接并启动一次 Netty 出站交换。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError) {
        return forwardAsync(clientCtx, request, targetUrl, body, writeClientError, ProxyOptions.NONE);
    }

    /** 同上，附带路由级超时与长连接归属。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options) {
        long startNanos = System.nanoTime();

        // 将targetUrl解析成URI，并检查是否有host，是否是http
        URI uri;
        try {
            uri = URI.create(targetUrl);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("missing host");
            }
            if (uri.getScheme() != null && !"http".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException(
                        "netty 出站只支持 http 上游；https 请设 rover.gateway.proxy.outbound=jdk");
            }
        } catch (Exception err) {
            if (writeClientError) {
                body.abort();
            }
            return CompletableFuture.completedFuture(
                    handleError(clientCtx, err, targetUrl, startNanos, writeClientError));
        }

        // Accept 明确要事件流的请求：连上游之前就做准入（单 IP 并发 + 建连速率）
        StreamAdmission.Permit preAdmitted = null;
        if (HttpProxyClient.wantsEventStream(request)) {
            StreamAdmission.Decision decision = admitClient(clientCtx, request);
            if (!decision.admitted()) {
                return CompletableFuture.completedFuture(
                        rejectBeforeUpstream(clientCtx, body, decision.verdict(), startNanos));
            }
            preAdmitted = decision.permit();
        }

        // 拿到ip 端口
        int port = uri.getPort() > 0 ? uri.getPort() : 80;
        // 出站Channel不需要重新分配EventLoop，而是尝试"寄生"在入站Channel已有的EventLoop上
        EventLoop loop = outboundLoop(clientCtx);
        FixedChannelPool pool = pools.computeIfAbsent(
                new PoolKey(loop, uri.getHost(), port),
                key -> newPool(key)); // 第一个到的线程会进行创建这个池子

        inFlight.incrementAndGet();
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        if (preAdmitted != null) {
            // 名额的生命周期就是这次交换的生命周期：不论是普通响应、失败还是流结束，结果一完成就还回去
            StreamAdmission.Permit permit = preAdmitted;
            result.whenComplete((ignored, error) -> permit.release());
        }
        boolean admittedUpFront = preAdmitted != null;
        AtomicReference<Exchange> exchangeRef = new AtomicReference<>();
        // 413 / 客户端半截不送：入站 abort 立刻拆上游，别干等请求超时
        body.whenAborted(() -> {
            Exchange exchange = exchangeRef.get();
            if (exchange != null) {
                Runnable abort = () -> fail(exchange, new IOException("inbound aborted"), false);
                if (loop.inEventLoop()) {
                    abort.run();
                } else {
                    loop.execute(abort);
                }
            } else {
                finish(result, abortedResult(body, startNanos));
            }
        });
        if (result.isDone()) {
            return result;
        }
        try {
            Future<Channel> acquire = pool.acquire();
            acquire.addListener(future -> {
                if (!future.isSuccess()) {
                    if (result.isDone()) {
                        return;
                    }
                    finish(result, handleError(
                            clientCtx, future.cause(), targetUrl, startNanos, writeClientError));
                    if (writeClientError) {
                        body.abort();
                    }
                    return;
                }
                Channel upstream = acquire.getNow();
                if (result.isDone() || body.isAborted()) {
                    // 入站已经拆了，这条刚借来的上游别发出去
                    upstream.close();
                    pool.release(upstream);
                    return;
                }
                Exchange exchange = new Exchange(clientCtx, pool, upstream, result, startNanos, targetUrl, body);
                exchange.options = options;
                exchange.admitted = admittedUpFront;
                exchange.inbound = request;
                exchange.streamIdleSeconds = options.streamIdleOr(streamIdleTimeoutSeconds);
                upstream.attr(EXCHANGE).set(exchange);
                exchangeRef.set(exchange);
                if (result.isDone() || body.isAborted()) {
                    fail(exchange, new IOException("inbound aborted"), false);
                    return;
                }
                exchange.timeout = loop.schedule(
                        () -> fail(exchange, new TimeoutException("upstream request timeout")),
                        options.requestTimeoutOr(requestTimeoutMillis.get()),
                        TimeUnit.MILLISECONDS);
                try {
                    startOutbound(exchange, request, uri, port, body);
                } catch (Exception err) {
                    fail(exchange, err);
                }
            });
        } catch (Exception err) {
            if (result.isDone()) {
                return result;
            }
            finish(result, handleError(clientCtx, err, targetUrl, startNanos, writeClientError));
            if (writeClientError) {
                body.abort();
            }
        }
        return result;
    }

    /**
     * 向上游写请求头，并把入站 body 管道接到上游连接。
     * GET/空 body 必须一帧 Full 发出去。
     * 头先写、Last 还在 biz 线程路上时，上游已经按 Content-Length:0 回了，
     * 出站 codec 还以为请求没写完，连接池下一发就会 502。
     */
    private void startOutbound(
            Exchange exchange,
            HttpRequest request,
            URI uri,
            int port,
            InboundBodyPipe body) {
        if (exchange.done.get() || body.isAborted()) {
            return;
        }
        HttpRequest outbound = buildOutboundHeaders(exchange.clientCtx, request, uri, port);
        boolean emptyBody = !HttpUtil.isTransferEncodingChunked(outbound)
                && outbound.headers().getInt(HttpHeaderNames.CONTENT_LENGTH, -1) == 0;
        ChannelFuture write;
        if (emptyBody) {
            DefaultFullHttpRequest full = new DefaultFullHttpRequest(
                    outbound.protocolVersion(),
                    outbound.method(),
                    outbound.uri(),
                    Unpooled.EMPTY_BUFFER);
            full.headers().set(outbound.headers());
            write = exchange.upstream.writeAndFlush(full);
            body.attach(HttpContent::release);
        } else {
            write = exchange.upstream.writeAndFlush(outbound);
            body.attach(chunk -> writeInboundChunk(exchange, chunk));
        }
        write.addListener(future -> {
            if (!future.isSuccess()) {
                fail(exchange, future.cause());
            }
        });
    }

    /** 将一片入站 body 转交给上游，并在最后一片结束请求。 */
    private void writeInboundChunk(Exchange exchange, HttpContent chunk) {
        if (exchange.done.get()) {
            chunk.release();
            return;
        }
        try {
            Channel upstream = exchange.upstream;
            boolean last = chunk instanceof LastHttpContent;
            ByteBuf data = chunk.content();
            int pending = exchange.pendingRequestBytes;
            if (data.isReadable()) {
                upstream.write(new DefaultHttpContent(data.retain()));
                pending += data.readableBytes();
            }
            if (last) {
                exchange.pendingRequestBytes = 0;
                upstream.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(write -> {
                    if (!write.isSuccess()) {
                        fail(exchange, write.cause());
                    }
                });
            } else {
                exchange.pendingRequestBytes = pending;
                // 不在最后一片前一直压着不刷：两个阈值任一到就下发，
                // 避免整段请求体（最大 1MB）堆在出站缓冲里等最后一片。
                if (pending >= REQUEST_FLUSH_BYTES) {
                    exchange.pendingRequestBytes = 0;
                    upstream.flush();
                }
            }
            // 上游写不动时暂停客户端读取，形成背压；可写后由监听器恢复。
            applyRequestBackpressure(exchange, upstream);
        } finally {
            chunk.release();
        }
    }

    /** 上游出站缓冲积压时停读客户端，避免慢上游把整段 body 全收进内存。 */
    private void applyRequestBackpressure(Exchange exchange, Channel upstream) {
        Channel client = exchange.clientCtx.channel();
        if (upstream.isWritable()) {
            if (exchange.clientReadPaused && !exchange.done.get()) {
                exchange.clientReadPaused = false;
                client.config().setAutoRead(true);
            }
            return;
        }
        if (!exchange.clientReadPaused) {
            exchange.clientReadPaused = true;
            client.config().setAutoRead(false);
            upstream.pipeline().addLast("requestBackpressure",
                    new RequestBackpressureHandler(exchange));
        }
    }

    /** 上游恢复可写后重新打开客户端读取；只负责一次，卸下自己。 */
    private static final class RequestBackpressureHandler extends io.netty.channel.ChannelDuplexHandler {

        private final Exchange exchange;

        private RequestBackpressureHandler(Exchange exchange) {
            this.exchange = exchange;
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            if (ctx.channel().isWritable() && exchange.clientReadPaused) {
                Channel client = exchange.clientCtx.channel();
                if (client.isActive()) {
                    exchange.clientReadPaused = false;
                    client.eventLoop().execute(() -> client.config().setAutoRead(true));
                }
                ctx.pipeline().remove(this);
            }
            ctx.fireChannelWritabilityChanged();
        }
    }

    /** 关闭全部连接池，以及按需创建的备用 EventLoop。 */
    void close() {
        for (FixedChannelPool pool : pools.values()) {
            try {
                pool.close();
            } catch (java.util.concurrent.RejectedExecutionException alreadyTerminated) {
                // 池所在的事件循环已经随 worker 组一起终止，连接已被一并关闭。
            }
        }
        pools.clear();
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
    }

    /** 优先复用入站 Channel 的 EventLoop，不兼容时切到备用组。 */
    private EventLoop outboundLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (IoTransport.current().sameFamily(loop)) {
            return loop;
        }
        return fallbackGroup().next();
    }

    /** 懒创建 I/O 模型不兼容时使用的备用 EventLoop 组。 */
    private synchronized EventLoopGroup fallbackGroup() {
        if (fallbackGroup == null) {
            fallbackGroup = IoTransport.current().newGroup(1);
        }
        return fallbackGroup;
    }

    /** 按 EventLoop 和上游地址创建一个可复用的连接池。 */
    private FixedChannelPool newPool(PoolKey key) {
        Bootstrap bootstrap = new Bootstrap()
                .group(key.loop)
                .channel(IoTransport.current().clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .remoteAddress(key.host, key.port);
        return new FixedChannelPool(
                bootstrap,
                new PoolHandler(),
                ChannelHealthChecker.ACTIVE,
                FixedChannelPool.AcquireTimeoutAction.FAIL,
                connectTimeoutMillis,
                maxConnectionsPerEventLoop,
                maxPendingAcquires);
    }

    /** 复制可透传请求头，并补齐 Host、长度和转发链路信息。 */
    private DefaultHttpRequest buildOutboundHeaders(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            URI uri,
            int port) {
        DefaultHttpRequest outbound = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1,
                inbound.method(),
                requestUri(uri));
        for (Map.Entry<String, String> header : inbound.headers()) {
            if (HopByHopHeaders.isHopByHop(header.getKey()) || HopByHopHeaders.isManagedForward(header.getKey())) {
                continue;
            }
            outbound.headers().add(header.getKey(), header.getValue());
        }
        addForwardedHeaders(clientCtx, inbound, outbound);
        outbound.headers().set(HttpHeaderNames.HOST, hostHeader(uri.getHost(), port));
        String contentLength = inbound.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (contentLength != null) {
            outbound.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        } else if (inbound.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)) {
            HttpUtil.setTransferEncodingChunked(outbound, true);
        } else {
            outbound.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        }
        HttpUtil.setKeepAlive(outbound, true);
        return outbound;
    }

    /** 从目标 URL 取出发给上游的 path 和 query。 */
    private static String requestUri(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null) {
            return path + "?" + uri.getRawQuery();
        }
        return path;
    }

    /** 生成上游请求应携带的 Host 头。 */
    private static String hostHeader(String host, int port) {
        return port == 80 ? host : host + ":" + port;
    }

    /** 写入请求 ID 和客户端来源等转发头。 */
    private static void addForwardedHeaders(
            ChannelHandlerContext clientCtx,
            HttpRequest inbound,
            HttpRequest outbound) {
        String requestId = inbound.headers().get(HttpConstants.REQUEST_ID_HEADER);
        if (requestId == null || requestId.isBlank()) {
            requestId = RequestIds.next();
        }
        outbound.headers().set(HttpConstants.REQUEST_ID_HEADER, requestId);
        outbound.headers().set(HttpConstants.FORWARDED_PROTO_HEADER, HttpConstants.SCHEME_HTTP);
        String host = inbound.headers().get(HttpHeaderNames.HOST);
        if (host != null && !host.isBlank()) {
            outbound.headers().set(HttpConstants.FORWARDED_HOST_HEADER, host);
        }
        if (clientCtx.channel().remoteAddress() instanceof InetSocketAddress address) {
            outbound.headers().set(HttpConstants.FORWARDED_FOR_HEADER, address.getAddress().getHostAddress());
        }
    }

    /** 按默认策略结束失败交换，并尽量回写错误给客户端。 */
    private void fail(Exchange exchange, Throwable err) {
        fail(exchange, err, true);
    }

    /** 只允许一个失败分支收尾：取消超时、拆连接并完成结果。 */
    private void fail(Exchange exchange, Throwable err, boolean writeClientError) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        cancelTimeout(exchange);
        removeStreamBackpressure(exchange);
        releaseStream(exchange);
        exchange.body.abort();
        HttpProxyClient.ProxyResult result;
        if (!writeClientError) {
            // 413 已经回给客户端了，这里只拆上游，别再叠 502
            if (clearStarted(exchange.clientCtx) && exchange.clientCtx.channel().isActive()) {
                exchange.clientCtx.close();
            }
            // 已经在推送的 SSE 被客户端关掉（关页面、换路由）是流的正常终点，不能记成 499 客户端错误。
            result = exchange.eventStream && !exchange.body.overflowed()
                    ? HttpProxyClient.ProxyResult.upstream(exchange.statusCode, exchange.firstByteMillis)
                    : abortedResult(exchange.body, exchange.startNanos);
        } else {
            result = handleError(
                    exchange.clientCtx, err, exchange.targetUrl, exchange.startNanos, true);
        }
        release(exchange, true);
        finish(exchange.result, result);
    }

    /** 收到上游最后一片响应后，归还连接并完成本次交换。 */
    private void succeed(Exchange exchange, int statusCode, boolean keepAlive) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        cancelTimeout(exchange);
        removeStreamBackpressure(exchange);
        releaseStream(exchange);
        clearStarted(exchange.clientCtx);
        release(exchange, !keepAlive);
        finish(exchange.result, HttpProxyClient.ProxyResult.upstream(
                statusCode, elapsedMillis(exchange.startNanos)));
    }

    /** 清理连接上的交换状态，并归还或关闭上游连接。 */
    private void release(Exchange exchange, boolean closeChannel) {
        Channel upstream = exchange.upstream;
        upstream.attr(EXCHANGE).set(null);
        if (closeChannel && upstream.isActive()) {
            upstream.close();
        } else if (!closeChannel && exchange.eventStream) {
            // 反压属于本次交换，归还连接前恢复读取，避免下一次普通请求一直等到超时。
            upstream.config().setAutoRead(true);
        }
        ChannelPool pool = exchange.pool;
        if (pool != null && upstream != null) {
            pool.release(upstream);
        }
    }

    /** 完成结果 Future；只有首次完成时才扣减在途计数。 */
    private void finish(CompletableFuture<HttpProxyClient.ProxyResult> result, HttpProxyClient.ProxyResult value) {
        if (result.complete(value)) {
            inFlight.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    /** 入站拆了：超限 413，半截不送按 499。不算上游挂了。 */
    private static HttpProxyClient.ProxyResult abortedResult(InboundBodyPipe body, long startNanos) {
        int code = body != null && body.overflowed() ? 413 : 499;
        return new HttpProxyClient.ProxyResult(code, elapsedMillis(startNanos), false, false, "GATEWAY", "REQUEST_BODY", code == 413);
    }

    /** 在请求已经结束后取消尚未触发的超时任务。 */
    private static void cancelTimeout(Exchange exchange) {
        ScheduledFuture<?> timeout = exchange.timeout;
        if (timeout != null) {
            timeout.cancel(false);
        }
        ScheduledFuture<?> streamIdleTimeout = exchange.streamIdleTimeout;
        if (streamIdleTimeout != null) {
            streamIdleTimeout.cancel(false);
        }
    }

    /** 根据响应是否已开始和异常类型，关闭连接或回写对应错误码。 */
    private HttpProxyClient.ProxyResult handleError(
            ChannelHandlerContext ctx,
            Throwable err,
            String targetUrl,
            long startNanos,
            boolean writeClientError) {
        Throwable cause = unwrap(err);
        String safeTarget = HttpProxyClient.redactTargetUrl(targetUrl);
        Integer startedStatus = ctx.channel().attr(RESPONSE_STATUS).get();
        if (clearStarted(ctx)) {
            if (ctx.channel().isActive()) {
                ctx.close();
            }
            return classify(cause, startNanos).partialResponse(startedStatus);
        }
        if (!writeClientError) {
            return classify(cause, startNanos).deferError();
        }
        if (cause instanceof TimeoutException) {
            log.warn("Proxy request timeout, targetUrl={}", safeTarget);
            writeProxyError(ctx, HttpResponseStatus.GATEWAY_TIMEOUT, "后端请求超时");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsedMillis(startNanos), false, true).failedAt(HttpProxyClient.failurePhase(cause));
        }
        if (cause instanceof HttpProxyClient.ResponseTooLargeException) {
            log.warn("Proxy response too large, targetUrl={}", safeTarget);
            writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应体超过网关上限");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsedMillis(startNanos), false, false).failedAt(HttpProxyClient.failurePhase(cause));
        }
        if (cause instanceof ConnectException
                || cause instanceof IllegalArgumentException
                || isConnectTimeout(cause)) {
            log.warn("Proxy target connection error, targetUrl={}", safeTarget, cause);
            writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端连接失败");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsedMillis(startNanos), true, false).failedAt(HttpProxyClient.failurePhase(cause));
        }
        log.warn("Proxy request IO error, targetUrl={}", safeTarget, cause);
        writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应异常");
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsedMillis(startNanos), true, false).failedAt(HttpProxyClient.failurePhase(cause));
    }

    /** 判断异常是否属于连接阶段超时。 */
    private static boolean isConnectTimeout(Throwable cause) {
        return cause != null && cause.getClass().getName().contains("ConnectTimeout");
    }

    /** 将异常归类为供指标和熔断器使用的代理结果。 */
    private static HttpProxyClient.ProxyResult classify(Throwable cause, long startNanos) {
        if (cause instanceof TimeoutException) {
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsedMillis(startNanos), false, true).failedAt(HttpProxyClient.failurePhase(cause));
        }
        if (cause instanceof ConnectException || isConnectTimeout(cause) || cause instanceof IllegalArgumentException) {
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsedMillis(startNanos), true, false).failedAt(HttpProxyClient.failurePhase(cause));
        }
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsedMillis(startNanos), true, false).failedAt(HttpProxyClient.failurePhase(cause));
    }

    /** 剥掉连接和 Future 包装异常，保留真正的失败原因。 */
    private static Throwable unwrap(Throwable err) {
        Throwable cause = err;
        while (cause.getCause() != null
                && (cause instanceof io.netty.channel.ConnectTimeoutException
                || cause.getClass().getName().contains("Completion"))) {
            cause = cause.getCause();
        }
        return cause == null ? err : cause;
    }

    /** 向客户端写出统一格式的 JSON 代理错误。 */
    private static void writeProxyError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", status.code());
        error.put("message", message);
        byte[] body = JsonCodec.toJson(error).getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_JSON_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        writeOn(ctx, response, true);
    }

    /** 透传上游响应头，并标记客户端响应已经开始。 */
    static void writeResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream) {
        writeResponseHeaders(ctx, upstream, false);
    }

    static void writeResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream) {
        DefaultHttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, upstream.status());
        for (Map.Entry<String, String> header : upstream.headers()) {
            if (!HopByHopHeaders.isHopByHop(header.getKey())) {
                response.headers().add(header.getKey(), header.getValue());
            }
        }
if (eventStream) {
            // 网关可以提前排空 SSE，用最后一个 chunk 结束，不能承诺上游原本的完整长度。
            HttpUtil.setTransferEncodingChunked(response, true);
        } else {
            // 非 SSE 也必须自定界：上游没给 Content-Length 时，原实现什么都不加，
            // 客户端会收到既无 CL 也无 Transfer-Encoding 的响应。HttpServerKeepAliveHandler
            // 只认这两种，两个都没有时会给这条响应挂 CLOSE——keep-alive 全废，
            // 同连接上排队的下一个请求被丢弃。
            applyResponseFraming(response, upstream.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        }
        ctx.channel().attr(RESPONSE_STATUS).set(upstream.status().code());
        ctx.channel().attr(RESPONSE_STARTED).set(Boolean.TRUE);
        // 头先入队，等 body / LastHttpContent 再 flush，小包少一次 syscall。
        writeOn(ctx, response, eventStream);
    }

    /**
     * 给转发出去的响应定界：有 Content-Length 就沿用，没有就设 chunked。
     *
     * <p>原实现把 {@code flush} 参数（本意是「这批写是否立即刷出」）当成
     * 「这是不是 SSE 流」来用，导致非 SSE 的不定长响应既无 CL 也无 chunked。
     * {@code HttpServerKeepAliveHandler} 只认这两种定界方式，两个都没有时
     * 会给这条响应挂 CLOSE——keep-alive 全废，同连接上排队的下一个请求被丢弃。
     * 定界与刷出时机是两件独立的事，这里解耦。
     */
    static void applyResponseFraming(HttpResponse response, String contentLength) {
        if (contentLength != null) {
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        } else {
            HttpUtil.setTransferEncodingChunked(response, true);
        }
    }

    /** 始终切回客户端 Channel 所属 EventLoop 执行写操作。 */
    static void writeOn(ChannelHandlerContext ctx, Object msg, boolean flush) {
        EventLoop loop = ctx.channel().eventLoop();
        if (loop.inEventLoop()) {
            if (flush) {
                ctx.writeAndFlush(msg);
            } else {
                ctx.write(msg);
            }
            return;
        }
        loop.execute(() -> {
            if (flush) {
                ctx.writeAndFlush(msg);
            } else {
                ctx.write(msg);
            }
        });
    }

    /** 取走并清除“响应头已写入”标记。 */
    private static boolean clearStarted(ChannelHandlerContext ctx) {
        ctx.channel().attr(RESPONSE_STATUS).set(null);
        Boolean started = ctx.channel().attr(RESPONSE_STARTED).getAndSet(null);
        return Boolean.TRUE.equals(started);
    }

    /** 将起始纳秒时间换算为非负的耗时毫秒数。 */
    private static long elapsedMillis(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
    }

    private final class PoolHandler implements ChannelPoolHandler {
        /** 为新建的上游连接装配编解码、空闲检测和响应处理器。 */
        @Override
        public void channelCreated(Channel ch) {
            ch.pipeline().addLast(new IdleStateHandler(idleTimeoutSeconds, 0, 0, TimeUnit.SECONDS));
            ch.pipeline().addLast(new OutboundIdleCloser());
            ch.pipeline().addLast(new HttpClientCodec());
            ch.pipeline().addLast(new UpstreamResponseHandler());
        }

        /** 连接借出时无需额外初始化，交换状态在开始转发时绑定。 */
        @Override
        public void channelAcquired(Channel ch) {
        }

        /** 连接归还连接池前清掉上一单残留的交换状态。 */
        @Override
        public void channelReleased(Channel ch) {
            ch.attr(EXCHANGE).set(null);
        }
    }

    private final class UpstreamResponseHandler extends ChannelInboundHandlerAdapter {
        /** 流式接收上游响应，并立刻将头和 body 转写给客户端。 */
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            Exchange exchange = ctx.channel().attr(EXCHANGE).get();
            if (exchange == null) {
                io.netty.util.ReferenceCountUtil.release(msg);
                return;
            }
            try {
                if (msg instanceof io.netty.handler.codec.http.HttpObject object && object.decoderResult().isFailure()) {
                    fail(exchange, new java.io.IOException("upstream HTTP decode failed", object.decoderResult().cause()));
                    return;
                }
                if (msg instanceof HttpResponse response) {
                    exchange.statusCode = response.status().code();
                    exchange.keepAlive = HttpUtil.isKeepAlive(response);
                    exchange.eventStream = isEventStream(exchange.inbound, response);
                    if (exchange.eventStream) {
                        if (!exchange.admitted) {
                            // 没带 Accept 头的订阅：到响应头才知道是流，这里补做准入
                            StreamAdmission.Decision decision = admitClient(exchange.clientCtx, exchange.inbound);
                            if (!decision.admitted()) {
                                rejectStream(exchange, HttpProxyClient.rejectionStatus(decision.verdict()),
                                        HttpProxyClient.rejectionMessage(decision.verdict()));
                                return;
                            }
                            StreamAdmission.Permit permit = decision.permit();
                            exchange.result.whenComplete((ignored, error) -> permit.release());
                            exchange.admitted = true;
                        }
                        if (!reserveStream(exchange)) {
                            rejectStream(exchange, HttpResponseStatus.SERVICE_UNAVAILABLE, "Event stream limit reached");
                            return;
                        }
                        exchange.registration = registry.register(
                                LongLivedRegistry.Kind.SSE, exchange.options.owner(),
                                LongLivedRegistry.hostPortOf(exchange.targetUrl),
                                exchange.upstream, () -> endStreamGracefully(exchange));
                        if (exchange.registration == null) {
                            rejectStream(exchange, HttpResponseStatus.SERVICE_UNAVAILABLE,
                                    "Stream route is no longer available");
                            return;
                        }
                        cancelTimeout(exchange);
                        touchStreamIdleTimeout(exchange);
                        installStreamBackpressure(exchange);
                        exchange.firstByteMillis = elapsedMillis(exchange.startNanos);
                        if (exchange.statusCode < 500) {
                            // 握手成功就是上游健康的证据，不用等流结束（可能是几小时后）
                            exchange.options.established();
                        }
                        HttpProxyClient.notifyStreamStarted(exchange.clientCtx.channel());
                    }
                    writeResponseHeaders(exchange.clientCtx, response, exchange.eventStream);
                    return;
                }
                if (msg instanceof HttpContent content) {
                    int size = content.content().readableBytes();
                    if (!exchange.eventStream
                            && exchange.received + size > GatewayDefaults.MAX_RESPONSE_BODY_BYTES) {
                        fail(exchange, new HttpProxyClient.ResponseTooLargeException(
                                GatewayDefaults.MAX_RESPONSE_BODY_BYTES));
                        return;
                    }
                    exchange.received += size;
                    if (exchange.eventStream) {
                        touchStreamIdleTimeout(exchange);
                    }
                    boolean last = msg instanceof LastHttpContent;
                    if (size > 0) {
                        ByteBuf chunk = content.content().retain();
                        writeOn(exchange.clientCtx, new DefaultHttpContent(chunk), last || exchange.eventStream);
                    }
                    if (last) {
                        writeOn(exchange.clientCtx, LastHttpContent.EMPTY_LAST_CONTENT, true);
                        succeed(exchange, exchange.statusCode, exchange.keepAlive);
                    }
                }
            } finally {
                io.netty.util.ReferenceCountUtil.release(msg);
            }
        }

        /** 将上游 Channel 的 I/O 异常归入当前交换。 */
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            Exchange exchange = ctx.channel().attr(EXCHANGE).get();
            if (exchange != null) {
                fail(exchange, cause);
            } else {
                ctx.close();
            }
        }

        /** 上游连接意外关闭时，结束尚未完成的交换。 */
        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            Exchange exchange = ctx.channel().attr(EXCHANGE).get();
            if (exchange != null && !exchange.done.get()) {
                fail(exchange, new java.io.IOException("upstream connection closed during response"));
            }
        }
    }

    private static boolean isEventStream(HttpRequest request, HttpResponse response) {
        int status = response.status().code();
        if (HttpMethod.HEAD.equals(request.method()) || status < 200 || status == 204 || status == 205 || status == 304) {
            return false;
        }
        String contentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
        if (contentType == null) {
            return false;
        }
        int semicolon = contentType.indexOf(';');
        String mediaType = semicolon < 0 ? contentType : contentType.substring(0, semicolon);
        return "text/event-stream".equalsIgnoreCase(mediaType.trim());
    }

    private void touchStreamIdleTimeout(Exchange exchange) {
        int idleSeconds = exchange.streamIdleSeconds;
        if (idleSeconds <= 0 || exchange.done.get()) {
            return;
        }
        ScheduledFuture<?> previous = exchange.streamIdleTimeout;
        if (previous != null) {
            previous.cancel(false);
        }
        exchange.streamIdleTimeout = exchange.upstream.eventLoop().schedule(
                () -> fail(exchange, new TimeoutException("event stream idle timeout")),
                idleSeconds,
                TimeUnit.SECONDS);
    }

    private static void installStreamBackpressure(Exchange exchange) {
        String name = "roverSseBackpressure";
        StreamBackpressureHandler handler = new StreamBackpressureHandler(exchange);
        exchange.backpressureHandler = handler;
        exchange.clientCtx.channel().eventLoop().execute(() -> {
            if (exchange.done.get()) {
                return;
            }
            if (exchange.clientCtx.pipeline().get(name) == null) {
                exchange.clientCtx.pipeline().addLast(name, handler);
                handler.updateReadState();
            }
        });
    }

    private static void removeStreamBackpressure(Exchange exchange) {
        if (exchange.eventStream) {
            exchange.clientCtx.channel().eventLoop().execute(() -> {
                StreamBackpressureHandler handler = exchange.backpressureHandler;
                if (handler != null && exchange.clientCtx.pipeline().context(handler) != null) {
                    exchange.clientCtx.pipeline().remove(handler);
                }
            });
        }
    }

    private static final class StreamBackpressureHandler extends ChannelInboundHandlerAdapter {
        private final Exchange exchange;

        private StreamBackpressureHandler(Exchange exchange) {
            this.exchange = exchange;
        }

        private void updateReadState() {
            exchange.upstream.eventLoop().execute(() -> {
                // 异步任务可能晚于流结束，不能修改已归池或已被下次请求借走的连接。
                if (!exchange.done.get() && exchange.upstream.attr(EXCHANGE).get() == exchange) {
                    exchange.upstream.config().setAutoRead(exchange.clientCtx.channel().isWritable());
                }
            });
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            updateReadState();
            ctx.fireChannelWritabilityChanged();
        }
    }

    private static final class Exchange {
        volatile StreamBackpressureHandler backpressureHandler;
        final ChannelHandlerContext clientCtx;
        final ChannelPool pool;
        final Channel upstream;
        final CompletableFuture<HttpProxyClient.ProxyResult> result;
        final long startNanos;
        final String targetUrl;
        final InboundBodyPipe body;
        final AtomicBoolean done = new AtomicBoolean();
        final AtomicBoolean streamReserved = new AtomicBoolean();
        volatile ScheduledFuture<?> timeout;
        volatile ScheduledFuture<?> streamIdleTimeout;
        volatile int statusCode = 502;
        volatile boolean keepAlive = true;
        volatile boolean eventStream;
        volatile ProxyOptions options = ProxyOptions.NONE;
        /** 单 IP / 建连速率准入是否已在连上游前做过（Accept 明确要事件流的请求）。 */
        volatile boolean admitted;
        /** 入站请求头，准入时取 X-Forwarded-For 用。 */
        volatile HttpRequest inbound;
        /** 本次交换生效的 SSE 空闲超时（路由级覆盖后的值）。 */
        volatile int streamIdleSeconds;
        /** 事件流响应头到达时的耗时，用作该次请求的延迟口径。 */
        volatile long firstByteMillis;
        volatile LongLivedRegistry.Registration registration;
        int received;
        /** 自上次 flush 以来压进上游出站缓冲的请求体字节数。 */
        int pendingRequestBytes;
        /** 是否因上游不可写而暂停了客户端读取。 */
        volatile boolean clientReadPaused;

        /** 保存一次客户端到上游转发所需的全部状态。 */
        Exchange(
                ChannelHandlerContext clientCtx,
                ChannelPool pool,
                Channel upstream,
                CompletableFuture<HttpProxyClient.ProxyResult> result,
                long startNanos,
                String targetUrl,
                InboundBodyPipe body) {
            this.clientCtx = clientCtx;
            this.pool = pool;
            this.upstream = upstream;
            this.result = result;
            this.startNanos = startNanos;
            this.targetUrl = targetUrl;
            this.body = body;
        }
    }

    private record PoolKey(EventLoop loop, String host, int port) {
    }
}
