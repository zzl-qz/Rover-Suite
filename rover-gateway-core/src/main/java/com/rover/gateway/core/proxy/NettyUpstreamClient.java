package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.server.IoTransport;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AttributeKey;
import io.netty.util.Timeout;
import java.io.IOException;
import java.net.ConnectException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty 出站：和入站共用 EventLoop，响应 ByteBuf 直接往下写，不再绕 JDK HttpClient。
 * JDK 那条还在 HttpProxyClient 里，outbound=jdk 可切回去。
 */
@Slf4j
final class NettyUpstreamClient {

    static final AttributeKey<NettyUpstreamExchange> EXCHANGE = AttributeKey.valueOf("rover.netty.exchange");
    /** 请求体每累计 64 KiB 主动 flush 上游一次，兼顾大包 writev 合并与慢客户端及时下发。 */
    static final int REQUEST_FLUSH_BYTES = 64 * 1024;
    static final int RECV_BUF_MIN_BYTES = 2048;
    static final int RECV_BUF_INITIAL_BYTES = 16_384;
    static final int RECV_BUF_MAX_BYTES = 65_536;
    static final int WRITE_WATER_MARK_LOW_BYTES = 64 * 1024;
    static final int WRITE_WATER_MARK_HIGH_BYTES = 256 * 1024;

    private final int connectTimeoutMillis;
    private final int maxConnectionsPerEventLoop;
    private final int maxPendingAcquires;
    private final int idleTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;
    private final AtomicLong requestTimeoutMillis;
    private final LongAdder inFlight = new LongAdder();
    /** 活跃 SSE 流数，和普通请求的在途闸门分开计数。 */
    private final AtomicInteger activeStreams = new AtomicInteger();
    private final int maxStreams;
    private final IoTransport ioTransport;
    private final LongLivedRegistry registry;
    private final StreamAdmission admission;
    private final OutboundTlsSupport.Holder outboundTls;
    private final ConcurrentHashMap<PoolKey, EventLoopChannelPool> pools = new ConcurrentHashMap<>();
    private final UpstreamTimeoutWheel timeoutWheel;
    private volatile EventLoopGroup fallbackGroup;

    /** 初始化出站连接池的容量、连接超时和请求超时配置。 */
    NettyUpstreamClient(int connectTimeoutMillis, int requestTimeoutMillis, LongLivedRegistry registry,
                        StreamAdmission admission, GatewayOptions options) {
        GatewayOptions effective = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.registry = registry;
        this.admission = admission;
        this.outboundTls = OutboundTlsSupport.resolveOrDefault();
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.requestTimeoutMillis = new AtomicLong(requestTimeoutMillis);
        this.ioTransport = IoTransport.resolve(effective.ioTransport());
        this.maxConnectionsPerEventLoop = effective.maxConnectionsPerEventLoop();
        this.maxPendingAcquires = effective.maxPendingAcquires();
        this.idleTimeoutSeconds = effective.outboundIdleTimeoutSeconds();
        this.streamIdleTimeoutSeconds = effective.streamIdleTimeoutSeconds();
        this.maxStreams = effective.maxSseConnections();
        this.timeoutWheel = new UpstreamTimeoutWheel();
        log.info("Netty 出站连接池: maxConnectionsPerEventLoop={}, maxPendingAcquires={}, "
                        + "idleTimeoutSeconds={}, maxSseConnections={}",
                maxConnectionsPerEventLoop, maxPendingAcquires, idleTimeoutSeconds, maxStreams);
    }

    /** 当前活跃的 SSE 流数。 */
    int getActiveStreamCount() {
        return activeStreams.get();
    }

    /** 返回当前正在处理的出站请求数。 */
    int getInFlightCount() {
        return Math.max(0, (int) inFlight.sum());
    }

    /** 热更新单个上游请求允许占用的最长时间。 */
    void setRequestTimeoutMillis(long timeoutMillis) {
        this.requestTimeoutMillis.set(timeoutMillis);
    }

