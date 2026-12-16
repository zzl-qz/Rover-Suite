package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.filter.DefaultFilterChain;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.manage.GatewayManageApi;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.trace.OtlpTraceExporter;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 10:58:00
 * Description: 入站 Handler：头到了就开业务链，body 走管道，不再等 FullHttpRequest
 */
@Slf4j
public class GatewayHttpServerHandler extends ChannelInboundHandlerAdapter {

    /**
     * 一条入站连接同时只跑一个请求。
     * Handler 挂 biz 池时，pipeline 的第二个请求会进另一条业务线程，
     * 两头一起 write 会把 body 拧在一起。
     */
    private static final AttributeKey<Boolean> CHANNEL_BUSY =
            AttributeKey.valueOf("rover.inbound.busy");

    private static final AttributeKey<InboundExchange> INBOUND =
            AttributeKey.valueOf("rover.inbound.exchange");

    /** 429 掉的那一下，后续 chunk 丢掉，别灌进上一个请求的管道。 */
    private static final AttributeKey<Boolean> DRAIN =
            AttributeKey.valueOf("rover.inbound.drain");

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
    /** 连接级入站请求超时槽位缓存：同一条 Keep-Alive 连接热路径无需反复查 channel.attr。 */
    private InboundRequestStall.Watch stallWatch;

    public GatewayHttpServerHandler(GatewayRuntime runtime) {
        this(runtime, true);
    }

    public GatewayHttpServerHandler(GatewayRuntime runtime, boolean adminEnabled) {
        this(runtime, adminEnabled, GatewayDefaults.MAX_REQUEST_BODY_BYTES);
    }

