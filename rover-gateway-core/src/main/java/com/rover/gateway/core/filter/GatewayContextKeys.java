package com.rover.gateway.core.filter;

/** GatewayRequestContext attributes 使用的标准键。 */
public final class GatewayContextKeys {

    private GatewayContextKeys() {
    }

    public static final String TRACE_ID = "traceId";

    /** 路由匹配提取出的路径参数（:param / *wildcard），仅在非空时写入 attributes。 */
    public static final String PATH_PARAMS = "rover.route.pathParams";
}