    /** 兼容完整请求：先把 body 包成管道，再走统一的流式转发。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx, FullHttpRequest request, String targetUrl) {
        return forwardAsync(clientCtx, request, targetUrl,
                InboundBodyPipe.fromFull(request, GatewayDefaults.MAX_REQUEST_BODY_BYTES));
    }

    /** 转发已经拆成请求头和 body 管道的入站请求。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx, HttpRequest request, String targetUrl, InboundBodyPipe body) {
        return forwardAsync(clientCtx, request, targetUrl, body, true);
    }

    /** 校验目标、借连接并启动一次 Netty 出站交换。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx, HttpRequest request, String targetUrl,
            InboundBodyPipe body, boolean writeClientError) {
        return forwardAsync(clientCtx, request, targetUrl, body, writeClientError, ProxyOptions.NONE);
    }

    /** 同上，附带路由级超时与长连接归属。 */
    CompletableFuture<HttpProxyClient.ProxyResult> forwardAsync(
            ChannelHandlerContext clientCtx, HttpRequest request, String targetUrl,
            InboundBodyPipe body, boolean writeClientError, ProxyOptions options) {
        long startNanos = System.nanoTime();
        ProxyOptions effectiveOptions = options == null ? ProxyOptions.NONE : options;
        String effectiveTargetUrl;
        ParsedTarget target;
        try {
            effectiveTargetUrl = ProxyHeaderSupport.resolveTargetUrl(targetUrl, effectiveOptions.rewrittenRequestUri());
            target = ParsedTarget.parse(effectiveTargetUrl);
        } catch (Exception err) {
            if (writeClientError) {
                body.abort();
            }
            return CompletableFuture.completedFuture(
                    handleError(clientCtx, err, targetUrl, startNanos, writeClientError));
        }

        // Accept 明确要事件流的请求：连上游之前就做准入（单 IP 并发 + 建连速率）
        StreamAdmission.Permit preAdmitted = null;
        if (ProxyHeaderSupport.wantsEventStream(request)) {
            StreamAdmission.Decision decision = admitClient(clientCtx, request);
            if (!decision.admitted()) {
                return CompletableFuture.completedFuture(
                        rejectBeforeUpstream(clientCtx, body, decision.verdict(), startNanos));
            }
            preAdmitted = decision.permit();
        }

        // 出站 Channel 优先复用入站 Channel 的 EventLoop，减少跨线程切换
        EventLoop loop = outboundLoop(clientCtx);
        PoolKey poolKey = new PoolKey(loop, target.host(), target.port(), target.tls());
        EventLoopChannelPool pool = pools.get(poolKey);
        if (pool == null) {
            pool = pools.computeIfAbsent(poolKey, this::newPool);
        }

        inFlight.increment();
        CompletableFuture<HttpProxyClient.ProxyResult> result = new CompletableFuture<>();
        if (preAdmitted != null) {
            // 名额的生命周期就是这次交换的生命周期：不论是普通响应、失败还是流结束，结果一完成就还回去
            StreamAdmission.Permit permit = preAdmitted;
            result.whenComplete((ignored, error) -> permit.release());
        }

        AtomicReference<NettyUpstreamExchange> exchangeRef = new AtomicReference<>();
        // 413 / 客户端半截不送：入站 abort 立刻拆上游，别干等请求超时
        body.whenAborted(() -> onInboundAborted(exchangeRef, loop, result, body, startNanos));
        if (result.isDone()) {
            return result;
        }

        acquireAndSend(pool, loop, clientCtx, request, effectiveTargetUrl, target, body,
                writeClientError, effectiveOptions, preAdmitted, startNanos, result, exchangeRef);
        return result;
    }

