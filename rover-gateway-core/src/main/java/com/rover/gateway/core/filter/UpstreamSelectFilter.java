package com.rover.gateway.core.filter;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.metrics.MetricsRegistry;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;

/**
 * 流水线第 3 段：上游选择过滤器（灰度选版本 → 服务发现 → 路由级隔离 → 熔断过滤 → 负载均衡）。
 *
 * <p>执行时机位于所有治理/业务插件之后、真实代理转发之前：
 * 选中实例写入上下文供 {@link ProxyForwardFilter} 转发；全部熔断或无可用上游时直接回 503 并归因指标。
 */
@Slf4j
public class UpstreamSelectFilter implements Filter {

    public static final int ORDER = Integer.MAX_VALUE - 100;

    private final UpstreamSelector upstreamSelector;
    private final MetricsRegistry metricsRegistry;

    public UpstreamSelectFilter(UpstreamSelector upstreamSelector, MetricsRegistry metricsRegistry) {
        this.upstreamSelector = upstreamSelector;
        this.metricsRegistry = metricsRegistry;
    }

    @Override
    public String getName() {
        return "upstream-select";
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

        // 记录前置治理/业务 Filter 链耗时（扣除已标记的 receive/route 阶段）；trace 关闭时跳过 nanoTime。
        if (gatewayContext.isTraceEnabled()) {
            long filterCostNanos = System.nanoTime() - gatewayContext.getStartNanos() - gatewayContext.phaseCostSumNanos();
            gatewayContext.markPhase(TracePhase.FILTER.phaseName(), Math.max(0L, filterCostNanos));
        }

        RouteConfig route = gatewayContext.getRoute();
        if (route == null) {
            gatewayContext.writeText(
                    HttpResponseStatus.NOT_FOUND,
                    "No route matched: " + gatewayContext.getRequestPath(),
                    "ROUTE_UNMATCHED");
            return CompletableFuture.completedFuture(null);
        }

        RouteTarget target = upstreamSelector.resolveTarget(route, gatewayContext);
        gatewayContext.setRouteTarget(target);

        ChosenUpstream chosen = upstreamSelector.select(route, target, gatewayContext, Set.of());
        if (chosen != null && chosen.circuitOpen()) {
            rejectUnavailable(gatewayContext, route, target,
                    HttpConstants.REJECT_CIRCUIT_OPEN,
                    "All upstreams circuit-open",
                    "Circuit open for route: " + route.getId());
            return CompletableFuture.completedFuture(null);
        }
        if (chosen == null || chosen.baseUrl() == null) {
            rejectUnavailable(gatewayContext, route, target,
                    HttpConstants.REJECT_NO_UPSTREAM,
                    "No available upstream",
                    "No available upstream for route: " + route.getId());
            return CompletableFuture.completedFuture(null);
        }

        gatewayContext.setChosenUpstream(chosen);
        return chain.doFilter(context);
    }

    private void rejectUnavailable(
            GatewayRequestContext context,
            RouteConfig route,
            RouteTarget target,
            String reason,
            String logPrefix,
            String responseBody) {
        if (metricsRegistry != null) {
            metricsRegistry.recordReject(reason, route.getId(), UpstreamSelector.groupOf(target));
        }
        log.warn("{}, routeId={}, path={}, reason={}", logPrefix, route.getId(), context.getRequestPath(), reason);
        context.writeText(HttpResponseStatus.SERVICE_UNAVAILABLE, responseBody, reason);
    }
}
