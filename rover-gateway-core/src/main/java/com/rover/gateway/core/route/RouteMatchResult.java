package com.rover.gateway.core.route;

import java.util.Map;

/**
 * 路由匹配结果：包含命中的路由配置与提取出的路径参数（{@code :param} / {@code *wildcard}）。
 *
 * <p>无路径参数捕获时复用 {@link Map#of()}，热路径零分配。
 */
public record RouteMatchResult(RouteConfig route, Map<String, String> pathParams) {

    public RouteMatchResult {
        pathParams = pathParams == null || pathParams.isEmpty() ? Map.of() : Map.copyOf(pathParams);
    }

    /** 构造无路径参数的匹配结果（零分配复用空 Map）。 */
    public static RouteMatchResult of(RouteConfig route) {
        return new RouteMatchResult(route, Map.of());
    }
}
