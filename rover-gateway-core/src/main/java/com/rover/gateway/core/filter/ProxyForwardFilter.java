package com.rover.gateway.core.filter;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.filter.retry.RetrySettings;
import com.rover.gateway.core.metrics.MetricsRegistry;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.proxy.ProxyOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * 流水线第 4 段（终端过滤器）：将请求流式转发到已选定上游，支持连不上换台重试并提交最终观测结果。
 */
@Slf4j
public class ProxyForwardFilter implements Filter {

    public static final int ORDER = Integer.MAX_VALUE;
    static final int JOINED_URL_CACHE_SIZE = 1024;
    static final int REWRITTEN_URL_CACHE_SIZE = 512;

    private static final int STREAM_OWNER_CACHE_SIZE = 64;
    private static final int STREAM_OWNER_CACHE_MASK = STREAM_OWNER_CACHE_SIZE - 1;
    private static final int JOINED_URL_CACHE_MASK = JOINED_URL_CACHE_SIZE - 1;
    private static final int REWRITTEN_URL_CACHE_MASK = REWRITTEN_URL_CACHE_SIZE - 1;
    private static final int MAX_CACHED_URI_LENGTH = 256;

    /** 热路径目标 URL 拼接有界直接映射缓存，消除重复字符串切片/拼接，并让 ParsedTarget 按引用 O(1) 命中。 */
    private static final JoinedUrlEntry[] JOINED_URL_CACHE = new JoinedUrlEntry[JOINED_URL_CACHE_SIZE];
    private static final RewrittenUrlEntry[] REWRITTEN_URL_CACHE = new RewrittenUrlEntry[REWRITTEN_URL_CACHE_SIZE];

    private final HttpProxyClient proxyClient;
    private final UpstreamSelector upstreamSelector;
    private final LoadBalancer loadBalancer;
    private final MetricsRegistry metricsRegistry;
    private final InstanceCircuitBreaker circuitBreaker;
    private final RetrySettings retry;
    private final CachedStreamOwner[] streamOwnerCache = new CachedStreamOwner[STREAM_OWNER_CACHE_SIZE];

    public ProxyForwardFilter(
            HttpProxyClient proxyClient,
            UpstreamSelector upstreamSelector,
            LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry,
            InstanceCircuitBreaker circuitBreaker,
            RetrySettings retry) {
        this.proxyClient = proxyClient;
        this.upstreamSelector = upstreamSelector;
        this.loadBalancer = loadBalancer;
        this.metricsRegistry = metricsRegistry;
        this.circuitBreaker = circuitBreaker;
        this.retry = retry;
    }

    @Override
    public String getName() {
        return "proxy-forward";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        GatewayRequestContext gatewayContext = (GatewayRequestContext) context;
        if (gatewayContext.isCompleted()) {
            return CompletableFuture.completedFuture(null);
        }

        RouteConfig route = gatewayContext.getRoute();
        ChosenUpstream chosen = gatewayContext.getChosenUpstream();
        if (route == null || chosen == null || chosen.baseUrl() == null) {
            gatewayContext.writeText(HttpResponseStatus.SERVICE_UNAVAILABLE, "No upstream selected");
            return CompletableFuture.completedFuture(null);
        }

        RouteTarget target = chosen.target();
        String requestPath = gatewayContext.getRequestPath();
        boolean mayRetry = retry != null && retry.isEnabled()
                && upstreamSelector.hasSibling(route, target, chosen.instance());

        boolean traceEnabled = gatewayContext.isTraceEnabled();
        long proxyStartNanos = traceEnabled ? System.nanoTime() : 0L;
        if (!mayRetry) {
            return forwardDirect(gatewayContext, route, requestPath, chosen, traceEnabled, proxyStartNanos);
        }
        return forwardOnce(gatewayContext, route, requestPath, chosen, false)
                .thenCompose(first -> retryOrFinish(gatewayContext, route, target, requestPath, chosen, first, true))
                .thenApply(attempt -> {
                    finishProxyAttempt(
                            gatewayContext,
                            UpstreamSelector.hostPortOf(attempt.instance()),
                            attempt.result(),
                            traceEnabled,
                            proxyStartNanos);
                    return null;
                });
    }

