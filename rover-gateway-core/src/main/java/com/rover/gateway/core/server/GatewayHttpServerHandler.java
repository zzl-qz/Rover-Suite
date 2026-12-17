package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.filter.DefaultFilterChain;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.manage.GatewayManageApi;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.tls.SniCertRegistry;
import com.rover.gateway.core.tls.TlsContextFactory;
import com.rover.gateway.core.trace.OtlpTraceExporter;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AsciiString;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.EventExecutorGroup;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 10:58:00
 * Description: 入站 Handler：头到了就开业务链，body 走管道，不再等 FullHttpRequest
 */
@Slf4j
public class GatewayHttpServerHandler extends ChannelInboundHandlerAdapter {

    /**
     * 兜底连接占用属性（仅当单测直接对无 GatewayHttpServerHandler 的 Channel 调静态方法时使用）。
     * 真实连接热路径全部走 Handler 实例字段，避免每请求扫描 channel.attr。
     */
    private static final AttributeKey<Boolean> CHANNEL_BUSY =
            AttributeKey.valueOf("rover.inbound.busy");

    /** 抢占槽位到建立 InboundExchange 之间的过渡占位符。 */
    private static final Object PROVISIONAL_SLOT = new Object();

    private static final AtomicReferenceFieldUpdater<GatewayHttpServerHandler, Object> SLOT_OWNER_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(GatewayHttpServerHandler.class, Object.class, "slotOwner");

    private static final AtomicReferenceFieldUpdater<GatewayHttpServerHandler, InboundExchange> INBOUND_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(
                    GatewayHttpServerHandler.class, InboundExchange.class, "activeInbound");

