package com.rover.gateway.core.filter;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.proxy.ProxyHeaderSupport;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.server.GatewayHttpServerHandler;
import com.rover.gateway.core.trace.RequestTrace;
import com.rover.gateway.core.trace.ResponseObservation;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.AsciiString;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

/**
 * Author: Daylight
 * Created: 2026-08-08 16:53:00
 * Description: RequestContext 的 Gateway 实现：封装 Netty 通道与 HTTP 请求，记录路由/目标 URL/状态码，支持 writeText 短路回写
 */
@Getter
public class GatewayRequestContext implements RequestContext {

    /** Netty 通道上下文，用来把响应写回客户端。 */
    private final ChannelHandlerContext channelContext;

    /** 入站请求行+头。body 走 bodyPipe，不再等 FullHttpRequest。 */
    private final HttpRequest request;

    /** 入站 body 边到边转；Filter 只看头。 */
    private final InboundBodyPipe bodyPipe;

    /** 请求路径，不含 query 参数。 */
    private final String requestPath;

    /** 请求开始处理的纳秒时间，用于统计耗时。 */
    private final long startNanos;
    /** 懒计算的墙钟开始时间戳（毫秒），仅在记录 Trace / OTLP 时按需反推，避免热路径每请求调用 currentTimeMillis。 */
    @Getter(AccessLevel.NONE)
    private volatile long startMillis;

    /** 懒分配的过滤器共享属性（非热点键或显式调用 getAttributes 时才初始化，热点键走强类型槽位零 HashMap 分配）。 */
    @Getter(AccessLevel.NONE)
    private Map<String, Object> attributes;
    @Getter(AccessLevel.NONE)
    private Object traceIdAttr;
    @Getter(AccessLevel.NONE)
    private Object pathParamsAttr;
    @Getter(AccessLevel.NONE)
    private Object consumerAttr;
    @Getter(AccessLevel.NONE)
    private Object jwtClaimsAttr;
    @Getter(AccessLevel.NONE)
    private Object jwtSubjectAttr;
    @Getter(AccessLevel.NONE)
    private Object wafHitAttr;
    @Getter(AccessLevel.NONE)
    private boolean attributesMaterialized;

    /** 懒分配的链路时间线阶段耗时（纳秒），按标记顺序排列；未标记时保持 null，热路径零分配。 */
    @Getter(AccessLevel.NONE)
    private List<Phase> phases;

    /** false 时 markPhase 空转，热路径不往 phases 里塞。 */
    @Setter
    private volatile boolean traceEnabled = true;

    /**
     * 记录一个处理阶段耗时。
     *
     * @param name      阶段名（receive/route/proxy/write）
     * @param costNanos 该阶段耗时（纳秒）
     */
    public void markPhase(String name, long costNanos) {
        if (!traceEnabled) {
            return;
        }
        if (costNanos < 0) {
            costNanos = 0;
        }
        if (phases == null) {
            phases = new ArrayList<>(INITIAL_PHASES_CAPACITY);
        }
        phases.add(new Phase(name, costNanos));
    }

    /** 所有已标记阶段耗时之和（纳秒），用于计算剩余写回耗时。 */
    public long phaseCostSumNanos() {
        if (phases == null || phases.isEmpty()) {
            return 0L;
        }
        long sum = 0;
        for (Phase phase : phases) {
            sum += phase.costNanos;
        }
        return sum;
    }

    /** 阶段耗时列表（毫秒，供时间线组装）。 */
    public List<RequestTrace.Phase> phaseCostsMillis() {
        if (phases == null || phases.isEmpty()) {
            return List.of();
        }
        List<RequestTrace.Phase> result = new ArrayList<>(phases.size());
        for (Phase phase : phases) {
            result.add(new RequestTrace.Phase(phase.name, phase.costNanos / NANOS_PER_MILLI));
        }
        return result;
    }

    /** 单阶段耗时记录。 */
    private static final class Phase {
        final String name;
        final long costNanos;

        Phase(String name, long costNanos) {
            this.name = name;
            this.costNanos = costNanos;
        }
    }