    private CompletableFuture<Void> forwardDirect(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            String requestPath,
            ChosenUpstream chosen,
            boolean traceEnabled,
            long proxyStartNanos) {
        String targetUrl = resolveAndLogTargetUrl(gatewayContext, route, requestPath, chosen);
        ServiceInstance instance = chosen.instance();
        if (loadBalancer != null && instance != null) {
            loadBalancer.onStart(instance);
        }
        AtomicBoolean breakerReported = (circuitBreaker != null && instance != null) ? new AtomicBoolean() : null;
        Runnable established = buildEstablishedCallback(instance, breakerReported);

        return proxyClient
                .forwardAsync(
                        gatewayContext.getChannelContext(),
                        gatewayContext.getRequest(),
                        targetUrl,
                        gatewayContext.getBodyPipe(),
                        true,
                        buildProxyOptions(
                                route,
                                chosen.target(),
                                instance,
                                established,
                                gatewayContext::notifyStreamStarted,
                                gatewayContext.responseHeaderOps(),
                                gatewayContext))
                .handle((result, err) -> {
                    completeAttemptHooks(instance, result, err, breakerReported);
                    if (err != null) {
                        throw rethrowUnchecked(err);
                    }
                    String hostPort = UpstreamSelector.hostPortOf(instance);
                    gatewayContext.recordAttempt(hostPort, chosen.target(), result);
                    finishProxyAttempt(gatewayContext, hostPort, result, traceEnabled, proxyStartNanos);
                    return null;
                });
    }

    private void finishProxyAttempt(
            GatewayRequestContext gatewayContext,
            String hostPort,
            HttpProxyClient.ProxyResult result,
            boolean traceEnabled,
            long proxyStartNanos) {
        if (traceEnabled) {
            gatewayContext.markPhase(TracePhase.PROXY.phaseName(), System.nanoTime() - proxyStartNanos);
        }
        gatewayContext.setUpstreamHostPort(hostPort);
        gatewayContext.setUpstreamCostMillis(result.upstreamCostMillis());
        gatewayContext.setUpstreamConnectFail(result.connectFail());
        gatewayContext.setUpstreamTimeout(result.timeout());
        gatewayContext.completeProxy(result);
    }

    private CompletableFuture<Attempt> retryOrFinish(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            RouteTarget target,
            String requestPath,
            ChosenUpstream firstChosen,
            Attempt first,
            boolean mayRetry) {
        if (!shouldRetry(mayRetry, first.result(), gatewayContext.getBodyPipe())) {
            // 补写错误包只应由「首枪确实失败」驱动：正常响应（200/4xx/5xx）已经完整写出，
            // 再补一个 502 会污染 keep-alive 连接，让客户端把它当成下一个请求的响应。
            if (mayRetry && isRetryableFailure(first.result())) {
                flushDeferredFailure(gatewayContext, first.result());
            }
            return CompletableFuture.completedFuture(first);
        }

        // 换台只在同一版本内换：跨版本重试会污染灰度比例的观测口径。
        ChosenUpstream next = upstreamSelector.select(
                route, target, gatewayContext, Set.of(UpstreamSelector.hostPortOf(firstChosen.instance())));
        if (next == null || next.circuitOpen() || next.baseUrl() == null) {
            if (isRetryableFailure(first.result())) {
                flushDeferredFailure(gatewayContext, first.result());
            }
            return CompletableFuture.completedFuture(first);
        }

        if (metricsRegistry != null) {
            metricsRegistry.recordRetryConnect();
        }
        log.info("连不上换台: from={}, to={}, routeId={}",
                UpstreamSelector.hostPortOf(firstChosen.instance()),
                UpstreamSelector.hostPortOf(next.instance()),
                route.getId());
        return forwardOnce(gatewayContext, route, requestPath, next, true);
    }

    private void flushDeferredFailure(GatewayRequestContext context, HttpProxyClient.ProxyResult result) {
        proxyClient.writeDeferredError(context.getChannelContext(), result);
        if (context.getBodyPipe().canReplay()) {
            context.getBodyPipe().abort();
        }
    }