    private static final HttpHeadersFactory UNVALIDATED_HEADERS_FACTORY =
            DefaultHttpHeadersFactory.headersFactory().withValidation(false);
    private static final AsciiString MEDIA_TYPE_JSON_UTF8 =
            AsciiString.cached(HttpConstants.MEDIA_TYPE_JSON_UTF8);
    private static final AsciiString CACHE_CONTROL_NO_STORE = AsciiString.cached("no-store");
    private static final String HEALTHZ_PATH = "/healthz";
    private static final String READYZ_PATH = "/readyz";
    private static final byte[] HEALTHZ_UP_BODY = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HEALTHZ_DOWN_BODY = "{\"status\":\"DOWN\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] READYZ_READY_BODY = "{\"status\":\"READY\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] READYZ_DRAINING_BODY = "{\"status\":\"DRAINING\"}".getBytes(StandardCharsets.UTF_8);

    private final GatewayRuntime runtime;
    private final GatewayManageApi manageApi;
    private final int maxBodyBytes;
    private final int requestIdleTimeoutSeconds;
    /** 非空时（EL=false）仅将过滤器链与管理 API 投递至该业务线程池，body 分片全程留守原生 EventLoop。 */
    private final EventExecutorGroup bizGroup;
    /** 入站 TLS/mTLS 证书注册表快照；明文 HTTP 时为 null。 */
    private final SniCertRegistry sniCertRegistry;
    /** 连接级槽位归属（null=空闲，PROVISIONAL_SLOT=已占位，InboundExchange=当前在途请求）。 */
    private volatile Object slotOwner;
    /** 当前正在接收请求体的交换对象，按 CAS 精确匹配清理，杜绝误清下一笔请求。 */
    private volatile InboundExchange activeInbound;
    /** 429/503/413/探针已快速应答，后续残留 body chunk 直接丢弃。 */
    private volatile boolean drain;
    /** 当前请求是否已向客户端写出响应头（替代 channel.attr 扫描）。 */
    private volatile boolean responseStarted;
    /** 已写出响应头对应的状态码。 */
    private volatile Integer responseStatus;
    /** 连接级缓存的客户端 IP 与已验 mTLS 证书身份（每条连接仅解析一次，volatile 标志保障跨 bizGroup 可见性）。 */
    private String cachedClientIp;
    private volatile boolean clientIpResolved;
    private TlsContextFactory.ClientCertIdentity cachedClientCert;
    private volatile boolean clientCertResolved;
    /** 当前批读周期内是否收到过非末块 body chunk，用于 channelReadComplete 合并刷新半包超时。 */
    private boolean sawNonLastBodyChunk;
    /** 连接级入站请求超时槽位缓存：同一条 Keep-Alive 连接热路径无需反复查 channel.attr。 */
    private volatile InboundRequestStall.Watch stallWatch;

    public GatewayHttpServerHandler(GatewayRuntime runtime) {
        this(runtime, true);
    }

    public GatewayHttpServerHandler(GatewayRuntime runtime, boolean adminEnabled) {
        this(runtime, adminEnabled, GatewayDefaults.MAX_REQUEST_BODY_BYTES);
    }

    public GatewayHttpServerHandler(GatewayRuntime runtime, boolean adminEnabled, int maxBodyBytes) {
        this(runtime, adminEnabled ? new GatewayManageApi(runtime) : null, maxBodyBytes, null, null);
    }

    /** 复用 GatewayHttpServer 共享的 GatewayManageApi，避免每条连接 / H2 流重复构建。 */
    GatewayHttpServerHandler(GatewayRuntime runtime, GatewayManageApi manageApi, int maxBodyBytes) {
        this(runtime, manageApi, maxBodyBytes, null, null);
    }

    GatewayHttpServerHandler(
            GatewayRuntime runtime, GatewayManageApi manageApi, int maxBodyBytes, EventExecutorGroup bizGroup) {
        this(runtime, manageApi, maxBodyBytes, bizGroup, null);
    }

    /** EventLoop 驻留构造：{@code bizGroup == null} 时全链路留在 EventLoop；非空时仅将过滤器链与管理 API 投递至业务线程池。 */
    GatewayHttpServerHandler(
            GatewayRuntime runtime, GatewayManageApi manageApi, int maxBodyBytes,
            EventExecutorGroup bizGroup, SniCertRegistry sniCertRegistry) {
        this.runtime = runtime;
        this.manageApi = manageApi;
        this.maxBodyBytes = maxBodyBytes;
        this.bizGroup = bizGroup;
        this.sniCertRegistry = sniCertRegistry;
        this.requestIdleTimeoutSeconds = runtime.getOptions().requestIdleTimeoutSeconds();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof HttpRequest request) {
            onHeaders(ctx, request);
            if (!(msg instanceof HttpContent)) {
                return;
            }
        }
        if (msg instanceof HttpContent content) {
            if (msg instanceof FullHttpRequest fullRequest) {
                if (content.refCnt() <= 0) {
                    return;
                }
                if (drain) {
                    drain = false;
                    ReferenceCountUtil.safeRelease(content);
                    return;
                }
                // FullHttpRequest 同时是 LastHttpContent：管道持有 body 副本，原对象在收尾统一释放避免直接内存泄漏。
                ByteBuf data = content.content();
                HttpContent copy;
                if (fullRequest.trailingHeaders().isEmpty()) {
                    copy = data.readableBytes() == 0
                            ? LastHttpContent.EMPTY_LAST_CONTENT
                            : new DefaultLastHttpContent(data.retainedDuplicate(), EmptyHttpHeaders.INSTANCE);
                } else {
                    DefaultLastHttpContent withTrailers = new DefaultLastHttpContent(
                            data.readableBytes() == 0 ? Unpooled.EMPTY_BUFFER : data.retainedDuplicate(),
                            false);
                    withTrailers.trailingHeaders().set(fullRequest.trailingHeaders());
                    copy = withTrailers;
                }
                try {
                    onContent(ctx, copy);
                } finally {
                    ReferenceCountUtil.safeRelease(content);
                }
                return;
            }
            onContent(ctx, content);
            return;
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        if (sawNonLastBodyChunk) {
            sawNonLastBodyChunk = false;
            armRequestStall(ctx.channel());
        }
        InboundExchange exchange = activeInbound;
        if (exchange != null && !exchange.manage) {
            exchange.body().flushSink();
        }
        super.channelReadComplete(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        runtime.getMetricsRegistry().connectionOpened();
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        InboundExchange exchange = INBOUND_UPDATER.getAndSet(this, null);
        if (exchange != null) {
            exchange.body().abort();
        }
        SLOT_OWNER_UPDATER.set(this, null);
        sawNonLastBodyChunk = false;
        drain = false;
        responseStarted = false;
        responseStatus = null;
        cachedClientCert = null;
        clientCertResolved = false;
        stallWatch = null;
        InboundRequestStall.unregister(ctx.channel());
        runtime.getMetricsRegistry().connectionClosed();
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (cause instanceof TooLongFrameException) {
            InboundResponseWriter.writeText(
                    ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "Request body too large", true);
            return;
        }
        log.warn("Gateway request handling error", cause);
        ctx.close();
    }

    /** 标记当前连接的响应头已开始写出（供 ProxyHeaderSupport 零 attr 扫描使用）。 */
    public void markResponseStarted(int statusCode) {
        this.responseStatus = statusCode;
        this.responseStarted = true;
    }

    /** 当前连接是否已写出响应头。 */
    public boolean isResponseStarted() {
        return responseStarted;
    }

    /** 返回已写出响应头的状态码；未写出时为 null。 */
    public Integer responseStatus() {
        return responseStatus;
    }

    /** 清除响应已开始标记并返回旧值。 */
    public boolean clearResponseStarted() {
        this.responseStatus = null;
        boolean previous = this.responseStarted;
        this.responseStarted = false;
        return previous;
    }

    /** 返回连接级缓存的客户端 IP，避免每请求重复解析 InetSocketAddress。 */
    public String cachedClientIp(ChannelHandlerContext ctx) {
        if (clientIpResolved) {
            return cachedClientIp;
        }
        String resolved = resolveClientIp(ctx);
        this.cachedClientIp = resolved;
        this.clientIpResolved = true;
        return resolved;
    }

    /** 当前入站 TLS 配置是否启用已验客户端证书身份头透传。 */
    public boolean shouldForwardClientCertHeaders() {
        return sniCertRegistry != null && sniCertRegistry.currentSettings().forwardClientCertHeaders();
    }

    /** 返回连接级缓存的已验 mTLS 客户端证书身份，热路径零重复计算 SHA-256。 */
    public TlsContextFactory.ClientCertIdentity cachedClientCert(ChannelHandlerContext ctx) {
        if (clientCertResolved) {
            return cachedClientCert;
        }
        TlsContextFactory.ClientCertIdentity resolved =
                ctx == null ? null : TlsContextFactory.resolveClientCert(ctx.channel());
        this.cachedClientCert = resolved;
        this.clientCertResolved = true;
        return resolved;
    }

    /** 在 EventLoop 刷出最终响应帧前释放当前活跃槽位，防止客户端立即发送下一笔 Keep-Alive 撞 429。 */
    public void releaseActiveSlotBeforeFinalWrite(Channel channel) {
        Object current = slotOwner;
        if (current instanceof InboundExchange exchange) {
            releaseExchangeSlot(channel, exchange);
        } else if (current != null && SLOT_OWNER_UPDATER.compareAndSet(this, current, null)) {
            cancelRequestStall(channel);
        }
    }

    static String rawPath(String uri) {
        return InboundResponseWriter.rawPath(uri);
    }

    static void attachTraceId(HttpRequest request, GatewayRequestContext context, boolean enabled) {
        GatewayRequestTracer.attachTraceId(request, context, enabled);
    }

    /** 占用连接槽位。 */
    static boolean tryOccupy(Channel channel) {
        GatewayHttpServerHandler handler = handlerOf(channel);
        if (handler != null) {
            return handler.tryOccupyProvisional();
        }
        return channel.attr(CHANNEL_BUSY).compareAndSet(null, Boolean.TRUE);
    }

    /** 释放连接槽位并取消请求级空闲超时。 */
    static void releaseOccupy(Channel channel) {
        GatewayHttpServerHandler handler = handlerOf(channel);
        if (handler != null) {
            handler.releaseAnySlot(channel);
            return;
        }
        InboundRequestStall.cancel(channel);
        channel.attr(CHANNEL_BUSY).set(null);
    }

    /** 这根管子上还有单在跑。空闲回收看到 true 就别关。 */
    static boolean isOccupied(Channel channel) {
        if (channel == null) {
            return false;
        }
        GatewayHttpServerHandler handler = handlerOf(channel);
        if (handler != null) {
            return handler.isSlotOccupied();
        }
        return Boolean.TRUE.equals(channel.attr(CHANNEL_BUSY).get());
    }

    boolean isSlotOccupied() {
        return slotOwner != null;
    }

    private boolean tryOccupyProvisional() {
        return SLOT_OWNER_UPDATER.compareAndSet(this, null, PROVISIONAL_SLOT);
    }

    private void bindExchangeSlot(InboundExchange exchange) {
        INBOUND_UPDATER.set(this, exchange);
        SLOT_OWNER_UPDATER.compareAndSet(this, PROVISIONAL_SLOT, exchange);
    }

    private void releaseProvisionalSlot(Channel channel) {
        if (SLOT_OWNER_UPDATER.compareAndSet(this, PROVISIONAL_SLOT, null)) {
            cancelRequestStall(channel);
        }
    }

    private void releaseAnySlot(Channel channel) {
        INBOUND_UPDATER.set(this, null);
        SLOT_OWNER_UPDATER.set(this, null);
        cancelRequestStall(channel);
    }

    /** 仅当槽位仍归属于 expectedExchange 时释放，杜绝异步延迟收尾误清下一笔 Keep-Alive 请求。 */
    void releaseExchangeSlot(Channel channel, InboundExchange expectedExchange) {
        if (expectedExchange == null) {
            return;
        }
        INBOUND_UPDATER.compareAndSet(this, expectedExchange, null);
        if (SLOT_OWNER_UPDATER.compareAndSet(this, expectedExchange, null)) {
            cancelRequestStall(channel);
        }
    }

    private static GatewayHttpServerHandler handlerOf(Channel channel) {
        return channel == null ? null : channel.pipeline().get(GatewayHttpServerHandler.class);
    }

    private static String resolveClientIp(ChannelHandlerContext ctx) {
        if (ctx == null || ctx.channel() == null) {
            return null;
        }
        SocketAddress remote = ctx.channel().remoteAddress();
        if (remote == null && ctx.channel().parent() != null) {
            remote = ctx.channel().parent().remoteAddress();
        }
        if (remote instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return null;
    }

    private void onHeaders(ChannelHandlerContext ctx, HttpRequest request) {
        String requestPath = rawPath(request.uri());
        if (drain) {
            ReferenceCountUtil.release(request);
            return;
        }

        // 抢锁失败说明当前连接上已有未完成的 HTTP 请求
        if (!tryOccupyProvisional()) {
            rejectPipelined(ctx, request, requestPath);
            return;
        }

        // Kubernetes 存活/就绪探针：无需管理口鉴权、不占用业务在途许可、普通路径零额外分配
        if (handleHealthProbeIfMatched(ctx, request, requestPath)) {
            return;
        }

        // Content-Length 显式超限时在 EventLoop 前置快路径直接回 413，不投递 bizGroup、不触碰上游
        if (HttpUtil.getContentLength(request, -1L) > maxBodyBytes) {
            rejectTooLargeEarly(ctx);
            return;
        }

        // FullHttpRequest 已含完整报文，无需挂接半包超时监控。
        if (!(request instanceof LastHttpContent)) {
            armRequestStall(ctx.channel());
        }

        // 管理口请求：等完整 body 到达后再同步交给 GatewayManageApi
        if (requestPath.startsWith(GatewayManageApi.PREFIX)) {
            InboundExchange exchange = new InboundExchange(requestPath, request, true, maxBodyBytes);
            bindExchangeSlot(exchange);
            return;
        }

        // 整机在途闸门限制
        if (!runtime.tryAcquireProcessingPermit()) {
            rejectOverloaded(ctx, requestPath);
            return;
        }

        dispatchBusinessRequest(ctx, request, requestPath);
    }

    private boolean handleHealthProbeIfMatched(ChannelHandlerContext ctx, HttpRequest request, String requestPath) {
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }
        if (HEALTHZ_PATH.equals(requestPath)) {
            boolean live = runtime.isLive();
            writeProbeResponse(ctx, live ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE,
                    live ? HEALTHZ_UP_BODY : HEALTHZ_DOWN_BODY);
            return true;
        }
        if (READYZ_PATH.equals(requestPath)) {
            boolean ready = runtime.isReady();
            writeProbeResponse(ctx, ready ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE,
                    ready ? READYZ_READY_BODY : READYZ_DRAINING_BODY);
            return true;
        }
        return false;
    }

    private void writeProbeResponse(ChannelHandlerContext ctx, HttpResponseStatus status, byte[] body) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body),
                UNVALIDATED_HEADERS_FACTORY.newHeaders(), EmptyHttpHeaders.INSTANCE);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_JSON_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, CACHE_CONTROL_NO_STORE);
        drain = true;
        releaseProvisionalSlot(ctx.channel());
        ctx.writeAndFlush(response, ctx.voidPromise());
    }

    private void rejectTooLargeEarly(ChannelHandlerContext ctx) {
        drain = true;
        releaseProvisionalSlot(ctx.channel());
        InboundResponseWriter.writeText(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "Request body too large", true);
    }

    private void rejectPipelined(ChannelHandlerContext ctx, HttpRequest request, String requestPath) {
        log.warn("Gateway reject pipelined request path={}, reason={}", requestPath, HttpConstants.REJECT_CONNECTION_BUSY);
        drain = true;
        runtime.getMetricsRegistry().recordEarlyRejection(
                HttpResponseStatus.TOO_MANY_REQUESTS.code(), HttpConstants.REJECT_CONNECTION_BUSY);
        InboundResponseWriter.writeText(ctx, HttpResponseStatus.TOO_MANY_REQUESTS,
                "Previous request still in progress on this connection", true, HttpConstants.REJECT_CONNECTION_BUSY);
        ReferenceCountUtil.release(request);
    }

    private void rejectOverloaded(ChannelHandlerContext ctx, String requestPath) {
        int used = runtime.inflightUsed();
        int max = runtime.maxInflight();
        runtime.getMetricsRegistry().recordReject(HttpConstants.REJECT_INFLIGHT_LIMIT);
        runtime.getMetricsRegistry().recordEarlyRejection(
                HttpResponseStatus.SERVICE_UNAVAILABLE.code(), HttpConstants.REJECT_INFLIGHT_LIMIT);
        log.warn("Gateway overloaded, reject request path={}, reason={}, inflight={}/{}",
                requestPath, HttpConstants.REJECT_INFLIGHT_LIMIT, used, max);
        drain = true;
        releaseProvisionalSlot(ctx.channel());
        InboundResponseWriter.writeText(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE,
                "Gateway is overloaded, please retry later", false, HttpConstants.REJECT_INFLIGHT_LIMIT);
    }

    private void dispatchBusinessRequest(ChannelHandlerContext ctx, HttpRequest request, String requestPath) {
        // 许可只能还一次：SSE 识别后会提前还，链路结束时还会再走一遍，用标志位去重。
        AtomicBoolean permitReturned = new AtomicBoolean();
        Runnable permitRelease = () -> {
            if (permitReturned.compareAndSet(false, true)) {
                runtime.releaseProcessingPermit();
            }
        };

        runtime.getMetricsRegistry().requestStarted();
        TlsContextFactory.applyClientCertHeaders(
                request.headers(), shouldForwardClientCertHeaders() ? cachedClientCert(ctx) : null);
        GatewayRequestContext context = new GatewayRequestContext(ctx, request, requestPath, maxBodyBytes);
        // 代理层识别出 SSE 后通过显式回调触发：延迟口径固定在首包，同时提前归还许可。
        context.setOnStreamStarted(() -> {
            context.markStreamStarted();
            permitRelease.run();
        });
        boolean traceOn = runtime.getTraceSettings().isEnabled();
        context.setTraceEnabled(traceOn);
        attachTraceId(request, context, traceOn);
        if (traceOn) {
            context.markPhase(TracePhase.RECEIVE.phaseName(), System.nanoTime() - context.getStartNanos());
        }

        InboundExchange exchange = new InboundExchange(requestPath, request, false, context);
        bindExchangeSlot(exchange);
        context.setOnBeforeFinalWrite(() -> releaseExchangeSlot(ctx.channel(), exchange));

        if (bizGroup == null) {
            executeBusinessChain(ctx, context, exchange, requestPath, permitRelease);
            return;
        }
        try {
            bizGroup.execute(() -> executeBusinessChain(ctx, context, exchange, requestPath, permitRelease));
        } catch (RejectedExecutionException err) {
            log.warn("Gateway business dispatch rejected, requestPath={}", requestPath, err);
            context.getBodyPipe().abort();
            releaseExchangeSlot(ctx.channel(), exchange);
            runtime.getMetricsRegistry().requestFinished();
            permitRelease.run();
            InboundResponseWriter.writeText(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "Gateway is shutting down", true);
        }
    }

    private void executeBusinessChain(
            ChannelHandlerContext ctx, GatewayRequestContext context,
            InboundExchange exchange, String requestPath, Runnable permitRelease) {
        boolean handedOff = false;
        try {
            CompletableFuture<Void> chainFuture;
            try {
                chainFuture = new DefaultFilterChain(runtime.currentFilters()).doFilter(context);
            } catch (Exception err) {
                chainFuture = CompletableFuture.failedFuture(err);
            }
            chainFuture.whenComplete((ignored, err) -> finishBusiness(ctx, context, exchange, requestPath, err, permitRelease));
            handedOff = true;
        } finally {
            if (!handedOff) {
                context.getBodyPipe().abort();
                releaseExchangeSlot(ctx.channel(), exchange);
                runtime.getMetricsRegistry().requestFinished();
                permitRelease.run();
            }
        }
    }

    private void onContent(ChannelHandlerContext ctx, HttpContent content) {
        if (drain) {
            boolean last = content instanceof LastHttpContent;
            content.release();
            if (last) {
                drain = false;
            }
            return;
        }

        InboundExchange exchange = activeInbound;
        if (exchange == null) {
            content.release();
            return;
        }

        InboundBodyPipe pipe = exchange.body();
        boolean last = content instanceof LastHttpContent;
        if (!pipe.offer(content)) {
            rejectTooLarge(ctx, exchange);
            return;
        }
        if (last) {
            sawNonLastBodyChunk = false;
            cancelRequestStall(ctx.channel());
        } else {
            sawNonLastBodyChunk = true;
        }
        if (last && exchange.manage) {
            dispatchManage(ctx, exchange);
        }
    }

    private void dispatchManage(ChannelHandlerContext ctx, InboundExchange exchange) {
        if (bizGroup == null) {
            finishManage(ctx, exchange);
            return;
        }
        try {
            bizGroup.execute(() -> finishManage(ctx, exchange));
        } catch (RejectedExecutionException err) {
            log.warn("Gateway manage dispatch rejected, path={}", exchange.path, err);
            exchange.body().abort();
            releaseExchangeSlot(ctx.channel(), exchange);
            InboundResponseWriter.writeText(
                    ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "Gateway is shutting down", true);
        }
    }

    /** 业务请求结束后的收尾：兜底错误响应、释放管道/槽位/许可，并补记指标与 Trace。 */
    private void finishBusiness(
            ChannelHandlerContext ctx,
            GatewayRequestContext context,
            InboundExchange exchange,
            String requestPath,
            Throwable err,
            Runnable permitRelease) {
        try {
            if (err != null) {
                log.warn("Gateway filter chain error, requestPath={}", requestPath, err);
            }
            if (!context.isCompleted()) {
                context.writeText(HttpResponseStatus.INTERNAL_SERVER_ERROR, "Gateway internal error");
            }
        } finally {
            context.getBodyPipe().abort();
            releaseExchangeSlot(ctx.channel(), exchange);
            runtime.getMetricsRegistry().requestFinished();
            try {
                runtime.getMetricsRegistry().recordCompleted(context);
            } catch (Exception statsError) {
                log.warn("Final response metrics failed", statsError);
            }
            OtlpTraceExporter exporter = runtime.getOtlpExporter();
            if (exporter != null && exporter.isEnabled()) {
                GatewayRequestTracer.recordIfNeeded(runtime, context, exporter);
            } else {
                GatewayRequestTracer.recordIfNeeded(runtime, context);
            }
            permitRelease.run();
        }
    }

    /** 管理口请求在收齐 body 后拼成 FullHttpRequest 分发给 GatewayManageApi。 */
    private void finishManage(ChannelHandlerContext ctx, InboundExchange exchange) {
        try {
            byte[] body = exchange.body().collectBytes().join();
            FullHttpRequest full = InboundResponseWriter.toFull(exchange.headers, body);
            try {
                if (manageApi != null) {
                    manageApi.handle(ctx, full, exchange.path);
                } else {
                    InboundResponseWriter.writeText(
                            ctx, HttpResponseStatus.NOT_FOUND, "Gateway Admin API is disabled");
                }
            } finally {
                full.release();
            }
        } catch (Exception err) {
            log.warn("Gateway manage API error, path={}", exchange.path, err);
            InboundResponseWriter.writeText(
                    ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "manage api error");
        } finally {
            exchange.body().abort();
            releaseExchangeSlot(ctx.channel(), exchange);
        }
    }

    /** body 超限：413 写完关连接。pipe.abort 会拆已经转出去的上游，别让后端干等。 */
    private void rejectTooLarge(ChannelHandlerContext ctx, InboundExchange exchange) {
        sawNonLastBodyChunk = false;
        cancelRequestStall(ctx.channel());
        drain = true;
        if (exchange.context != null && !exchange.context.isCompleted()) {
            exchange.context.writeText(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "Request body too large", null, true);
        } else if (exchange.context == null) {
            InboundResponseWriter.writeText(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "Request body too large", true);
        } else {
            ctx.close();
        }
    }

    private void armRequestStall(Channel channel) {
        if (requestIdleTimeoutSeconds <= 0) {
            return;
        }
        InboundRequestStall.Watch watch = stallWatch;
        if (watch == null) {
            watch = InboundRequestStall.watchFor(channel);
            stallWatch = watch;
        }
        if (watch != null) {
            watch.arm(requestIdleTimeoutSeconds);
        }
    }

    private void cancelRequestStall(Channel channel) {
        InboundRequestStall.Watch watch = stallWatch;
        if (watch != null) {
            watch.cancel();
            return;
        }
        InboundRequestStall.cancel(channel);
    }

    private static final class InboundExchange {
        final String path;
        final HttpRequest headers;
        final boolean manage;
        final GatewayRequestContext context;
        final InboundBodyPipe manageBody;

        InboundExchange(String path, HttpRequest headers, boolean manage, int maxBodyBytes) {
            this.path = path;
            this.headers = headers;
            this.manage = manage;
            this.context = null;
            this.manageBody = new InboundBodyPipe(maxBodyBytes);
        }

        InboundExchange(String path, HttpRequest headers, boolean manage, GatewayRequestContext context) {
            this.path = path;
            this.headers = headers;
            this.manage = manage;
            this.context = context;
            this.manageBody = null;
        }

        InboundBodyPipe body() {
            return context != null ? context.getBodyPipe() : manageBody;
        }
    }
}