    /** 命中的路由规则，路由匹配后才会有值（volatile 保证异步插件跨线程恢复可见性）。 */
    private volatile RouteConfig route;
    /** 上游选择过滤器选出的目标实例，供 ProxyForwardFilter 转发。 */
    @Setter
    private volatile ChosenUpstream chosenUpstream;
    private volatile String routeUid;
    private volatile long routeGeneration;
    private volatile String responseOrigin = "UNKNOWN";
    private volatile String failurePhase = "UNKNOWN";
    private volatile String rejectReason;
    private volatile boolean responseComplete = true;
    /** 单次转发无重试时复用的不可变单元素视图，零 ArrayList/Object[] 分配与零拷贝。 */
    @Getter(AccessLevel.NONE)
    private List<ResponseObservation.Attempt> singleAttempt;
    /** 仅在发生重试（>=2 次上游尝试）时懒分配的可变列表；单次转发或短路响应保持 null。 */
    @Getter(AccessLevel.NONE)
    private List<ResponseObservation.Attempt> attempts;
    private final AtomicBoolean metricsRecorded = new AtomicBoolean();
    private final AtomicBoolean streamStartedNotified = new AtomicBoolean();
    private volatile Runnable onStreamStarted;
    /** 最终响应帧刷出前（同 EventLoop）释放入站 Keep-Alive 槽位的回调，最多执行一次。 */
    @Getter(AccessLevel.NONE)
    private volatile Runnable onBeforeFinalWrite;

    /** 登记事件流（SSE）首包到达时的回调（例如提前归还在途处理许可）。 */
    public void setOnStreamStarted(Runnable callback) {
        this.onStreamStarted = callback;
    }

    /** 登记最终响应帧写出前在 EventLoop 上释放入站槽位的钩子。 */
    public void setOnBeforeFinalWrite(Runnable callback) {
        this.onBeforeFinalWrite = callback;
    }

    /** 释放当前请求占用的入站 Keep-Alive 槽位（原子去重，最多触发一次）。 */
    public void releaseInboundSlot() {
        Runnable callback = BEFORE_FINAL_WRITE_UPDATER.getAndSet(this, null);
        if (callback != null) {
            callback.run();
        }
    }

    /** 触发一次事件流首包回调；重复调用无副作用。 */
    public void notifyStreamStarted() {
        if (streamStartedNotified.compareAndSet(false, true) && onStreamStarted != null) {
            onStreamStarted.run();
        }
    }

    public void setRoute(RouteConfig value) {
        routeUid = value == null ? null : value.getResourceUid();
        routeGeneration = value == null ? 0L : value.getGeneration();
        route = value;
    }

    public synchronized void recordAttempt(String hostPort, RouteTarget target,
                                           com.rover.gateway.core.proxy.HttpProxyClient.ProxyResult result) {
        ResponseObservation.Attempt attempt = new ResponseObservation.Attempt(hostPort,
                target == null ? null : target.serviceName(),
                target == null ? null : target.group(), result.statusCode(),
                result.responseOrigin(), result.failurePhase(), result.upstreamCostMillis(), result.responseComplete());
        if (attempts == null && singleAttempt == null) {
            singleAttempt = List.of(attempt);
            return;
        }
        if (attempts == null) {
            attempts = new ArrayList<>(INITIAL_ATTEMPTS_CAPACITY);
            attempts.add(singleAttempt.get(0));
            singleAttempt = null;
        }
        attempts.add(attempt);
    }

    /** 返回上游尝试记录列表（只读）；无转发尝试或单次尝试均零额外集合分配。 */
    public synchronized List<ResponseObservation.Attempt> getAttempts() {
        if (attempts != null) {
            return Collections.unmodifiableList(attempts);
        }
        return singleAttempt == null ? List.of() : singleAttempt;
    }