    private CompletableFuture<Attempt> forwardOnce(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            String requestPath,
            ChosenUpstream chosen,
            boolean writeClientError) {
        String targetUrl = resolveAndLogTargetUrl(gatewayContext, route, requestPath, chosen);
        ServiceInstance instance = chosen.instance();
        if (loadBalancer != null && instance != null) {
            loadBalancer.onStart(instance);
        }

        // 熔断结果只报一次：长连接（SSE/WS）握手成功即报健康，不等待数小时后流结束。
        AtomicBoolean breakerReported = (circuitBreaker != null && instance != null) ? new AtomicBoolean() : null;
        Runnable established = buildEstablishedCallback(instance, breakerReported);

        return proxyClient
                .forwardAsync(
                        gatewayContext.getChannelContext(),
                        gatewayContext.getRequest(),
                        targetUrl,
                        gatewayContext.getBodyPipe(),
                        writeClientError,
                        buildProxyOptions(
                                route,
                                chosen.target(),
                                instance,
                                established,
                                gatewayContext::notifyStreamStarted,
                                gatewayContext.responseHeaderOps(),
                                gatewayContext))
                .whenComplete((result, err) -> completeAttemptHooks(instance, result, err, breakerReported))
                .thenApply(result -> {
                    gatewayContext.recordAttempt(UpstreamSelector.hostPortOf(instance), chosen.target(), result);
                    return new Attempt(result, instance);
                });
    }

    private String resolveAndLogTargetUrl(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            String requestPath,
            ChosenUpstream chosen) {
        String rewrittenUri = gatewayContext.rewrittenRequestUri();
        String targetUrl = rewrittenUri != null
                ? joinRewrittenUrl(chosen.baseUrl(), rewrittenUri)
                : joinUrl(
                        chosen.baseUrl(),
                        gatewayContext.getRequest().uri(),
                        requestPath,
                        route.getStripPrefix());
        gatewayContext.setTargetUrl(targetUrl);
        if (log.isDebugEnabled()) {
            log.debug("Gateway route matched: routeId={}, businessPrefix={}, version={}, targetUrl={}, lb={}",
                    route.getId(),
                    route.getBusinessPrefix(),
                    chosen.target() == null ? "static" : chosen.target().label(),
                    HttpProxyClient.redactTargetUrl(targetUrl),
                    loadBalancer == null ? "none" : loadBalancer.name());
        }
        return targetUrl;
    }

    private Runnable buildEstablishedCallback(ServiceInstance instance, AtomicBoolean breakerReported) {
        if (breakerReported == null) {
            return null;
        }
        return () -> {
            if (breakerReported.compareAndSet(false, true)) {
                circuitBreaker.onResult(instance, true);
            }
        };
    }

    private void completeAttemptHooks(
            ServiceInstance instance,
            HttpProxyClient.ProxyResult result,
            Throwable err,
            AtomicBoolean breakerReported) {
        if (loadBalancer != null && instance != null) {
            loadBalancer.onComplete(instance);
        }
        if (breakerReported != null && breakerReported.compareAndSet(false, true)) {
            if (err == null && result != null && result.admissionRejected()) {
                // 网关自身准入拒绝不是上游故障，也不作为上游健康证据。
                circuitBreaker.onAbandoned(instance);
            } else {
                circuitBreaker.onResult(instance, isUpstreamAlive(result, err));
            }
        }
    }

