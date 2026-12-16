package com.rover.gateway.core.proxy;

import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.ResponseInfo;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-07 09:12:00
 * Description: HTTP/1.1 反向代理客户端：将请求转发到目标 URL，并回写后端响应
 */
@Slf4j
public class HttpProxyClient {

    /** 默认连接超时（毫秒）。 */
    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = GatewayDefaults.CONNECT_TIMEOUT_MILLIS;

    /** 默认单次请求超时（毫秒）。 */
    public static final int DEFAULT_REQUEST_TIMEOUT_MILLIS = GatewayDefaults.REQUEST_TIMEOUT_MILLIS;

    /** 后端响应体硬上限；流式回写时边收边计，超限取消订阅并关连接。 */
    public static final int DEFAULT_MAX_RESPONSE_BYTES = GatewayDefaults.MAX_RESPONSE_BODY_BYTES;

    /** failurePhase：被网关准入控制拒绝。 */
    static final String ADMISSION_PHASE = "ADMISSION";

    private static final long DRAIN_POLL_INTERVAL_MILLIS = 20L;

    /** 复用同一个 HttpClient，避免每次请求都新建连接池。outbound=jdk 才建。 */
    private final HttpClient httpClient;
    /** Netty HTTP/1.1 & HTTPS 出站；outbound=netty 时走这条，JDK 客户端留着可切回。 */
    private final NettyUpstreamClient nettyClient;
    /** Netty HTTP/2（h2/h2c）与 gRPC（grpc/grpcs）多路复用出站。 */
    private final NettyHttp2UpstreamClient http2Client;
    /** WebSocket 需要专用连接，不能从普通 HTTP 连接池借用。 */
    private final WebSocketProxyClient webSocketClient;
    /** 存活的 SSE / WebSocket 长连接，供运行时在实例下线、路由变更时定向排空。 */
    private final LongLivedRegistry streams;
    /** 长连接建连准入：每 IP 并发上限 + 全局建连速率。 */
    private final StreamAdmission admission;
    /** 单次请求超时，可热更新。 */
    private final AtomicLong requestTimeoutMillis;
    /** 在途上游请求数（正在等待后端响应的请求），近似代理客户端连接池使用情况。 */
    private final AtomicInteger inFlight = new AtomicInteger();

    /** 使用默认连接/请求超时构造。 */
    public HttpProxyClient() {
        this(DEFAULT_CONNECT_TIMEOUT_MILLIS, DEFAULT_REQUEST_TIMEOUT_MILLIS);
    }

    /** 单测替身用，不建出站客户端。 */
    protected HttpProxyClient(Void unused) {
        this.streams = new LongLivedRegistry();
        this.admission = new StreamAdmission(GatewayOptions.defaults());
        this.requestTimeoutMillis = new AtomicLong(DEFAULT_REQUEST_TIMEOUT_MILLIS);
        this.httpClient = null;
        this.nettyClient = null;
        this.http2Client = null;
        this.webSocketClient = null;
    }

    /** 指定连接/请求超时构造。未传显式 options 时从系统属性读取。 */
    public HttpProxyClient(int connectTimeoutMillis, int requestTimeoutMillis) {
        this(connectTimeoutMillis, requestTimeoutMillis, entry -> true, GatewayOptions.fromSystemProperties());
    }

    public HttpProxyClient(int connectTimeoutMillis, int requestTimeoutMillis,
                           Predicate<LongLivedRegistry.Entry> streamRouteIsCurrent) {
        this(connectTimeoutMillis, requestTimeoutMillis, streamRouteIsCurrent,
                GatewayOptions.fromSystemProperties());
    }