    public GatewayHttpServerHandler(GatewayRuntime runtime, boolean adminEnabled, int maxBodyBytes) {
        this.runtime = runtime;
        this.manageApi = adminEnabled ? new GatewayManageApi(runtime) : null;
        this.maxBodyBytes = maxBodyBytes;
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
            if (msg instanceof FullHttpRequest) {
                if (content.refCnt() <= 0) {
                    return;
                }
                // FullHttpRequest 同时是 LastHttpContent：管道持有 body 副本，原对象在收尾统一释放避免直接内存泄漏。
                ByteBuf data = content.content();
                HttpContent copy = data.readableBytes() == 0
                        ? LastHttpContent.EMPTY_LAST_CONTENT
                        : new DefaultLastHttpContent(data.retainedDuplicate());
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
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        runtime.getMetricsRegistry().connectionOpened();
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        InboundExchange exchange = ctx.channel().attr(INBOUND).getAndSet(null);
        if (exchange != null) {
            exchange.body().abort();
            releaseOccupy(ctx.channel());
        }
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

    static String rawPath(String uri) {
        return InboundResponseWriter.rawPath(uri);
    }

    static void attachTraceId(HttpRequest request, GatewayRequestContext context, boolean enabled) {
        GatewayRequestTracer.attachTraceId(request, context, enabled);
    }

    /** 占用连接槽位。 */
    static boolean tryOccupy(Channel channel) {
        return channel.attr(CHANNEL_BUSY).compareAndSet(null, Boolean.TRUE);
    }

    /** 释放连接槽位并取消请求级空闲超时。 */
    static void releaseOccupy(Channel channel) {
        InboundRequestStall.cancel(channel);
        channel.attr(CHANNEL_BUSY).set(null);
    }

    /** 这根管子上还有单在跑。空闲回收看到 true 就别关。 */
    static boolean isOccupied(Channel channel) {
        return Boolean.TRUE.equals(channel.attr(CHANNEL_BUSY).get());
    }

    private void onHeaders(ChannelHandlerContext ctx, HttpRequest request) {
        String requestPath = rawPath(request.uri());
        if (Boolean.TRUE.equals(ctx.channel().attr(DRAIN).get())) {
            ReferenceCountUtil.release(request);
            return;
        }

        // 抢锁失败说明当前连接上已有未完成的 HTTP 请求
        if (!tryOccupy(ctx.channel())) {
            rejectPipelined(ctx, request, requestPath);
            return;
        }

        // Kubernetes 存活/就绪探针：无需管理口鉴权、不占用业务在途许可、普通路径零额外分配
        if (handleHealthProbeIfMatched(ctx, request, requestPath)) {
            return;
        }

        // FullHttpRequest 已含完整报文，无需挂接半包超时监控。
        if (!(request instanceof LastHttpContent)) {
            armRequestStall(ctx.channel());
        }

        // 管理口请求：等完整 body 到达后再同步交给 GatewayManageApi
        if (requestPath.startsWith(GatewayManageApi.PREFIX)) {
            InboundExchange exchange = new InboundExchange(requestPath, request, true, maxBodyBytes);
            ctx.channel().attr(INBOUND).set(exchange);
            return;
        }

        // 整机在途闸门限制
        if (!runtime.tryAcquireProcessingPermit()) {
            rejectOverloaded(ctx, requestPath);
            return;
        }

        dispatchBusinessRequest(ctx, request, requestPath);
    }

    private boolean handleHealthProbeIfMatched(
            ChannelHandlerContext ctx, HttpRequest request, String requestPath) {
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }
        if (HEALTHZ_PATH.equals(requestPath)) {
            boolean live = runtime.isLive();
            writeProbeResponse(
                    ctx,
                    live ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE,
                    live ? HEALTHZ_UP_BODY : HEALTHZ_DOWN_BODY);
            return true;
        }
        if (READYZ_PATH.equals(requestPath)) {
            boolean ready = runtime.isReady();
            writeProbeResponse(
                    ctx,
                    ready ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE,
                    ready ? READYZ_READY_BODY : READYZ_DRAINING_BODY);
            return true;
        }
        return false;
    }

    private void writeProbeResponse(ChannelHandlerContext ctx, HttpResponseStatus status, byte[] body) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpConstants.MEDIA_TYPE_JSON_UTF8);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        ctx.writeAndFlush(response);
        releaseOccupy(ctx.channel());
        ctx.channel().attr(DRAIN).set(Boolean.TRUE);
    }

    private void rejectPipelined(ChannelHandlerContext ctx, HttpRequest request, String requestPath) {
        log.warn("Gateway reject pipelined request path={}, reason={}",
                requestPath, HttpConstants.REJECT_CONNECTION_BUSY);
        ctx.channel().attr(DRAIN).set(Boolean.TRUE);
        runtime.getMetricsRegistry().recordEarlyRejection(429, HttpConstants.REJECT_CONNECTION_BUSY);
        InboundResponseWriter.writeText(
                ctx,
                HttpResponseStatus.TOO_MANY_REQUESTS,
                "Previous request still in progress on this connection",
                true,
                HttpConstants.REJECT_CONNECTION_BUSY);
        ReferenceCountUtil.release(request);
    }

    private void rejectOverloaded(ChannelHandlerContext ctx, String requestPath) {
        int used = runtime.inflightUsed();
        int max = runtime.maxInflight();
        runtime.getMetricsRegistry().recordReject(HttpConstants.REJECT_INFLIGHT_LIMIT);
        runtime.getMetricsRegistry().recordEarlyRejection(503, HttpConstants.REJECT_INFLIGHT_LIMIT);
        log.warn("Gateway overloaded, reject request path={}, reason={}, inflight={}/{}",
                requestPath, HttpConstants.REJECT_INFLIGHT_LIMIT, used, max);
        InboundResponseWriter.writeText(
                ctx,
                HttpResponseStatus.SERVICE_UNAVAILABLE,
                "Gateway is overloaded, please retry later",
                false,
                HttpConstants.REJECT_INFLIGHT_LIMIT);
        releaseOccupy(ctx.channel());
        ctx.channel().attr(DRAIN).set(Boolean.TRUE);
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
        ctx.channel().attr(INBOUND).set(exchange);

        boolean handedOff = false;
        try {
            CompletableFuture<Void> chainFuture;
            try {
                chainFuture = new DefaultFilterChain(runtime.currentFilters()).doFilter(context);
            } catch (Exception err) {
                chainFuture = CompletableFuture.failedFuture(err);
            }
            chainFuture.whenComplete((ignored, err) ->
                    finishBusiness(ctx, context, requestPath, err, permitRelease));
            handedOff = true;
        } finally {
            if (!handedOff) {
                context.getBodyPipe().abort();
                clearInbound(ctx);
                releaseOccupy(ctx.channel());
                permitRelease.run();
            }
        }
    }

    private void onContent(ChannelHandlerContext ctx, HttpContent content) {
        if (Boolean.TRUE.equals(ctx.channel().attr(DRAIN).get())) {
            boolean last = content instanceof LastHttpContent;
            content.release();
            if (last) {
                ctx.channel().attr(DRAIN).set(null);
            }
            return;
        }

        InboundExchange exchange = ctx.channel().attr(INBOUND).get();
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
            cancelRequestStall(ctx.channel());
        } else {
            armRequestStall(ctx.channel());
        }
        if (last && exchange.manage) {
            finishManage(ctx, exchange);
        }
    }

    /** 业务请求结束后的收尾：兜底错误响应、释放管道/槽位/许可，并补记指标与 Trace。 */
    private void finishBusiness(
            ChannelHandlerContext ctx,
            GatewayRequestContext context,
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
            clearInbound(ctx);
            releaseOccupy(ctx.channel());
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
            clearInbound(ctx);
            releaseOccupy(ctx.channel());
        }
    }

    /** body 超限：413 写完关连接。pipe.abort 会拆已经转出去的上游，别让后端干等。 */
    private void rejectTooLarge(ChannelHandlerContext ctx, InboundExchange exchange) {
        cancelRequestStall(ctx.channel());
        ctx.channel().attr(DRAIN).set(Boolean.TRUE);
        if (exchange.context != null && !exchange.context.isCompleted()) {
            exchange.context.writeText(
                    HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE,
                    "Request body too large",
                    null,
                    true);
        } else if (exchange.context == null) {
            InboundResponseWriter.writeText(
                    ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "Request body too large", true);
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

    private void clearInbound(ChannelHandlerContext ctx) {
        InboundExchange exchange = ctx.channel().attr(INBOUND).getAndSet(null);
        if (exchange != null) {
            exchange.body().abort();
        }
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