    private static RuntimeException rethrowUnchecked(Throwable err) {
        if (err instanceof CompletionException completionException) {
            return completionException;
        }
        if (err instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        if (err instanceof Error error) {
            throw error;
        }
        return new CompletionException(err);
    }

    private ProxyOptions buildProxyOptions(
            RouteConfig route,
            RouteTarget target,
            ServiceInstance instance,
            Runnable onEstablished,
            Runnable onStreamStarted,
            List<ResponseHeaderOp> responseHeaderOps,
            GatewayRequestContext requestContext) {
        ProxyOptions.StreamOwner streamOwner = resolveStreamOwner(route, target, instance);
        return new ProxyOptions(
                route.getRequestTimeoutMillis(),
                route.getStreamIdleTimeoutSeconds(),
                streamOwner,
                onEstablished,
                onStreamStarted,
                responseHeaderOps,
                null,
                requestContext);
    }

    /** 缓存不可变 StreamOwner（含 isolationKey），避免普通短连接请求每笔重复分配长连接登记元数据。 */
    private ProxyOptions.StreamOwner resolveStreamOwner(
            RouteConfig route, RouteTarget target, ServiceInstance instance) {
        int slot = mixHash(System.identityHashCode(route) * 31 + System.identityHashCode(instance))
                & STREAM_OWNER_CACHE_MASK;
        CachedStreamOwner cached = streamOwnerCache[slot];
        if (cached != null && cached.matches(route, target, instance)) {
            return cached.owner;
        }
        ProxyOptions.StreamOwner owner = createStreamOwner(route, target, instance);
        streamOwnerCache[slot] = CachedStreamOwner.of(route, target, instance, owner);
        return owner;
    }

    private static ProxyOptions.StreamOwner createStreamOwner(
            RouteConfig route, RouteTarget target, ServiceInstance instance) {
        RouteInstanceIsolationStore.Key isolationKey = null;
        if (instance != null && route.getResourceUid() != null && !route.getResourceUid().isBlank()
                && route.getId() != null && !route.getId().isBlank() && route.getGeneration() > 0) {
            String instanceId = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                    ? UpstreamSelector.hostPortOf(instance) : instance.getInstanceId();
            isolationKey = new RouteInstanceIsolationStore.Key(
                    route.getResourceUid(), route.getGeneration(), route.getId(),
                    target == null ? instance.getServiceName() : target.serviceName(),
                    instance.getGroup(), instanceId, instance.getHost(), instance.getPort());
        }
        return new ProxyOptions.StreamOwner(
                route.getResourceUid(), route.getId(), route.getGeneration(),
                target == null ? null : target.serviceName(),
                target == null ? null : target.group(),
                isolationKey);
    }

    /** 仅对连接失败且请求体可重放的场景换台重试；超时、5xx 或已发出字节的不重试。 */
    static boolean shouldRetry(boolean enabled, HttpProxyClient.ProxyResult result, InboundBodyPipe body) {
        if (!enabled || result == null || !result.deferredError() || !result.connectFail() || result.timeout()) {
            return false;
        }
        return body != null && body.canReplay();
    }

    /**
     * 这一枪是不是「真出了错、需要给客户端补一个错误响应」。
     *
     * <p>{@code writeClientError=false} 时错误回写被推到上层，所以这里的判断是唯一的闸门：
     * 只要有状态码就说明响应已经交给客户端（2xx/3xx/4xx/5xx 都是），不能再补第二个。
     * 只有拿不到任何状态码（连接失败、超时、上游中途断开）才算真失败。
     */
    static boolean isRetryableFailure(HttpProxyClient.ProxyResult result) {
        if (result == null) {
            return false;
        }
        if (result.connectFail() || result.timeout()) {
            return true;
        }
        // 0 表示还没有拿到任何上游状态码；其余任何状态码都说明响应已交给客户端。
        return result.statusCode() <= 0;
    }

    /** 2xx/4xx 视为上游存活；连接失败、超时、5xx 或异常视为失败。 */
    static boolean isUpstreamAlive(HttpProxyClient.ProxyResult result, Throwable err) {
        if (err != null || result == null) {
            return false;
        }
        return !result.connectFail() && !result.timeout() && result.statusCode() < 500;
    }

    static String joinRewrittenUrl(String baseUrl, String rewrittenUri) {
        int slot = mixHash(baseUrl.hashCode() * 31 + rewrittenUri.hashCode()) & REWRITTEN_URL_CACHE_MASK;
        RewrittenUrlEntry cached = REWRITTEN_URL_CACHE[slot];
        if (cached != null && cached.matches(baseUrl, rewrittenUri)) {
            return cached.targetUrl;
        }
        String joined = computeRewrittenUrl(baseUrl, rewrittenUri);
        if (rewrittenUri.length() <= MAX_CACHED_URI_LENGTH) {
            REWRITTEN_URL_CACHE[slot] = new RewrittenUrlEntry(baseUrl, rewrittenUri, joined);
        }
        return joined;
    }

    static String joinUrl(String baseUrl, String requestUri, String requestPath, String stripPrefix) {
        int slot = mixHash(joinedUrlHash(baseUrl, requestUri, requestPath, stripPrefix)) & JOINED_URL_CACHE_MASK;
        JoinedUrlEntry cached = JOINED_URL_CACHE[slot];
        if (cached != null && cached.matches(baseUrl, requestUri, requestPath, stripPrefix)) {
            return cached.targetUrl;
        }
        String joined = computeJoinedUrl(baseUrl, requestUri, requestPath, stripPrefix);
        if (requestUri.length() <= MAX_CACHED_URI_LENGTH && requestPath.length() <= MAX_CACHED_URI_LENGTH) {
            JOINED_URL_CACHE[slot] = new JoinedUrlEntry(baseUrl, requestUri, requestPath, stripPrefix, joined);
        }
        return joined;
    }

    private static String computeRewrittenUrl(String baseUrl, String rewrittenUri) {
        int baseLen = baseUrl.length();
        boolean trailingSlash = baseLen > 0 && baseUrl.charAt(baseLen - 1) == '/';
        int uriLen = rewrittenUri.length();
        boolean leadingSlash = uriLen > 0 && rewrittenUri.charAt(0) == '/';
        if (!trailingSlash && leadingSlash) {
            return baseUrl.concat(rewrittenUri);
        }
        int trimmedBaseLen = trailingSlash ? baseLen - 1 : baseLen;
        int totalLen = trimmedBaseLen + (leadingSlash ? 0 : 1) + uriLen;
        StringBuilder sb = new StringBuilder(totalLen);
        sb.append(baseUrl, 0, trimmedBaseLen);
        if (!leadingSlash) {
            sb.append('/');
        }
        sb.append(rewrittenUri);
        return sb.toString();
    }

    private static String computeJoinedUrl(
            String baseUrl, String requestUri, String requestPath, String stripPrefix) {
        int queryIndex = requestUri.indexOf('?');
        String pathSource = requestPath;
        int pathStart = 0;
        int pathLen = requestPath.length();
        if (stripPrefix != null && !stripPrefix.isEmpty()) {
            String normalizedStripPrefix = normalizeStripPrefixFast(stripPrefix);
            if (shouldStripPrefix(normalizedStripPrefix, requestPath)) {
                pathStart = normalizedStripPrefix.length();
                if (isBlankRange(requestPath, pathStart, pathLen)) {
                    pathSource = "/";
                    pathStart = 0;
                    pathLen = 1;
                }
            }
        }
        int baseLen = baseUrl.length();
        boolean trailingSlash = baseLen > 0 && baseUrl.charAt(baseLen - 1) == '/';
        int remainingPathLen = pathLen - pathStart;
        boolean leadingSlash = remainingPathLen > 0 && pathSource.charAt(pathStart) == '/';
        if (queryIndex < 0 && !trailingSlash && pathStart == 0 && leadingSlash) {
            return baseUrl.concat(pathSource);
        }
        int trimmedBaseLen = trailingSlash ? baseLen - 1 : baseLen;
        int queryLen = queryIndex >= 0 ? requestUri.length() - queryIndex : 0;
        int totalLen = trimmedBaseLen + (leadingSlash ? 0 : 1) + remainingPathLen + queryLen;
        StringBuilder sb = new StringBuilder(totalLen);
        sb.append(baseUrl, 0, trimmedBaseLen);
        if (!leadingSlash) {
            sb.append('/');
        }
        sb.append(pathSource, pathStart, pathLen);
        if (queryIndex >= 0) {
            sb.append(requestUri, queryIndex, requestUri.length());
        }
        return sb.toString();
    }

    /** 常见已归一化前缀（如 {@code /api}、{@code /}）零分配直返，其余委托 {@link RouteConfig#normalizePrefix}。 */
    private static String normalizeStripPrefixFast(String stripPrefix) {
        int len = stripPrefix.length();
        char first = stripPrefix.charAt(0);
        char last = stripPrefix.charAt(len - 1);
        if (first > ' ' && last > ' ' && first != '=' && (len == 1 || last != '/')) {
            return stripPrefix;
        }
        return RouteConfig.normalizePrefix(stripPrefix);
    }

    private static boolean isBlankRange(String value, int start, int end) {
        for (int i = start; i < end; i++) {
            if (!Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int joinedUrlHash(
            String baseUrl, String requestUri, String requestPath, String stripPrefix) {
        int h = baseUrl.hashCode();
        int uriHash = requestUri.hashCode();
        h = 31 * h + uriHash;
        h = 31 * h + (requestPath == requestUri ? uriHash : requestPath.hashCode());
        if (stripPrefix != null) {
            h = 31 * h + stripPrefix.hashCode();
        }
        return h;
    }

    private static int mixHash(int h) {
        return h ^ (h >>> 16);
    }

    private static boolean shouldStripPrefix(String stripPrefix, String requestPath) {
        if (stripPrefix == null || stripPrefix.isBlank()) {
            return false;
        }
        int prefixLen = stripPrefix.length();
        return requestPath.length() >= prefixLen
                && requestPath.startsWith(stripPrefix)
                && (requestPath.length() == prefixLen || requestPath.charAt(prefixLen) == '/');
    }

    private record Attempt(HttpProxyClient.ProxyResult result, ServiceInstance instance) {
    }

    private static final class JoinedUrlEntry {
        final String baseUrl;
        final String requestUri;
        final String requestPath;
        final String stripPrefix;
        final String targetUrl;

        JoinedUrlEntry(
                String baseUrl,
                String requestUri,
                String requestPath,
                String stripPrefix,
                String targetUrl) {
            this.baseUrl = baseUrl;
            this.requestUri = requestUri;
            this.requestPath = requestPath;
            this.stripPrefix = stripPrefix;
            this.targetUrl = targetUrl;
        }

        boolean matches(String candidateBase, String candidateUri, String candidatePath, String candidateStrip) {
            return (baseUrl == candidateBase || baseUrl.equals(candidateBase))
                    && (requestUri == candidateUri || requestUri.equals(candidateUri))
                    && (requestPath == candidatePath || requestPath.equals(candidatePath))
                    && (stripPrefix == candidateStrip || Objects.equals(stripPrefix, candidateStrip));
        }
    }

    private static final class RewrittenUrlEntry {
        final String baseUrl;
        final String rewrittenUri;
        final String targetUrl;

        RewrittenUrlEntry(String baseUrl, String rewrittenUri, String targetUrl) {
            this.baseUrl = baseUrl;
            this.rewrittenUri = rewrittenUri;
            this.targetUrl = targetUrl;
        }

        boolean matches(String candidateBase, String candidateUri) {
            return (baseUrl == candidateBase || baseUrl.equals(candidateBase))
                    && (rewrittenUri == candidateUri || rewrittenUri.equals(candidateUri));
        }
    }

    private static final class CachedStreamOwner {
        final RouteConfig route;
        final RouteTarget target;
        final ServiceInstance instance;
        final String routeUid;
        final String routeId;
        final long generation;
        final String host;
        final int port;
        final String instanceId;
        final String group;
        final String serviceName;
        final ProxyOptions.StreamOwner owner;

        private CachedStreamOwner(
                RouteConfig route,
                RouteTarget target,
                ServiceInstance instance,
                String routeUid,
                String routeId,
                long generation,
                String host,
                int port,
                String instanceId,
                String group,
                String serviceName,
                ProxyOptions.StreamOwner owner) {
            this.route = route;
            this.target = target;
            this.instance = instance;
            this.routeUid = routeUid;
            this.routeId = routeId;
            this.generation = generation;
            this.host = host;
            this.port = port;
            this.instanceId = instanceId;
            this.group = group;
            this.serviceName = serviceName;
            this.owner = owner;
        }

        static CachedStreamOwner of(
                RouteConfig route, RouteTarget target, ServiceInstance instance, ProxyOptions.StreamOwner owner) {
            return new CachedStreamOwner(
                    route,
                    target,
                    instance,
                    route.getResourceUid(),
                    route.getId(),
                    route.getGeneration(),
                    instance == null ? null : instance.getHost(),
                    instance == null ? -1 : instance.getPort(),
                    instance == null ? null : instance.getInstanceId(),
                    instance == null ? null : instance.getGroup(),
                    instance == null ? null : instance.getServiceName(),
                    owner);
        }

        boolean matches(RouteConfig candidateRoute, RouteTarget candidateTarget, ServiceInstance candidateInstance) {
            if (route != candidateRoute || target != candidateTarget || instance != candidateInstance) {
                return false;
            }
            if (generation != candidateRoute.getGeneration()
                    || !Objects.equals(routeUid, candidateRoute.getResourceUid())
                    || !Objects.equals(routeId, candidateRoute.getId())) {
                return false;
            }
            if (candidateInstance == null) {
                return true;
            }
            return port == candidateInstance.getPort()
                    && Objects.equals(host, candidateInstance.getHost())
                    && Objects.equals(instanceId, candidateInstance.getInstanceId())
                    && Objects.equals(group, candidateInstance.getGroup())
                    && Objects.equals(serviceName, candidateInstance.getServiceName());
        }
    }
}
