package com.rover.gateway.core.route;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * Author: Daylight
 * Created: 2026-08-08 14:22:00
 * Description: Gateway 路由规则：静态上游 targetUrl/targetUrls，动态上游 targets（同服务多版本 + 权重）
 */
@Data
public class RouteConfig {

    /** 路由唯一标识，管理口删除时可按 id 匹配 */
    private String id;

    /** Gateway 生成并持久化，管理 API 的写入载荷不能自行指定。 */
    private String resourceUid;

    private long generation;

    /** 网关入口路径模式：支持传统前缀(/api/order)、精确(=/api/health)、参数(/api/users/:id)与通配(/static/*filepath)。 */
    private String businessPrefix;

    /** 可选：匹配的 Host 列表（精确 api.example.com 或通配 *.example.com，大小写不敏感）；为空表示匹配任意 Host。 */
    private List<String> hosts = new ArrayList<>();

    /** 可选：匹配的 HTTP 方法列表（GET/POST/PUT/DELETE/PATCH/HEAD/OPTIONS 等，大小写不敏感）；为空表示匹配所有方法。 */
    private List<String> methods = new ArrayList<>();

    /** 可选：显式路由优先级，值越大越优先；null 表示默认优先级 0。 */
    private Integer priority;

    /** 可选：请求头/查询参数匹配条件列表（全部满足才命中，语义对标 APISIX vars）。 */
    private List<RouteCondition> conditions = new ArrayList<>();

    /** 静态单上游（兼容旧配置），可与 targetUrls 一起用 */
    private String targetUrl;

    /** 静态多上游，元素支持 http://host:port 或 http://host:port|weight。 */
    private List<String> targetUrls = new ArrayList<>();

    /**
     * 动态上游的版本目标列表；与静态地址互斥。
     *
     * 列表顺序参与分流计算：权重区间按此顺序首尾相接，因此放量时把权重从靠前的版本
     * 挪给紧邻的靠后版本，只增不减（见 {@link WeightedTargetRouter}）。
     */
    private List<RouteTarget> targets = new ArrayList<>();

    /** 灰度粘性键所在的请求头；为空表示直接用客户端 IP 兜底。 */
    private String stickyHeader;

    /** 转发前去前缀规则，如 /api/user 会被剥掉再拼到后端 */
    private String stripPrefix;

    /** 本路由的上游请求超时（毫秒，WebSocket 为握手超时）；null 表示沿用全局默认。 */
    private Integer requestTimeoutMillis;

    /**
     * 本路由 SSE / WebSocket 无数据期间的超时（秒）；null 沿用全局默认，0 表示这条路由不限制。
     * 普通 API、AI 流式输出（token 间隔长）、行情推送（几秒一条）需要的值差别很大，所以支持按路由覆盖。
     */
    private Integer streamIdleTimeoutSeconds;

    /** 可选：引用的可复用命名插件组合 ID（与本路由内联 plugins 合并时以内联配置优先）。 */
    private String pluginConfigId;

    /** 路由级插件编排配置：key 为插件名，value 为该插件参数表；为空表示未启用任何路由插件。 */
    private Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();

    /** 请求超时上限：一小时，避免写出会让连接长期悬挂的值。 */
    public static final int MAX_REQUEST_TIMEOUT_MILLIS = 3_600_000;

    /** 流空闲超时上限：一天。 */
    public static final int MAX_STREAM_IDLE_TIMEOUT_SECONDS = 86_400;

    /** 除根路径外去掉尾斜杠，避免 /api 和 /api/ 当成两条规则；保留可选的前导精确标记 '='。 */
    public static String normalizePrefix(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        boolean exact = normalized.charAt(0) == RoutePathPattern.EXACT_MARKER;
        String path = exact ? normalized.substring(1).trim() : normalized;
        if (path.isEmpty()) {
            return exact ? String.valueOf(RoutePathPattern.EXACT_MARKER) : null;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return exact ? RoutePathPattern.EXACT_MARKER + path : path;
    }
}