    /** 关闭全部连接池、超时时间轮以及按需创建的备用 EventLoop。 */
    void close() {
        for (EventLoopChannelPool pool : pools.values()) {
            pool.close();
        }
        pools.clear();
        timeoutWheel.stop();
        EventLoopGroup group = fallbackGroup;
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            fallbackGroup = null;
        }
    }

    StreamAdmission.Decision admitClient(ChannelHandlerContext clientCtx, HttpRequest request) {
        return admission.admit(admission.clientIp(clientCtx.channel().remoteAddress(), request.headers()));
    }

    /** 占一个 SSE 名额；超限返回 false，调用方负责拒绝。 */
    boolean reserveStream(NettyUpstreamExchange exchange) {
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

    LongLivedRegistry.Registration registerSseStream(NettyUpstreamExchange exchange) {
        return registry.register(
                LongLivedRegistry.Kind.SSE,
                exchange.options.owner(),
                LongLivedRegistry.hostPortOf(exchange.targetUrl),
                exchange.upstream,
                () -> endStreamGracefully(exchange));
    }

    void touchStreamIdleTimeout(NettyUpstreamExchange exchange) {
        int idleSeconds = exchange.streamIdleSeconds;
        if (idleSeconds <= 0 || exchange.done.get()) {
            return;
        }
        Timeout previous = exchange.streamIdleTimeout;
        if (previous != null) {
            previous.cancel();
        }
        try {
            exchange.streamIdleTimeout = scheduleExchangeTimeout(
                    exchange, idleSeconds, TimeUnit.SECONDS, "event stream idle timeout");
        } catch (IllegalStateException timerStopped) {
            fail(exchange, timerStopped);
        }
    }

    /**
     * SSE 名额已满：上游响应头还没写给客户端，直接回 503 + Retry-After 并断开上游。
     * 和 Envoy 的 circuit breaker 溢出、Nginx limit_conn 一样，是限流而不是上游故障，不触发重试和熔断。
     */
    void rejectStream(NettyUpstreamExchange exchange, HttpResponseStatus status, String message) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        releaseStream(exchange);
        exchange.body.abort();
        log.warn("Reject SSE stream: reason={}, target={}",
                message, ProxyHeaderSupport.redactTargetUrl(exchange.targetUrl));
        if (exchange.clientCtx.channel().isActive()) {
            ProxyHeaderSupport.writeStreamRejection(
                    exchange.clientCtx, status, message, admission.retryAfterSeconds());
        }
        release(exchange, true);
        finish(exchange.result, HttpProxyClient.ProxyResult.rejected(
                status.code(), ProxyHeaderSupport.elapsedMillis(exchange.startNanos)));
    }

    /** 按默认策略结束失败交换，并尽量回写错误给客户端。 */
    void fail(NettyUpstreamExchange exchange, Throwable err) {
        fail(exchange, err, true);
    }

    /** 只允许一个失败分支收尾：取消超时、拆连接并完成结果。 */
    void fail(NettyUpstreamExchange exchange, Throwable err, boolean writeClientError) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        NettyStreamBackpressureHandler.remove(exchange);
        releaseStream(exchange);
        exchange.body.abort();
        HttpProxyClient.ProxyResult result;
        if (!writeClientError) {
            // 413 已经回给客户端了，这里只拆上游，别再叠 502
            if (ProxyHeaderSupport.clearResponseStarted(exchange.clientCtx)
                    && exchange.clientCtx.channel().isActive()) {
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
    void succeed(NettyUpstreamExchange exchange, int statusCode, boolean keepAlive) {
        if (!exchange.done.compareAndSet(false, true)) {
            return;
        }
        exchange.cancelTimeouts();
        NettyStreamBackpressureHandler.remove(exchange);
        releaseStream(exchange);
        ProxyHeaderSupport.clearResponseStarted(exchange.clientCtx);
        release(exchange, !keepAlive);
        finish(exchange.result, HttpProxyClient.ProxyResult.upstream(
                statusCode, ProxyHeaderSupport.elapsedMillis(exchange.startNanos)));
    }

    static void writeResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream) {
        ProxyHeaderSupport.writeNettyResponseHeaders(ctx, upstream, false);
    }

    static void writeResponseHeaders(ChannelHandlerContext ctx, HttpResponse upstream, boolean eventStream) {
        ProxyHeaderSupport.writeNettyResponseHeaders(ctx, upstream, eventStream);
    }

    static void writeOn(ChannelHandlerContext ctx, Object msg, boolean flush) {
        ProxyHeaderSupport.writeOnEventLoop(ctx, msg, flush);
    }

    private void acquireAndSend(
            EventLoopChannelPool pool, EventLoop loop, ChannelHandlerContext clientCtx,
            HttpRequest request, String targetUrl, ParsedTarget target, InboundBodyPipe body,
            boolean writeClientError, ProxyOptions options, StreamAdmission.Permit preAdmitted,
            long startNanos, CompletableFuture<HttpProxyClient.ProxyResult> result,
            AtomicReference<NettyUpstreamExchange> exchangeRef) {
        try {
            if (loop.inEventLoop()) {
                Channel fast = pool.tryAcquireNow();
                if (fast != null) {
                    onChannelAcquired(pool, fast, clientCtx, request, targetUrl, target, body,
                            options, preAdmitted, startNanos, result, exchangeRef);
                    return;
                }
            }
            pool.acquire(
                    upstream -> onChannelAcquired(pool, upstream, clientCtx, request, targetUrl, target, body,
                            options, preAdmitted, startNanos, result, exchangeRef),
                    err -> onAcquireFailed(clientCtx, err, targetUrl, body, writeClientError, startNanos, result));
        } catch (Exception err) {
            onAcquireFailed(clientCtx, err, targetUrl, body, writeClientError, startNanos, result);
        }
    }

    private void onChannelAcquired(
            EventLoopChannelPool pool, Channel upstream, ChannelHandlerContext clientCtx,
            HttpRequest request, String targetUrl, ParsedTarget target, InboundBodyPipe body,
            ProxyOptions options, StreamAdmission.Permit preAdmitted, long startNanos,
            CompletableFuture<HttpProxyClient.ProxyResult> result,
            AtomicReference<NettyUpstreamExchange> exchangeRef) {
        if (result.isDone() || body.isAborted()) {
            // 入站已经拆了，这条刚借来的上游别发出去
            if (!result.isDone()) {
                finish(result, abortedResult(body, startNanos));
            }
            pool.release(upstream, true);
            return;
        }
        NettyUpstreamExchange exchange = new NettyUpstreamExchange(
                clientCtx, pool, upstream, result, startNanos, targetUrl, body);
        exchange.options = options;
        exchange.admitted = preAdmitted != null;
        exchange.permit = preAdmitted;
        exchange.inbound = request;
        exchange.streamIdleSeconds = options.streamIdleOr(streamIdleTimeoutSeconds);
        upstream.attr(EXCHANGE).set(exchange);
        exchangeRef.set(exchange);
        if (result.isDone() || body.isAborted()) {
            fail(exchange, new IOException("inbound aborted"), false);
            return;
        }
        try {
            exchange.timeout = scheduleExchangeTimeout(
                    exchange, options.requestTimeoutOr(requestTimeoutMillis.get()),
                    TimeUnit.MILLISECONDS, "upstream request timeout");
            startOutbound(exchange, request, target, body);
        } catch (Exception err) {
            fail(exchange, err);
        }
    }

    private void onAcquireFailed(
            ChannelHandlerContext clientCtx, Throwable err, String targetUrl, InboundBodyPipe body,
            boolean writeClientError, long startNanos, CompletableFuture<HttpProxyClient.ProxyResult> result) {
        if (result.isDone()) {
            return;
        }
        finish(result, handleError(clientCtx, err, targetUrl, startNanos, writeClientError));
        if (writeClientError) {
            body.abort();
        }
    }

    /** 在共享时间轮注册超时，触发时切回上游 Channel 所属 EventLoop 执行 fail。 */
    private Timeout scheduleExchangeTimeout(
            NettyUpstreamExchange exchange, long delay, TimeUnit unit, String message) {
        return timeoutWheel.scheduleOnEventLoop(
                exchange.upstream.eventLoop(), delay, unit,
                exchange.done::get, () -> fail(exchange, new TimeoutException(message)));
    }

    private void onInboundAborted(
            AtomicReference<NettyUpstreamExchange> exchangeRef, EventLoop loop,
            CompletableFuture<HttpProxyClient.ProxyResult> result, InboundBodyPipe body, long startNanos) {
        NettyUpstreamExchange exchange = exchangeRef.get();
        if (exchange == null) {
            finish(result, abortedResult(body, startNanos));
            return;
        }
        if (exchange.done.get()) {
            return;
        }
        Runnable abort = () -> fail(exchange, new IOException("inbound aborted"), false);
        if (loop.inEventLoop()) {
            abort.run();
        } else {
            try {
                loop.execute(abort);
            } catch (RejectedExecutionException alreadyTerminated) {
                abort.run();
            }
        }
    }

    /**
     * 向上游写请求头，并把入站 body 管道接到上游连接。
     * GET/空 body 一步构建 FullHttpRequest 发出：头先写、Last 还在 biz 线程路上时，上游已按 Content-Length:0 回了，
     * 出站 codec 还以为请求没写完，连接池下一发就会 502。
     */
    private void startOutbound(
            NettyUpstreamExchange exchange,
            HttpRequest request,
            ParsedTarget target,
            InboundBodyPipe body) {
        if (exchange.done.get() || body.isAborted()) {
            return;
        }
        ChannelFuture write;
        if (ProxyHeaderSupport.isEmptyBodyRequest(request)) {
            DefaultFullHttpRequest full = ProxyHeaderSupport.buildEmptyOutboundRequest(
                    exchange.clientCtx, request, target, exchange.options.requestContext());
            write = exchange.upstream.writeAndFlush(full);
            body.attachDiscard();
        } else {
            HttpRequest outbound = ProxyHeaderSupport.buildOutboundRequest(
                    exchange.clientCtx, request, target, exchange.options.requestContext());
            // 先 write 头再 attach body，避免请求头与首批已缓冲 body 拆成两次 syscall。
            write = exchange.upstream.write(outbound);
            body.attach(new InboundBodyPipe.Sink() {
                @Override
                public void accept(HttpContent chunk) {
                    writeInboundChunk(exchange, chunk);
                }

                @Override
                public void flush() {
                    flushPendingOutbound(exchange);
                }
            });
            if (!exchange.done.get() && !exchange.lastRequestWritten) {
                exchange.pendingRequestBytes = 0;
                exchange.upstream.flush();
            }
        }
        write.addListener(future -> {
            if (!future.isSuccess()) {
                fail(exchange, future.cause());
            }
        });
    }

    /** 将一片入站 body 零二次包装转交给上游，并在最后一片合并结束请求。 */
    private void writeInboundChunk(NettyUpstreamExchange exchange, HttpContent chunk) {
        if (exchange.done.get()) {
            chunk.release();
            return;
        }
        boolean handedOff = false;
        try {
            Channel upstream = exchange.upstream;
            boolean last = chunk instanceof LastHttpContent;
            ByteBuf data = chunk.content();
            int readable = data.readableBytes();
            if (last) {
                exchange.pendingRequestBytes = 0;
                exchange.lastRequestWritten = true;
                LastHttpContent lastChunk = (LastHttpContent) chunk;
                LastHttpContent frame;
                if (lastChunk.trailingHeaders().isEmpty() && !(lastChunk instanceof HttpRequest)) {
                    handedOff = true;
                    frame = lastChunk;
                } else if (lastChunk.trailingHeaders().isEmpty()) {
                    frame = readable > 0 ? new DefaultLastHttpContent(data.retain(), EmptyHttpHeaders.INSTANCE)
                            : LastHttpContent.EMPTY_LAST_CONTENT;
                } else {
                    frame = readable > 0 ? ProxyHeaderSupport.copyLastContent(lastChunk, data.retain())
                            : ProxyHeaderSupport.copyLastContent(lastChunk);
                }
                upstream.writeAndFlush(frame).addListener(write -> {
                    if (!write.isSuccess()) {
                        fail(exchange, write.cause());
                    }
                });
            } else if (readable > 0) {
                int pending = exchange.pendingRequestBytes + readable;
                // 非末块直接透传原 chunk 并复用 voidPromise，消灭二次包装与 Promise 分配。
                handedOff = true;
                upstream.write(chunk, upstream.voidPromise());
                if (pending >= REQUEST_FLUSH_BYTES) {
                    exchange.pendingRequestBytes = 0;
                    upstream.flush();
                } else {
                    exchange.pendingRequestBytes = pending;
                }
            }
            // 上游写不动时暂停客户端读取，形成背压；可写后由监听器恢复。
            NettyRequestBackpressureHandler.apply(exchange, upstream);
        } finally {
            if (!handedOff) {
                chunk.release();
            }
        }
    }

    /** 入站批读结束时刷出尚未达到 64 KiB 阈值的出站请求体，确保慢客户端不卡顿。 */
    private void flushPendingOutbound(NettyUpstreamExchange exchange) {
        if (exchange.done.get() || exchange.pendingRequestBytes <= 0) {
            return;
        }
        Channel upstream = exchange.upstream;
        if (upstream != null && upstream.isActive()) {
            exchange.pendingRequestBytes = 0;
            upstream.flush();
        }
    }

    /**
     * 网关主动结束一条 SSE（实例下线、被隔离、路由撤销）：给客户端发正常的结束块再拆上游，
     * 浏览器看到的是一次干净的流结束，EventSource 会自动重连并按最新路由走，
     * 而不是 ERR_INCOMPLETE_CHUNKED_ENCODING。
     */
    private void endStreamGracefully(NettyUpstreamExchange exchange) {
        if (exchange.done.get()) {
            return;
        }
        ProxyHeaderSupport.writeOnEventLoop(exchange.clientCtx, LastHttpContent.EMPTY_LAST_CONTENT, true);
        succeed(exchange, exchange.statusCode, false);
    }

    private void releaseStream(NettyUpstreamExchange exchange) {
        LongLivedRegistry.Registration registration = exchange.registration;
        if (registration != null) {
            registration.release();
        }
        if (exchange.streamReserved.compareAndSet(true, false)) {
            activeStreams.updateAndGet(v -> Math.max(0, v - 1));
        }
        StreamAdmission.Permit permit = exchange.permit;
        if (permit != null) {
            permit.release();
        }
    }

    private HttpProxyClient.ProxyResult rejectBeforeUpstream(
            ChannelHandlerContext clientCtx,
            InboundBodyPipe body,
            StreamAdmission.Verdict verdict,
            long startNanos) {
        body.abort();
        HttpResponseStatus status = ProxyHeaderSupport.rejectionStatus(verdict);
        log.warn("Reject event-stream request before upstream: reason={}", verdict);
        if (clientCtx.channel().isActive()) {
            ProxyHeaderSupport.writeStreamRejection(
                    clientCtx,
                    status,
                    ProxyHeaderSupport.rejectionMessage(verdict),
                    admission.retryAfterSeconds());
        }
        return HttpProxyClient.ProxyResult.rejected(
                status.code(), ProxyHeaderSupport.elapsedMillis(startNanos));
    }

    private void release(NettyUpstreamExchange exchange, boolean closeChannel) {
        Channel upstream = exchange.upstream;
        if (upstream == null) {
            return;
        }
        NettyRequestBackpressureHandler.cleanup(exchange);
        upstream.attr(EXCHANGE).set(null);
        if (!closeChannel && exchange.eventStream) {
            // 反压属于本次交换，归还连接前恢复读取，避免下一次普通请求一直等到超时。
            upstream.config().setAutoRead(true);
        }
        EventLoopChannelPool pool = exchange.pool;
        if (pool != null) {
            pool.release(upstream, closeChannel);
        } else if (closeChannel && upstream.isActive()) {
            upstream.close();
        }
    }

    /** 完成结果 Future；只有首次完成时才扣减在途计数。 */
    private void finish(CompletableFuture<HttpProxyClient.ProxyResult> result, HttpProxyClient.ProxyResult value) {
        if (result.complete(value)) {
            inFlight.decrement();
        }
    }

    /** 优先复用入站 Channel 的 EventLoop，不兼容时切到备用组。 */
    private EventLoop outboundLoop(ChannelHandlerContext clientCtx) {
        EventLoop loop = clientCtx.channel().eventLoop();
        if (ioTransport.sameFamily(loop)) {
            return loop;
        }
        return fallbackGroup().next();
    }

    /** 懒创建 I/O 模型不兼容时使用的备用 EventLoop 组。 */
    private synchronized EventLoopGroup fallbackGroup() {
        if (fallbackGroup == null) {
            fallbackGroup = ioTransport.newGroup(1);
        }
        return fallbackGroup;
    }

    /** 按 EventLoop 和上游地址创建一个单线程无锁连接池。 */
    private EventLoopChannelPool newPool(PoolKey key) {
        Bootstrap bootstrap = new Bootstrap()
                .group(key.loop)
                .channel(ioTransport.clientChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.RCVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(
                        RECV_BUF_MIN_BYTES, RECV_BUF_INITIAL_BYTES, RECV_BUF_MAX_BYTES))
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(
                        WRITE_WATER_MARK_LOW_BYTES, WRITE_WATER_MARK_HIGH_BYTES))
                .remoteAddress(key.host, key.port);
        return new EventLoopChannelPool(
                key.loop,
                bootstrap,
                new NettyUpstreamPoolHandler(
                        this, idleTimeoutSeconds, key.tls ? outboundTls : null, key.host, key.port),
                timeoutWheel,
                connectTimeoutMillis,
                maxConnectionsPerEventLoop,
                maxPendingAcquires);
    }

    /** 根据响应是否已开始和异常类型，关闭连接或回写对应错误码。 */
    private HttpProxyClient.ProxyResult handleError(
            ChannelHandlerContext ctx,
            Throwable err,
            String targetUrl,
            long startNanos,
            boolean writeClientError) {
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
            log.warn("Proxy request timeout, targetUrl={}", safeTarget);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.GATEWAY_TIMEOUT, "后端请求超时");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true).failedAt(phase);
        }
        if (cause instanceof HttpProxyClient.ResponseTooLargeException) {
            log.warn("Proxy response too large, targetUrl={}", safeTarget);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应体超过网关上限");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, false, false).failedAt(phase);
        }
        if (cause instanceof ConnectException
                || cause instanceof IllegalArgumentException
                || isConnectTimeout(cause)) {
            log.warn("Proxy target connection error, targetUrl={}", safeTarget, cause);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端连接失败");
            return HttpProxyClient.ProxyResult.gateway(
                    HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
        }
        log.warn("Proxy request IO error, targetUrl={}", safeTarget, cause);
        ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应异常");
        return HttpProxyClient.ProxyResult.gateway(
                HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false).failedAt(phase);
    }

    /** 入站拆了：超限 413，半截不送按 499。不算上游挂了。 */
    private static HttpProxyClient.ProxyResult abortedResult(InboundBodyPipe body, long startNanos) {
        int code = body != null && body.overflowed() ? 413 : 499;
        return new HttpProxyClient.ProxyResult(
                code, ProxyHeaderSupport.elapsedMillis(startNanos),
                false, false, "GATEWAY", "REQUEST_BODY", code == 413);
    }

    private static boolean isConnectTimeout(Throwable cause) {
        return cause != null && cause.getClass().getName().contains("ConnectTimeout");
    }

    /** 将异常归类为供指标和熔断器使用的代理结果。 */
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

    /** 剥掉连接和 Future 包装异常，保留真正的失败原因。 */
    private static Throwable unwrap(Throwable err) {
        Throwable cause = err;
        while (cause.getCause() != null
                && (cause instanceof ConnectTimeoutException
                        || cause.getClass().getName().contains("Completion"))) {
            cause = cause.getCause();
        }
        return cause == null ? err : cause;
    }

    private record PoolKey(EventLoop loop, String host, int port, boolean tls) {
    }
}
