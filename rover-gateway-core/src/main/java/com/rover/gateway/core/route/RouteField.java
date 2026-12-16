package com.rover.gateway.core.route;

/** 路由管理 API 与 overlay 文件共享的字段名。 */
public enum RouteField {

    ID("id"),
    BUSINESS_PREFIX("businessPrefix"),
    HOSTS("hosts"),
    METHODS("methods"),
    PRIORITY("priority"),
    CONDITIONS("conditions"),
    TARGET_URL("targetUrl"),
    TARGET_URLS("targetUrls"),
    TARGETS("targets"),
    STICKY_HEADER("stickyHeader"),
    STRIP_PREFIX("stripPrefix"),
    REQUEST_TIMEOUT_MILLIS("requestTimeoutMillis"),
    STREAM_IDLE_TIMEOUT_SECONDS("streamIdleTimeoutSeconds"),
    PLUGIN_CONFIG_ID("pluginConfigId"),
    PLUGINS("plugins"),

    /** targets 数组内单个元素的字段名。 */
    TARGET_SERVICE_NAME("serviceName"),
    TARGET_GROUP("group"),
    TARGET_WEIGHT("weight"),

    /** conditions 数组内单个元素的字段名。 */
    CONDITION_SOURCE("source"),
    CONDITION_NAME("name"),
    CONDITION_OPERATOR("operator"),
    CONDITION_VALUE("value"),
    CONDITION_VALUES("values");

    private final String jsonName;

    RouteField(String jsonName) {
        this.jsonName = jsonName;
    }

    public String jsonName() {
        return jsonName;
    }
}
