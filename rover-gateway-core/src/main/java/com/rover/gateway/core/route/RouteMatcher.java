package com.rover.gateway.core.route;

import com.rover.common.spi.filter.RequestContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Author: Daylight
 * Created: 2026-08-08 13:06:00
 * Description: 路由表匹配引擎：基于压缩段基数树（{@link RadixRouteTree}）实现 O(段深度) 多维路由匹配
 */
public class RouteMatcher {

    /** 当前生效的路由列表（按优先级与路径长度降序排列，供管理口展示）。 */
    private final List<RouteConfig> routes;
    private final Map<String, RouteConfig> routesByUid;
    private final RadixRouteTree radixTree;

    /** 空路由表构造。 */
    public RouteMatcher() {
        this(List.of());
    }

    /** 构建基于压缩基数树的路由匹配器。 */
    public RouteMatcher(List<RouteConfig> routes) {
        List<RouteConfig> source = routes == null ? List.of() : routes;
        this.routes = new ArrayList<>(source);
        // 保留按显式 priority 与路径长度降序排列，便于管理口阅读
        this.routes.sort(Comparator.comparingInt(RouteMatcher::routePriority)
                .thenComparingInt(RouteMatcher::pathLength)
                .reversed());
        Map<String, RouteConfig> byUid = new HashMap<>();
        for (RouteConfig route : source) {
            if (route != null && route.getResourceUid() != null) {
                byUid.put(route.getResourceUid(), route);
            }
        }
        this.routesByUid = Map.copyOf(byUid);
        this.radixTree = RadixRouteTree.build(source);
    }

    /**
     * 根据请求路径匹配路由（兼容旧版纯路径调用：仅命中未限制 Host/Method/Condition 的路由）。
     *
     * @param path 请求路径（不含 query）
     * @return 命中的路由；无匹配时 null
     */
    public RouteConfig match(String path) {
        RouteMatchResult result = radixTree.match(path, null, null);
        return result == null ? null : result.route();
    }

    /**
     * 按路径、HTTP 方法、Host 与请求头/查询参数条件进行完整多维路由匹配。
     *
     * @param request 多维路由匹配请求
     * @return 命中的路由与路径参数；无匹配时 null
     */
    public RouteMatchResult match(RouteMatchRequest request) {
        return radixTree.match(request);
    }

    /**
     * 热路径零闭包多维匹配：直接消费 {@link RequestContext}，按需惰性读取 Host、Header 与 Query。
     *
     * @param path    请求路径（不含 query）
     * @param method  HTTP 方法名
     * @param context 请求上下文（可为 null）
     * @return 命中的路由与路径参数；无匹配时 null
     */
    public RouteMatchResult match(String path, String method, RequestContext context) {
        return radixTree.match(path, method, context);
    }

    /** @return 当前路由表中是否存在任何带 Host 维度限制的路由 */
    public boolean hasHostRestriction() {
        return radixTree.hasHostRestriction();
    }

    /** 返回当前路由表只读副本，供管理口展示。 */
    public List<RouteConfig> listRoutes() {
        return List.copyOf(routes);
    }

    /** 按持久身份查询路由，长连接建立时据此核对当前路由。 */
    public RouteConfig findByUid(String uid) {
        return routesByUid.get(uid);
    }

    private static int routePriority(RouteConfig route) {
        if (route == null || route.getPriority() == null) {
            return 0;
        }
        return route.getPriority();
    }

    private static int pathLength(RouteConfig route) {
        if (route == null || route.getBusinessPrefix() == null) {
            return 0;
        }
        return route.getBusinessPrefix().length();
    }
}