    public HttpProxyClient(int connectTimeoutMillis, int requestTimeoutMillis,
                           Predicate<LongLivedRegistry.Entry> streamRouteIsCurrent,
                           GatewayOptions options) {
        GatewayOptions effective = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.streams = new LongLivedRegistry(streamRouteIsCurrent);
        this.admission = new StreamAdmission(effective);
        this.requestTimeoutMillis = new AtomicLong(requestTimeoutMillis);
        this.webSocketClient = new WebSocketProxyClient(
                connectTimeoutMillis, requestTimeoutMillis, streams, admission, effective);
        if (effective.useNettyOutbound()) {
            this.httpClient = null;
            this.nettyClient = new NettyUpstreamClient(
                    connectTimeoutMillis, requestTimeoutMillis, streams, admission, effective);
            this.http2Client = new NettyHttp2UpstreamClient(connectTimeoutMillis, requestTimeoutMillis, effective);
            log.info("Gateway 出站代理: Netty（支持 HTTP/1.1、HTTPS、HTTP/2 h2/h2c 与 gRPC 多路复用）");
        } else {
            // 强制 HTTP/1.1，避免部分后端对协议升级兼容不好。这是第一版出站，压测踩过坑，别删。
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(connectTimeoutMillis))
                    .version(HttpClient.Version.HTTP_1_1)
                    .build();
            this.nettyClient = null;
            this.http2Client = null;
            log.info("Gateway 出站代理: JDK HttpClient HTTP/1.1");
        }
    }

    static boolean useNettyOutbound() {
        return GatewayOptions.fromSystemProperties().useNettyOutbound();
    }

    /** 当前请求超时（毫秒）。 */
    public long getRequestTimeoutMillis() {
        return requestTimeoutMillis.get();
    }

    /** 在途上游请求数，近似代理客户端连接池使用情况。 */
    public int getInFlightCount() {
        if (nettyClient != null) {
            return nettyClient.getInFlightCount() + (http2Client == null ? 0 : http2Client.getInFlightCount());
        }
        return inFlight.get();
    }

    /** 活跃 SSE 流数（仅 Netty 出站统计）。 */
    public int getActiveSseCount() {
        return nettyClient != null ? nettyClient.getActiveStreamCount() : 0;
    }

    /** 活跃 WebSocket 会话数。 */
    public int getActiveWebSocketCount() {
        return webSocketClient != null ? webSocketClient.activeConnectionCount() : 0;
    }

    /**
     * 按条件优雅结束存活的长连接（SSE 正常收尾，WebSocket 发 Close 1001）。
     *
     * @param jitterMillis 各连接随机错开的最大延迟，避免客户端同一时刻集中重连
     * @return 命中的连接数
     */
    public int drainStreams(Predicate<LongLivedRegistry.Entry> filter, long jitterMillis) {
        return streams.drain(filter, jitterMillis);
    }

    /** 当前存活长连接的快照。 */
    public List<LongLivedRegistry.Entry> streamEntries() {
        return streams.snapshot();
    }

    /**
     * 停机前排空 WebSocket：按 RFC 6455 给两端发 Close 1001（Going Away），
     * 等客户端和上游应答，最多等 timeoutMillis，之后调用方再关事件循环。
     */
    public void drainWebSockets(long timeoutMillis) {
        if (webSocketClient != null) {
            webSocketClient.drain(timeoutMillis);
        }
    }

    /** 热更新请求超时，必须大于 0。 */
    public void setRequestTimeoutMillis(long timeoutMillis) {
        Checks.isTrue(timeoutMillis > 0,
                () -> new IllegalArgumentException("requestTimeoutMillis 必须大于 0"));
        this.requestTimeoutMillis.set(timeoutMillis);
        if (nettyClient != null) {
            nettyClient.setRequestTimeoutMillis(timeoutMillis);
        }
        if (http2Client != null) {
            http2Client.setRequestTimeoutMillis(timeoutMillis);
        }
    }

    /** 关掉 Netty 连接池；JDK 模式空操作。 */
    public void close() {
        if (nettyClient != null) {
            nettyClient.close();
        }
        if (http2Client != null) {
            http2Client.close();
        }
        if (webSocketClient != null) {
            webSocketClient.close();
        }
    }

    /**
     * 转发请求到目标 URL，并将后端响应写回当前客户端连接。
     * 异步实现：不占用调用线程等待上游；响应体边收边写，不再整包聚成 byte[]。
     *
     * @return 代理结果 Future：最终状态码、上游往返耗时、是否连接失败/超时，方便指标统计
     */
    public CompletableFuture<ProxyResult> forwardAsync(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl) {
        InboundBodyPipe body = request instanceof FullHttpRequest full
                ? InboundBodyPipe.fromFull(full, GatewayDefaults.MAX_REQUEST_BODY_BYTES)
                : InboundBodyPipe.empty(GatewayDefaults.MAX_REQUEST_BODY_BYTES);
        return forwardAsync(ctx, request, targetUrl, body);
    }

    public CompletableFuture<ProxyResult> forwardAsync(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body) {
        return forwardAsync(ctx, request, targetUrl, body, true);
    }

    public CompletableFuture<ProxyResult> forwardAsync(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError) {
        return forwardAsync(ctx, request, targetUrl, body, writeClientError, ProxyOptions.NONE);
    }

    /**
     * 同上，附带路由级超时和长连接归属。options 里为 null 的项沿用全局默认。
     * 路由级超时只对 Netty 出站和 WebSocket 生效；JDK 出站保持全局超时。
     */
    public CompletableFuture<ProxyResult> forwardAsync(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options) {
        ProxyOptions effectiveOptions = options == null ? ProxyOptions.NONE : options;
        if (WebSocketProxyClient.isWebSocketRequest(request)) {
            if (webSocketClient == null) {
                return CompletableFuture.completedFuture(ProxyResult.gateway(502, 0, false, false));
            }
            return webSocketClient.forwardAsync(ctx, request, targetUrl, body, writeClientError, effectiveOptions);
        }
        if (http2Client != null && shouldUseHttp2Outbound(request, targetUrl)) {
            return http2Client.forwardAsync(ctx, request, targetUrl, body, writeClientError, effectiveOptions);
        }
        if (nettyClient != null) {
            return nettyClient.forwardAsync(ctx, request, targetUrl, body, writeClientError, effectiveOptions);
        }
        return forwardViaJdk(ctx, request, targetUrl, body, writeClientError, effectiveOptions);
    }

    private static boolean shouldUseHttp2Outbound(HttpRequest request, String targetUrl) {
        if (targetUrl != null) {
            int colon = targetUrl.indexOf("://");
            if (colon > 0 && GatewaySystemProperties.isHttp2Scheme(targetUrl.substring(0, colon))) {
                return true;
            }
        }
        return ProxyHeaderSupport.isGrpcRequest(request);
    }

    /** 仅补发首次转发明确延迟的错误响应。 */
    public void writeDeferredError(ChannelHandlerContext ctx, ProxyResult result) {
        if (ctx == null || result == null || !result.deferredError() || !ctx.channel().isActive()) {
            return;
        }
        if (result.timeout()) {
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.GATEWAY_TIMEOUT, "后端请求超时");
            return;
        }
        ProxyHeaderSupport.writeProxyError(
                ctx,
                HttpResponseStatus.BAD_GATEWAY,
                result.connectFail() ? "后端连接失败" : "后端响应异常");
    }

    /** 启动校验：可信代理列表必须是合法的 IP / CIDR，否则抛 IllegalArgumentException。 */
    public static void validateTrustedProxies(List<String> entries) {
        if (entries != null) {
            StreamAdmission.parseCidrs(String.join(",", entries));
        }
    }

    /** 因单 IP 超限被拒的次数。 */
    public long getStreamRejectedByIpLimit() {
        return admission.rejectedIpLimit.sum();
    }

    /** 因建连速率超限被拒的次数。 */
    public long getStreamRejectedByRate() {
        return admission.rejectedRate.sum();
    }

    /** 当前持有长连接名额的客户端 IP 数。 */
    public int getStreamTrackedIps() {
        return admission.trackedIps();
    }

    /**
     * 停机排空：所有 SSE / WebSocket 各自在 [0, timeout/2] 内随机时刻优雅结束，
     * 否则几千个客户端在同一毫秒收到断开，会在同一毫秒重连。最多等 timeoutMillis。
     */
    public void drainAllStreams(long timeoutMillis) {
        streams.stopAccepting();
        streams.drain(entry -> true, Math.max(0, timeoutMillis / 2));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (streams.size() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(DRAIN_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 日志只保留 scheme/host/port/path，去掉 query 与 userInfo。 */
    public static String redactTargetUrl(String targetUrl) {
        return ProxyHeaderSupport.redactTargetUrl(targetUrl);
    }

    static void writeResponseHeaders(ChannelHandlerContext ctx, ResponseInfo info) {
        ProxyHeaderSupport.writeJdkResponseHeaders(ctx, info);
    }

    static void writeProxyError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        ProxyHeaderSupport.writeProxyError(ctx, status, message);
    }

    static void writeStreamRejection(ChannelHandlerContext ctx, HttpResponseStatus status, String message,
                                     long retryAfterSeconds) {
        ProxyHeaderSupport.writeStreamRejection(ctx, status, message, retryAfterSeconds);
    }

    static HttpResponseStatus rejectionStatus(StreamAdmission.Verdict verdict) {
        return ProxyHeaderSupport.rejectionStatus(verdict);
    }

    static String rejectionMessage(StreamAdmission.Verdict verdict) {
        return ProxyHeaderSupport.rejectionMessage(verdict);
    }

    static boolean wantsEventStream(HttpRequest request) {
        return ProxyHeaderSupport.wantsEventStream(request);
    }

    static void markResponseStarted(ChannelHandlerContext ctx, int statusCode) {
        ProxyHeaderSupport.markResponseStarted(ctx, statusCode);
    }

    static boolean isResponseStarted(ChannelHandlerContext ctx) {
        return ProxyHeaderSupport.isResponseStarted(ctx);
    }

    static String failurePhase(Throwable cause) {
        if (cause instanceof ConnectException) {
            return "CONNECT";
        }
        if (cause != null && cause.getClass().getName().contains("ConnectTimeout")) {
            return "CONNECT_TIMEOUT";
        }
        if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) {
            return "UPSTREAM_TIMEOUT";
        }
        if (cause instanceof ResponseTooLargeException) {
            return "UPSTREAM_RESPONSE_LIMIT";
        }
        if (cause instanceof IllegalArgumentException) {
            return "TARGET";
        }
        if (cause instanceof InterruptedException) {
            return "INTERRUPTED";
        }
        return "UPSTREAM_IO";
    }

    private CompletableFuture<ProxyResult> forwardViaJdk(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl,
            InboundBodyPipe body,
            boolean writeClientError,
            ProxyOptions options) {
        long startNanos = System.nanoTime();
        inFlight.incrementAndGet();
        return body.collectBytes().thenCompose(bytes -> {
            String effectiveTargetUrl = targetUrl;
            try {
                effectiveTargetUrl = ProxyHeaderSupport.resolveTargetUrl(targetUrl, options.rewrittenRequestUri());
                java.net.http.HttpRequest proxyRequest = buildJdkRequest(
                        ctx, request, effectiveTargetUrl, bytes, options.requestContext());
                String finalTargetUrl = effectiveTargetUrl;
                return httpClient
                        .sendAsync(proxyRequest,
                                info -> new JdkStreamingResponseSubscriber(
                                        ctx, info, DEFAULT_MAX_RESPONSE_BYTES, options.responseHeaderOps()))
                        .handle((proxyResponse, err) -> {
                            if (err != null) {
                                return handleJdkError(ctx, err, finalTargetUrl, startNanos, writeClientError);
                            }
                            return ProxyResult.upstream(
                                    proxyResponse.statusCode(),
                                    ProxyHeaderSupport.elapsedMillis(startNanos));
                        });
            } catch (Exception err) {
                return CompletableFuture.completedFuture(
                        handleJdkError(ctx, err, effectiveTargetUrl, startNanos, writeClientError));
            }
        }).exceptionally(err -> {
            if (body.isAborted()) {
                int code = body.overflowed() ? 413 : 499;
                return new ProxyResult(
                        code, ProxyHeaderSupport.elapsedMillis(startNanos),
                        false, false, "GATEWAY", "REQUEST_BODY", code == 413);
            }
            return handleJdkError(ctx, err, targetUrl, startNanos, writeClientError);
        }).whenComplete((ignored, err) -> inFlight.decrementAndGet());
    }

    private java.net.http.HttpRequest buildJdkRequest(
            ChannelHandlerContext ctx,
            HttpRequest request,
            String targetUrl,
            byte[] body,
            GatewayRequestContext requestContext) {
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(Duration.ofMillis(requestTimeoutMillis.get()))
                .version(HttpClient.Version.HTTP_1_1);
        ProxyHeaderSupport.copyRequestHeadersToJdk(ctx, request, builder, requestContext);
        // JDK 出站仍要整段 body；Netty 路径不走这里。
        return builder.method(request.method().name(), bodyPublisher(body)).build();
    }

    private static java.net.http.HttpRequest.BodyPublisher bodyPublisher(byte[] body) {
        if (body == null || body.length == 0) {
            return java.net.http.HttpRequest.BodyPublishers.noBody();
        }
        return java.net.http.HttpRequest.BodyPublishers.ofByteArray(body);
    }

    private ProxyResult handleJdkError(
            ChannelHandlerContext ctx,
            Throwable err,
            String targetUrl,
            long startNanos,
            boolean writeClientError) {
        Throwable cause = unwrap(err);
        String safeTarget = ProxyHeaderSupport.redactTargetUrl(targetUrl);
        // 响应头已写出时不能再塞 JSON 错包，只能关连接，避免半包后再写一个完整响应。
        Integer startedStatus = ProxyHeaderSupport.responseStatus(ctx);
        if (ProxyHeaderSupport.clearResponseStarted(ctx)) {
            if (ctx.channel().isActive()) {
                ctx.close();
            }
            return classifyJdkError(cause, startNanos).partialResponse(startedStatus);
        }
        if (!writeClientError) {
            return classifyJdkError(cause, startNanos).deferError();
        }
        long elapsed = ProxyHeaderSupport.elapsedMillis(startNanos);
        String phase = failurePhase(cause);
        if (cause instanceof HttpTimeoutException) {
            log.warn("Proxy request timeout, targetUrl={}", safeTarget, cause);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.GATEWAY_TIMEOUT, "后端请求超时");
            return ProxyResult.gateway(HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true)
                    .failedAt(phase);
        }
        if (cause instanceof ResponseTooLargeException) {
            log.warn("Proxy response too large, targetUrl={}, limit={}", safeTarget, DEFAULT_MAX_RESPONSE_BYTES);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应体超过网关上限");
            return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, false, false)
                    .failedAt(phase);
        }
        if (cause instanceof ConnectException) {
            log.warn("Proxy target connection error, targetUrl={}", safeTarget, cause);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端连接失败");
            return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false)
                    .failedAt(phase);
        }
        if (cause instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            log.warn("Proxy request interrupted, targetUrl={}", safeTarget, cause);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "代理请求被中断");
            return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false)
                    .failedAt(phase);
        }
        if (cause instanceof IllegalArgumentException) {
            log.warn("Invalid proxy target URL, targetUrl={}", safeTarget, cause);
            ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "目标 URL 非法");
            return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false)
                    .failedAt(phase);
        }
        log.warn("Proxy request IO error, targetUrl={}", safeTarget, cause);
        ProxyHeaderSupport.writeProxyError(ctx, HttpResponseStatus.BAD_GATEWAY, "后端响应异常");
        return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false)
                .failedAt(phase);
    }

    /** 头已发出后的失败：只归类指标，不再写 body。 */
    private static ProxyResult classifyJdkError(Throwable cause, long startNanos) {
        long elapsed = ProxyHeaderSupport.elapsedMillis(startNanos);
        String phase = failurePhase(cause);
        if (cause instanceof HttpTimeoutException) {
            return ProxyResult.gateway(HttpResponseStatus.GATEWAY_TIMEOUT.code(), elapsed, false, true)
                    .failedAt(phase);
        }
        if (cause instanceof ResponseTooLargeException) {
            return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, false, false)
                    .failedAt(phase);
        }
        return ProxyResult.gateway(HttpResponseStatus.BAD_GATEWAY.code(), elapsed, true, false)
                .failedAt(phase);
    }

    /** 解包 CompletionException/ExecutionException，拿到真正的业务异常。 */
    private static Throwable unwrap(Throwable err) {
        Throwable cause = err;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** 一次代理转发的统计结果。 */
    public record ProxyResult(int statusCode, long upstreamCostMillis, boolean connectFail, boolean timeout,
                              String responseOrigin, String failurePhase, boolean responseComplete,
                              boolean deferredError) {

        public ProxyResult(int statusCode, long upstreamCostMillis, boolean connectFail, boolean timeout,
                           String responseOrigin, String failurePhase, boolean responseComplete) {
            this(statusCode, upstreamCostMillis, connectFail, timeout, responseOrigin, failurePhase,
                    responseComplete, false);
        }

        /** 旧插件/测试缺少来源事实时保持 UNKNOWN，不能把 503/504 本身当成原因。 */
        public ProxyResult(int statusCode, long upstreamCostMillis, boolean connectFail, boolean timeout) {
            this(statusCode, upstreamCostMillis, connectFail, timeout,
                    connectFail || timeout ? "GATEWAY" : "UNKNOWN",
                    timeout ? "UPSTREAM_TIMEOUT" : connectFail ? "CONNECT" : "UNKNOWN",
                    true);
        }

        public static ProxyResult upstream(int status, long cost) {
            return new ProxyResult(status, cost, false, false, "UPSTREAM", "NONE", true);
        }

        /** 网关自己的准入拒绝（限流 / 总量满）：不是上游的错，不能拿去喂熔断器。 */
        public static ProxyResult rejected(int status, long cost) {
            return new ProxyResult(status, cost, false, false, "GATEWAY", ADMISSION_PHASE, true);
        }

        public boolean admissionRejected() {
            return ADMISSION_PHASE.equals(failurePhase);
        }

        ProxyResult failedAt(String phase) {
            boolean connect = "CONNECT".equals(phase) || "CONNECT_TIMEOUT".equals(phase);
            boolean timedOut = "UPSTREAM_TIMEOUT".equals(phase);
            return new ProxyResult(statusCode, upstreamCostMillis, connect, timedOut,
                    responseOrigin, phase, responseComplete, deferredError);
        }

        ProxyResult deferError() {
            return new ProxyResult(statusCode, upstreamCostMillis, connectFail, timeout,
                    responseOrigin, failurePhase, responseComplete, true);
        }

        public static ProxyResult gateway(int status, long cost, boolean connect, boolean timeout) {
            String phase = timeout ? "UPSTREAM_TIMEOUT" : connect ? "CONNECT_OR_IO" : "PROXY_RESPONSE";
            return new ProxyResult(status, cost, connect, timeout, "GATEWAY", phase, true);
        }

        public ProxyResult partialResponse(Integer startedStatus) {
            int effectiveStatus = startedStatus == null ? statusCode : startedStatus;
            String origin = startedStatus == null ? "UNKNOWN" : "UPSTREAM";
            return new ProxyResult(effectiveStatus, upstreamCostMillis, connectFail, timeout,
                    origin, failurePhase, false);
        }
    }

    /** 超限异常。 */
    static final class ResponseTooLargeException extends RuntimeException {
        ResponseTooLargeException(int maxBytes) {
            super("response body exceeds " + maxBytes + " bytes");
        }
    }
}
