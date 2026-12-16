package com.rover.gateway.core.filter;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteMatchRequest;
import com.rover.gateway.core.route.RouteMatchResult;
import com.rover.gateway.core.route.RouteMatcher;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 流水线第 1 段：路由匹配前置过滤器。
 *
 * <p>位于日志与指标过滤器之后、限流与外部业务插件之前：
 * <ul>
 *   <li>命中路由后立即把 {@link RouteConfig} 挂载到请求上下文，后续限流、鉴权和用户插件都能感知当前路由；</li>
 *   <li>未命中时直接短路返回 404（{@code ROUTE_UNMATCHED}），避免无效请求消耗限流配额与插件开销。</li>
 * </ul>
 */
public class RouteMatchFilter implements Filter {

    /** 紧跟 AccessLog(MIN+100)、Metrics(MIN+200) 之后，先于 RateLimit(MIN+300) 与业务插件。 */
    public static final int ORDER = Integer.MIN_VALUE + 250;

    private final RouteMatcher routeMatcher;

    public RouteMatchFilter(RouteMatcher routeMatcher) {
        this.routeMatcher = routeMatcher;
    }

    @Override
    public String getName() {
        return "route-match";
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

        String requestPath = gatewayContext.getRequestPath();
        RouteMatchRequest matchRequest = new RouteMatchRequest(
                requestPath,
                gatewayContext.requestMethod(),
                gatewayContext.requestHeader(HttpHeaderNames.HOST.toString()),
                gatewayContext::requestHeader,
                gatewayContext::queryParam);
        long routeStartNanos = System.nanoTime();
        RouteMatchResult matchResult = routeMatcher.match(matchRequest);
        gatewayContext.markPhase(TracePhase.ROUTE.phaseName(), System.nanoTime() - routeStartNanos);

        if (matchResult == null) {
            gatewayContext.writeText(
                    HttpResponseStatus.NOT_FOUND, "No route matched: " + requestPath, "ROUTE_UNMATCHED");
            return CompletableFuture.completedFuture(null);
        }

        // 路由一旦命中立即挂到上下文，确保后续限流、熔断与无上游拒绝都能准确归因到 routeId。
        gatewayContext.setRoute(matchResult.route());
        Map<String, String> pathParams = matchResult.pathParams();
        if (!pathParams.isEmpty()) {
            gatewayContext.setPathParams(pathParams);
            gatewayContext.setAttribute(GatewayContextKeys.PATH_PARAMS, pathParams);
        }
        return chain.doFilter(context);
    }
}