    public synchronized void completeProxy(com.rover.gateway.core.proxy.HttpProxyClient.ProxyResult result) {
        if (completed.get()) {
            // 本地 413 等已结束请求时不能被代理回调覆盖。
            return;
        }
        statusCode = result.statusCode();
        responseOrigin = result.responseOrigin();
        failurePhase = result.failurePhase();
        responseComplete = result.responseComplete();
        completed.set(true);
    }

    public synchronized ResponseObservation responseObservation() {
        boolean internalError = statusCode == null;
        List<ResponseObservation.Attempt> recorded = attempts != null ? attempts : singleAttempt;
        return new ResponseObservation(route == null ? "__unmatched__" : route.getId(),
                routeUid, routeGeneration,
                routeTarget == null ? null : routeTarget.serviceName(),
                routeTarget == null ? null : routeTarget.group(),
                upstreamHostPort, internalError ? "GATEWAY" : responseOrigin,
                internalError ? "INTERNAL" : failurePhase, rejectReason, responseComplete, recorded);
    }

    public boolean markMetricsRecorded() {
        return metricsRecorded.compareAndSet(false, true);
    }


    /** 灰度选中的版本目标；静态路由或未命中版本时为 null。 */
    @Setter
    private volatile RouteTarget routeTarget;

    /** 最终要转发的后端 URL。 */
    @Setter
    private volatile String targetUrl;

    /** 最终返回给客户端的状态码。 */
    @Setter
    private volatile Integer statusCode;

    /** 命中的上游实例 host:port，未转发时为 null。 */
    @Setter
    private volatile String upstreamHostPort;

    /** 上游往返耗时（毫秒，含连接 + 上游处理，java.net.http 不暴露拆分点）。 */
    @Setter
    private volatile long upstreamCostMillis;

    /** 上游是否连接失败（ConnectException/IOException/目标非法）。 */
    @Setter
    private volatile boolean upstreamConnectFail;

    /** 上游是否触发请求超时。 */
    @Setter
    private volatile boolean upstreamTimeout;

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final String ORIGIN_GATEWAY = "GATEWAY";
    private static final String PHASE_FILTER = "FILTER";
    private static final String PHASE_INTERNAL = "INTERNAL";
    private static final String ATTR_TRACE_ID = GatewayContextKeys.TRACE_ID;
    private static final String ATTR_PATH_PARAMS = GatewayContextKeys.PATH_PARAMS;
    private static final String ATTR_PLUGIN_CONSUMER = "rover.plugin.consumer";
    private static final String ATTR_PLUGIN_JWT_CLAIMS = "rover.plugin.jwt.claims";
    private static final String ATTR_PLUGIN_JWT_SUBJECT = "rover.plugin.jwt.subject";
    private static final String ATTR_PLUGIN_WAF_HIT = "rover.plugin.waf.hit";
    private static final AsciiString MEDIA_TYPE_TEXT_UTF8 = AsciiString.cached(HttpConstants.MEDIA_TYPE_TEXT_UTF8);
    private static final AsciiString REJECT_REASON_HEADER = AsciiString.cached(HttpConstants.REJECT_REASON_HEADER);
    private static final AsciiString ZERO_CONTENT_LENGTH = AsciiString.cached("0");
    private static final int INITIAL_ATTRIBUTES_CAPACITY = 4;
    private static final int INITIAL_PHASES_CAPACITY = 4;
    private static final int INITIAL_ATTEMPTS_CAPACITY = 2;
    private static final int INITIAL_HEADER_OPS_CAPACITY = 4;
    private static final AtomicReferenceFieldUpdater<GatewayRequestContext, W3cTraceContext> TRACE_CONTEXT_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(
                    GatewayRequestContext.class, W3cTraceContext.class, "traceContext");
    private static final AtomicReferenceFieldUpdater<GatewayRequestContext, Runnable> BEFORE_FINAL_WRITE_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(
                    GatewayRequestContext.class, Runnable.class, "onBeforeFinalWrite");

    /** 请求是否已经结束。跨 EventLoop / 业务线程，必须原子，避免两头各写一份响应。 */
    private final AtomicBoolean completed = new AtomicBoolean();

