package com.rover.gateway.core.route;

import java.util.function.Function;

/**
 * 多维路由匹配请求：封装路径、HTTP 方法、Host 与惰性请求头/查询参数查找函数。
 *
 * <p>使用 {@link Function} 按需读取请求头与 query 参数，避免在无条件路由的热路径上提前解析或拷贝全量头/查询表。
 */
public record RouteMatchRequest(
        String path,
        String method,
        String host,
        Function<String, String> headerLookup,
        Function<String, String> queryLookup) {

    /** 构造仅包含请求路径的轻量匹配请求（兼容旧版 {@code RouteMatcher.match(String)}）。 */
    public static RouteMatchRequest ofPath(String path) {
        return new RouteMatchRequest(path, null, null, null, null);
    }
}
