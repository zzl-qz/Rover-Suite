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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * 流水线第 4 段（终端过滤器）：将请求流式转发到已选定上游，支持连不上换台重试并提交最终观测结果。
 */
@Slf4j
public class ProxyForwardFilter implements Filter {

    public static final int ORDER = Integer.MAX_VALUE;

    private final HttpProxyClient proxyClient;
    private final UpstreamSelector upstreamSelector;
    private final LoadBalancer loadBalancer;
    private final MetricsRegistry metricsRegistry;
    private final InstanceCircuitBreaker circuitBreaker;
    private final RetrySettings retry;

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

        long proxyStartNanos = System.nanoTime();
        return forwardOnce(gatewayContext, route, requestPath, chosen, !mayRetry)
                .thenCompose(first -> retryOrFinish(gatewayContext, route, target, requestPath, chosen, first, mayRetry))
                .thenApply(attempt -> {
                    gatewayContext.markPhase(TracePhase.PROXY.phaseName(), System.nanoTime() - proxyStartNanos);
                    gatewayContext.setUpstreamHostPort(UpstreamSelector.hostPortOf(attempt.instance()));
                    gatewayContext.setUpstreamCostMillis(attempt.result().upstreamCostMillis());
                    gatewayContext.setUpstreamConnectFail(attempt.result().connectFail());
                    gatewayContext.setUpstreamTimeout(attempt.result().timeout());
                    gatewayContext.completeProxy(attempt.result());
                    return null;
                });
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
        String rewrittenUri = gatewayContext.rewrittenRequestUri();
        String targetUrl = rewrittenUri != null
                ? joinRewrittenUrl(chosen.baseUrl(), rewrittenUri)
                : joinUrl(
                        chosen.baseUrl(),
                        gatewayContext.getRequest().uri(),
                        requestPath,
                        route.getStripPrefix());
        gatewayContext.setTargetUrl(targetUrl);
        log.debug("Gateway route matched: routeId={}, businessPrefix={}, version={}, targetUrl={}, lb={}",
                route.getId(),
                route.getBusinessPrefix(),
                chosen.target() == null ? "static" : chosen.target().label(),
                HttpProxyClient.redactTargetUrl(targetUrl),
                loadBalancer == null ? "none" : loadBalancer.name());

        ServiceInstance instance = chosen.instance();
        if (loadBalancer != null && instance != null) {
            loadBalancer.onStart(instance);
        }

        // 熔断结果只报一次：长连接（SSE/WS）握手成功即报健康，不等待数小时后流结束。
        AtomicBoolean breakerReported = new AtomicBoolean();
        Runnable established = () -> {
            if (circuitBreaker != null && instance != null && breakerReported.compareAndSet(false, true)) {
                circuitBreaker.onResult(instance, true);
            }
        };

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
                .whenComplete((result, err) -> {
                    if (loadBalancer != null && instance != null) {
                        loadBalancer.onComplete(instance);
                    }
                    if (circuitBreaker != null && instance != null && breakerReported.compareAndSet(false, true)) {
                        if (err == null && result != null && result.admissionRejected()) {
                            // 网关自身准入拒绝不是上游故障，也不作为上游健康证据。
                            circuitBreaker.onAbandoned(instance);
                        } else {
                            circuitBreaker.onResult(instance, isUpstreamAlive(result, err));
                        }
                    }
                })
                .thenApply(result -> {
                    gatewayContext.recordAttempt(UpstreamSelector.hostPortOf(instance), chosen.target(), result);
                    return new Attempt(result, instance);
                });
    }

    private static ProxyOptions buildProxyOptions(
            RouteConfig route,
            RouteTarget target,
            ServiceInstance instance,
            Runnable onEstablished,
            Runnable onStreamStarted,
            List<ResponseHeaderOp> responseHeaderOps,
            GatewayRequestContext requestContext) {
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
        return new ProxyOptions(
                route.getRequestTimeoutMillis(),
                route.getStreamIdleTimeoutSeconds(),
                new ProxyOptions.StreamOwner(
                        route.getResourceUid(), route.getId(), route.getGeneration(),
                        target == null ? null : target.serviceName(),
                        target == null ? null : target.group(),
                        isolationKey),
                onEstablished,
                onStreamStarted,
                responseHeaderOps,
                null,
                requestContext);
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
        String trimmedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String normalizedUri = rewrittenUri.startsWith("/") ? rewrittenUri : "/" + rewrittenUri;
        return trimmedBase + normalizedUri;
    }

    static String joinUrl(String baseUrl, String requestUri, String requestPath, String stripPrefix) {
        String query = extractQuery(requestUri);
        String forwardPath = requestPath;
        String normalizedStripPrefix = RouteConfig.normalizePrefix(stripPrefix);
        if (shouldStripPrefix(normalizedStripPrefix, requestPath)) {
            forwardPath = requestPath.substring(normalizedStripPrefix.length());
            if (forwardPath.isBlank()) {
                forwardPath = "/";
            }
        }
        String trimmedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String normalizedPath = forwardPath.startsWith("/") ? forwardPath : "/" + forwardPath;
        return trimmedBase + normalizedPath + query;
    }

    private static boolean shouldStripPrefix(String stripPrefix, String requestPath) {
        if (stripPrefix == null || stripPrefix.isBlank()) {
            return false;
        }
        return requestPath.equals(stripPrefix) || requestPath.startsWith(stripPrefix + "/");
    }

    private static String extractQuery(String requestUri) {
        int queryIndex = requestUri.indexOf('?');
        return queryIndex < 0 ? "" : requestUri.substring(queryIndex);
    }

    private record Attempt(HttpProxyClient.ProxyResult result, ServiceInstance instance) {
    }
}