    /** 懒分配的响应头改写队列：无插件写入时保持 null，热路径零分配。 */
    @Getter(AccessLevel.NONE)
    private List<ResponseHeaderOp> responseHeaderOps;

    /** 被插件改写后的转发 URI；未改写时保持 null。 */
    @Getter(AccessLevel.NONE)
    private volatile String rewrittenRequestUri;

    /** 懒解析的 query 参数缓存；未读取或 URI 不含 query 时保持 null。 */
    @Getter(AccessLevel.NONE)
    private Map<String, List<String>> queryParams;

    /** 懒分配的路径参数映射（:param / *wildcard）；无参数时保持 null，热路径零分配。 */
    @Getter(AccessLevel.NONE)
    private volatile Map<String, String> pathParams;

    /** 懒初始化的 W3C Trace Context；未读取前保持 null，避免无关路径额外分配。 */
    @Getter(AccessLevel.NONE)
    private volatile W3cTraceContext traceContext;

    /** 构造：记录通道、请求与请求路径，并启动耗时计时。 */
    public GatewayRequestContext(
            ChannelHandlerContext channelContext,
            HttpRequest request,
            String requestPath) {
        this(channelContext, request, requestPath, GatewayDefaults.MAX_REQUEST_BODY_BYTES);
    }

    public GatewayRequestContext(
            ChannelHandlerContext channelContext,
            HttpRequest request,
            String requestPath,
            int maxBodyBytes) {
        this.channelContext = channelContext;
        this.request = request;
        this.requestPath = requestPath;
        this.bodyPipe = new InboundBodyPipe(maxBodyBytes);
        this.startNanos = System.nanoTime();
    }

    /** 懒计算请求开始时的墙钟毫秒时间戳，避免热路径无谓的系统时钟调用。 */
    public long getStartMillis() {
        long cached = startMillis;
        if (cached == 0L) {
            long elapsedMillis = Math.max(0L, (System.nanoTime() - startNanos) / NANOS_PER_MILLI);
            cached = System.currentTimeMillis() - elapsedMillis;
            startMillis = cached;
        }
        return cached;
    }

    /** 事件流响应头发出时刻；0 表示不是流，或还没开始推送。 */
    private volatile long streamStartedNanos;

    /** 代理层识别出 SSE 后调用：把本次请求的延迟口径固定在首包，之后的推送时长不再计入延迟。 */
    public void markStreamStarted() {
        if (streamStartedNanos == 0) {
            streamStartedNanos = System.nanoTime();
        }
    }

    public boolean isStreaming() {
        return streamStartedNanos != 0;
    }

    /**
     * 指标和延迟分位用的耗时。普通请求是请求总耗时；SSE 是到首包的耗时。
     * 否则一条挂 10 分钟的订阅流会被记成「一次耗时 10 分钟的请求」，把该路由的 P99 拉到天上。
     */
    public long metricsLatencyMillis() {
        long end = streamStartedNanos != 0 ? streamStartedNanos : System.nanoTime();
        return Math.max(0L, (end - startNanos) / NANOS_PER_MILLI);
    }

    /**
     * 返回共享属性表（可变映射，兼容外部直接读写契约）；首次访问时才懒初始化并将热点槽位同步合入。
     * 热路径读取优先使用 {@link #getAttribute(String)} 以避免无谓 HashMap 分配。
     */
    public Map<String, Object> getAttributes() {
        if (!attributesMaterialized) {
            if (attributes == null) {
                attributes = new HashMap<>(INITIAL_ATTRIBUTES_CAPACITY);
            }
            flushHotAttr(ATTR_TRACE_ID, traceIdAttr);
            flushHotAttr(ATTR_PATH_PARAMS, pathParamsAttr);
            flushHotAttr(ATTR_PLUGIN_CONSUMER, consumerAttr);
            flushHotAttr(ATTR_PLUGIN_JWT_CLAIMS, jwtClaimsAttr);
            flushHotAttr(ATTR_PLUGIN_JWT_SUBJECT, jwtSubjectAttr);
            flushHotAttr(ATTR_PLUGIN_WAF_HIT, wafHitAttr);
            attributesMaterialized = true;
        }
        return attributes;
    }

    private void flushHotAttr(String key, Object value) {
        if (value != null) {
            attributes.put(key, value);
        }
    }

    /** @param key 属性名 @return 属性值，不存在时 null */
    @Override
    public Object getAttribute(String key) {
        if (key == null) {
            return attributes == null ? null : attributes.get(null);
        }
        if (!attributesMaterialized) {
            return switch (key) {
                case ATTR_TRACE_ID -> traceIdAttr;
                case ATTR_PATH_PARAMS -> pathParamsAttr;
                case ATTR_PLUGIN_CONSUMER -> consumerAttr;
                case ATTR_PLUGIN_JWT_CLAIMS -> jwtClaimsAttr;
                case ATTR_PLUGIN_JWT_SUBJECT -> jwtSubjectAttr;
                case ATTR_PLUGIN_WAF_HIT -> wafHitAttr;
                default -> attributes == null ? null : attributes.get(key);
            };
        }
        return attributes.get(key);
    }

    /** 读取请求头，Netty Headers 已经提供大小写不敏感匹配。 */
    @Override
    public String requestHeader(String name) {
        return name == null || request == null ? null : request.headers().get(name);
    }

    @Override
    public String requestMethod() {
        return request == null || request.method() == null ? "" : request.method().name();
    }

    @Override
    public String requestPath() {
        return requestPath == null ? "" : requestPath;
    }

    @Override
    public String requestUri() {
        if (rewrittenRequestUri != null) {
            return rewrittenRequestUri;
        }
        return request == null || request.uri() == null ? requestPath() : request.uri();
    }

    @Override
    public String clientIp() {
        if (channelContext == null || channelContext.channel() == null) {
            return "";
        }
        if (channelContext.handler() instanceof GatewayHttpServerHandler serverHandler) {
            String cached = serverHandler.cachedClientIp(channelContext);
            return cached == null ? "" : cached;
        }
        SocketAddress remote = channelContext.channel().remoteAddress();
        if (remote == null && channelContext.channel().parent() != null) {
            remote = channelContext.channel().parent().remoteAddress();
        }
        if (remote instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return "";
    }

    @Override
    public String queryParam(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        String uri = requestUri();
        if (uri.indexOf('?') < 0) {
            return null;
        }
        if (queryParams == null) {
            queryParams = new QueryStringDecoder(uri).parameters();
        }
        List<String> values = queryParams.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    @Override
    public void setRequestHeader(String name, String value) {
        if (request != null && name != null && !name.isBlank() && value != null) {
            request.headers().set(ProxyHeaderSupport.trustedHeaderName(name),
                    ProxyHeaderSupport.trustedHeaderValue(value));
        }
    }

    @Override
    public void addRequestHeader(String name, String value) {
        if (request != null && name != null && !name.isBlank() && value != null) {
            request.headers().add(ProxyHeaderSupport.trustedHeaderName(name),
                    ProxyHeaderSupport.trustedHeaderValue(value));
        }
    }

    @Override
    public void removeRequestHeader(String name) {
        if (request != null && name != null && !name.isBlank()) {
            request.headers().remove(name);
        }
    }

    @Override
    public void setRequestUri(String uri) {
        this.rewrittenRequestUri = Checks.isNotBlank(uri, () -> new IllegalArgumentException("重写后的请求 URI 不能为空"));
        this.queryParams = null;
    }

    /** 返回插件改写后的请求 URI；未发生改写时返回 {@code null}。 */
    public String rewrittenRequestUri() {
        return rewrittenRequestUri;
    }

    @Override
    public void addResponseHeaderOp(ResponseHeaderOp op) {
        if (op == null) {
            return;
        }
        if (responseHeaderOps == null) {
            responseHeaderOps = new ArrayList<>(INITIAL_HEADER_OPS_CAPACITY);
        }
        responseHeaderOps.add(op);
    }

    /** 返回路由路径参数（只读）；无参数时零分配返回 {@link Map#of()}。 */
    public Map<String, String> getPathParams() {
        return pathParams == null || pathParams.isEmpty() ? Map.of() : pathParams;
    }

    /** 设置路由路径参数；空映射时保持 null 以避免热路径多余引用。 */
    public void setPathParams(Map<String, String> params) {
        this.pathParams = params == null || params.isEmpty() ? null : Collections.unmodifiableMap(params);
    }

    /** 返回已登记的响应头改写操作列表；未登记时零分配返回 {@link List#of()}。 */
    public List<ResponseHeaderOp> responseHeaderOps() {
        return responseHeaderOps == null ? List.of() : Collections.unmodifiableList(responseHeaderOps);
    }

    /** 懒解析或生成当前请求的 W3C Trace Context（无锁 CAS 保证并发首次读取结果一致）。 */
    public W3cTraceContext traceContext() {
        W3cTraceContext current = traceContext;
        if (current != null) {
            return current;
        }
        W3cTraceContext created = W3cTraceContext.fromIncoming(
                requestHeader(W3cTraceContext.TRACEPARENT_HEADER),
                requestHeader(W3cTraceContext.TRACESTATE_HEADER));
        if (TRACE_CONTEXT_UPDATER.compareAndSet(this, null, created)) {
            return created;
        }
        return traceContext;
    }

    /** 显式覆盖当前请求的 W3C Trace Context。 */
    public void setTraceContext(W3cTraceContext traceContext) {
        this.traceContext = traceContext;
    }

    /** 当前请求的 W3C 32 位十六进制 traceId。 */
    public String traceId() {
        return traceContext().traceId();
    }

    /** 当前网关跳的 W3C 16 位十六进制 spanId。 */
    public String spanId() {
        return traceContext().spanId();
    }

    /** 入站上游的 W3C 16 位十六进制 parentSpanId；新根链路时为 {@code null}。 */
    public String parentSpanId() {
        return traceContext().parentSpanId();
    }

    /** 向下游传播的标准 W3C {@code traceparent} 头值。 */
    public String outboundTraceparent() {
        return traceContext().outboundTraceparent();
    }

    /** 写入过滤器共享属性；内置高频键优先写入强类型槽位，零 HashMap 分配。 */
    @Override
    public void setAttribute(String key, Object value) {
        if (key != null && !attributesMaterialized && writeHotAttr(key, value)) {
            return;
        }
        if (attributes == null) {
            attributes = new HashMap<>(INITIAL_ATTRIBUTES_CAPACITY);
        }
        attributes.put(key, value);
    }

    private boolean writeHotAttr(String key, Object value) {
        switch (key) {
            case ATTR_TRACE_ID -> traceIdAttr = value;
            case ATTR_PATH_PARAMS -> pathParamsAttr = value;
            case ATTR_PLUGIN_CONSUMER -> consumerAttr = value;
            case ATTR_PLUGIN_JWT_CLAIMS -> jwtClaimsAttr = value;
            case ATTR_PLUGIN_JWT_SUBJECT -> jwtSubjectAttr = value;
            case ATTR_PLUGIN_WAF_HIT -> wafHitAttr = value;
            default -> {
                return false;
            }
        }
        return true;
    }

    /** @return 请求是否已结束（响应已写回或不再继续转发） */
    @Override
    public boolean isCompleted() {
        return completed.get();
    }

    /** 标记请求已结束，后续过滤器不会再执行。 */
    @Override
    public void markCompleted() {
        completed.set(true);
    }

    /** 供内置和外挂 Filter 统一短路请求。 */
    @Override
    public void reject(int status, String body) {
        writeText(HttpResponseStatus.valueOf(status), body == null ? "" : body);
    }

    /** 供插件短路回写自定义状态码、Content-Type、响应头与 UTF-8 正文；已结束的请求不再重复写出。 */
    @Override
    public synchronized void writeResponse(int status, String contentType, Map<String, String> headers, String body) {
        if (completed.get()) {
            return;
        }
        HttpResponseStatus responseStatus = HttpResponseStatus.valueOf(status);
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = ProxyHeaderSupport.newUnvalidatedFullResponse(
                responseStatus, payload.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(payload));
        try {
            if (headers != null && !headers.isEmpty()) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    String name = entry.getKey();
                    String value = entry.getValue();
                    if (name != null && !name.isBlank() && value != null) {
                        response.headers().set(ProxyHeaderSupport.trustedHeaderName(name),
                                ProxyHeaderSupport.trustedHeaderValue(value));
                    }
                }
            }
            if (contentType != null && !contentType.isBlank()) {
                response.headers().set(HttpHeaderNames.CONTENT_TYPE, ProxyHeaderSupport.trustedHeaderValue(contentType));
            } else if (!response.headers().contains(HttpHeaderNames.CONTENT_TYPE)) {
                response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_TEXT_UTF8);
            }
            response.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
            setContentLength(response, payload.length);
        } catch (RuntimeException ex) {
            response.release();
            throw ex;
        }
        if (!completed.compareAndSet(false, true)) {
            response.release();
            return;
        }
        this.responseOrigin = ORIGIN_GATEWAY;
        this.failurePhase = status == HttpResponseStatus.INTERNAL_SERVER_ERROR.code() ? PHASE_INTERNAL : PHASE_FILTER;
        this.statusCode = responseStatus.code();
        dispatchShortCircuitResponse(response, false);
    }

    /** 供过滤器短路时直接回写纯文本响应（text/plain）。 */
    public void writeText(HttpResponseStatus status, String responseBody) {
        writeText(status, responseBody, null);
    }

    /** 短路回写；rejectReason 非空时带上 X-Rover-Reject-Reason。已结束的请求不再写第二份。 */
    public void writeText(HttpResponseStatus status, String responseBody, String rejectReason) {
        writeText(status, responseBody, rejectReason, false);
    }

    /** closeConnection=true 写完就关，413 这种半截请求别留着复用。 */
    public synchronized void writeText(
            HttpResponseStatus status, String responseBody, String rejectReason, boolean closeConnection) {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        this.responseOrigin = ORIGIN_GATEWAY;
        this.failurePhase = "ROUTE_UNMATCHED".equals(rejectReason) ? "ROUTE"
                : HttpConstants.REJECT_NO_UPSTREAM.equals(rejectReason) ? "DISCOVERY"
                : HttpConstants.REJECT_CIRCUIT_OPEN.equals(rejectReason) ? "CIRCUIT_BREAKER"
                : status.code() == HttpResponseStatus.INTERNAL_SERVER_ERROR.code() ? PHASE_INTERNAL : PHASE_FILTER;
        this.rejectReason = rejectReason;
        this.statusCode = status.code();
        byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = ProxyHeaderSupport.newUnvalidatedFullResponse(
                status, body.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, MEDIA_TYPE_TEXT_UTF8);
        setContentLength(response, body.length);
        if (rejectReason != null && !rejectReason.isBlank()) {
            response.headers().set(REJECT_REASON_HEADER, ProxyHeaderSupport.trustedHeaderValue(rejectReason));
        }
        if (closeConnection) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        dispatchShortCircuitResponse(response, closeConnection);
    }

    private static void setContentLength(FullHttpResponse response, int length) {
        if (length == 0) {
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, ZERO_CONTENT_LENGTH);
        } else {
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, length);
        }
    }

    private void dispatchShortCircuitResponse(FullHttpResponse response, boolean closeConnection) {
        if (channelContext == null) {
            releaseInboundSlot();
            response.release();
            return;
        }
        EventLoop loop = channelContext.channel() == null ? null : channelContext.channel().eventLoop();
        if (loop == null || loop.inEventLoop()) {
            flushFinalResponse(response, closeConnection);
        } else {
            loop.execute(() -> flushFinalResponse(response, closeConnection));
        }
    }

    private void flushFinalResponse(FullHttpResponse response, boolean closeConnection) {
        if (!closeConnection) {
            releaseInboundSlot();
            channelContext.writeAndFlush(response, channelContext.voidPromise());
            return;
        }
        channelContext.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
