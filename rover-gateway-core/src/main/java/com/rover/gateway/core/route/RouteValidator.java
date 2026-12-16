package com.rover.gateway.core.route;

import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Author: Daylight
 * Created: 2026-08-09 16:02:00
 * Description: 路由清洗与校验器：normalizeAndValidate 一次完成过滤 null、拷贝裁剪与字段校验，返回可生效的路由副本
 */
public class RouteValidator {

    /** 路由允许声明的标准 HTTP 方法集合（大写）。 */
    public static final Set<String> SUPPORTED_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE", "CONNECT");

    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("[A-Za-z0-9-]+");
    private static final Pattern HOST_PATTERN = Pattern.compile(
            "[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*");
    private static final Pattern IPV6_HOST_PATTERN = Pattern.compile("\\[[0-9a-f:]+\\]");

    /** 当前发现模式，决定静态/动态两种路由的校验规则。 */
    private final DiscoveryType discoveryType;

    /** 出站实现（netty / jdk）；为空时回退按当前系统属性判断（用于独立单测）。 */
    private final String proxyOutbound;

    public RouteValidator(DiscoveryType discoveryType) {
        this(discoveryType, null);
    }

    public RouteValidator(DiscoveryType discoveryType, String proxyOutbound) {
        this.discoveryType = discoveryType;
        this.proxyOutbound = proxyOutbound;
    }

    /** 清洗并校验路由列表，过滤 null，返回可直接生效的路由副本。 */
    public List<RouteConfig> normalizeAndValidate(List<RouteConfig> routes) {
        if (routes == null) {
            return List.of();
        }
        List<RouteConfig> normalized = new ArrayList<>(routes.size());
        Set<String> signatures = new HashSet<>();
        Set<String> ids = new HashSet<>();
        for (RouteConfig route : routes) {
            if (route == null) {
                continue;
            }
            validateRawPlugins(route);
            validateRawMatchDimensions(route);
            RouteConfig copy = copyRoute(route);
            if (copy.getId() != null && !ids.add(copy.getId())) {
                throw new IllegalArgumentException("路由 id 重复: " + copy.getId());
            }
            validateRoute(copy, signatures);
            normalized.add(copy);
        }
        return normalized;
    }

    /** 校验单条路由：路径模式、多维匹配字段、唯一性、静态/动态必填字段。 */
    private void validateRoute(RouteConfig route, Set<String> signatures) {
        RoutePathPattern.parse(route.getBusinessPrefix());
        validateHosts(route.getHosts(), route.getBusinessPrefix());
        validateMethods(route.getMethods(), route.getBusinessPrefix());
        validateConditions(route.getConditions(), route.getBusinessPrefix());
        if (!signatures.add(routeSignature(route))) {
            throw new IllegalArgumentException("businessPrefix 重复: " + route.getBusinessPrefix());
        }
        boolean staticUpstream = StaticUpstreamCluster.hasRawTargets(route);
        boolean versionedTargets = route.getTargets() != null && !route.getTargets().isEmpty();
        if (staticUpstream && versionedTargets) {
            throw new IllegalArgumentException(
                    "一条路由不能同时写 targets 和 targetUrl/targetUrls: " + route.getBusinessPrefix());
        }
        if (staticUpstream) {
            validateStaticUpstream(route);
        } else if (discoveryType.usesServiceDiscovery()) {
            validateTargets(route);
        } else {
            throw new IllegalArgumentException(
                    "static 模式需要 targetUrl 或 targetUrls: " + route.getBusinessPrefix());
        }
        if (route.getStripPrefix() != null && !route.getStripPrefix().isBlank()) {
            if (!route.getStripPrefix().startsWith("/")) {
                throw new IllegalArgumentException("stripPrefix 必须以 / 开头");
            }
        }
        validateStickyHeader(route);
        validateTimeouts(route);
    }

    /** 在 copyRoute 裁剪空白元素前校验原始多维字段，避免把 null 或空串静默吞掉。 */
    private void validateRawMatchDimensions(RouteConfig route) {
        String label = route.getId() != null && !route.getId().isBlank()
                ? route.getId()
                : String.valueOf(route.getBusinessPrefix());
        validateHosts(route.getHosts(), label);
        validateMethods(route.getMethods(), label);
        validateConditions(route.getConditions(), label);
    }

    /** 校验 hosts：支持精确域名/IP 与泛域名 *.example.com（不含端口与路径）。 */
    public static void validateHosts(List<String> hosts, String routeLabel) {
        if (hosts == null || hosts.isEmpty()) {
            return;
        }
        for (String raw : hosts) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 hosts 不能包含空元素");
            }
            String host = raw.trim().toLowerCase(Locale.ROOT);
            if (host.startsWith("*.")) {
                String suffix = host.substring(2);
                if (suffix.isEmpty() || !HOST_PATTERN.matcher(suffix).matches()) {
                    throw new IllegalArgumentException(
                            "路由 '" + routeLabel + "' 的通配 Host 非法: " + raw);
                }
            } else if (!HOST_PATTERN.matcher(host).matches() && !IPV6_HOST_PATTERN.matcher(host).matches()) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 Host 非法: " + raw);
            }
        }
    }

    /** 校验 methods：每项必须为标准 HTTP 方法（忽略大小写）。 */
    public static void validateMethods(List<String> methods, String routeLabel) {
        if (methods == null || methods.isEmpty()) {
            return;
        }
        for (String raw : methods) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 methods 不能包含空元素");
            }
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_METHODS.contains(upper)) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的 HTTP 方法不支持: " + raw);
            }
        }
    }

    /** 校验 conditions：source/name/operator 合法，且 ~= 正则在校验阶段预编译以拦截非法表达式。 */
    public static void validateConditions(List<RouteCondition> conditions, String routeLabel) {
        if (conditions == null || conditions.isEmpty()) {
            return;
        }
        for (RouteCondition condition : conditions) {
            if (condition == null) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 conditions 不能包含空元素");
            }
            String source = condition.source();
            if (!RouteCondition.SOURCE_HEADER.equals(source) && !RouteCondition.SOURCE_QUERY.equals(source)) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的 condition.source 仅支持 header/query: " + source);
            }
            String name = condition.name();
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 condition.name 不能为空");
            }
            if (RouteCondition.SOURCE_HEADER.equals(source) && !HEADER_NAME_PATTERN.matcher(name).matches()) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的 condition.name 不是合法请求头名: " + name);
            }
            validateConditionOperator(condition, routeLabel);
        }
    }

    private static void validateConditionOperator(RouteCondition condition, String routeLabel) {
        String op = condition.operator();
        if (RouteCondition.OP_EQUALS.equals(op) || RouteCondition.OP_NOT_EQUALS.equals(op)) {
            if (condition.value() == null) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的条件 '" + condition.name() + " " + op + "' 缺少 value");
            }
            return;
        }
        if (RouteCondition.OP_REGEX.equals(op)) {
            if (condition.value() == null || condition.value().isBlank()) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的正则条件 '" + condition.name() + "' 缺少 value");
            }
            try {
                Pattern.compile(condition.value());
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的条件 '" + condition.name()
                                + "' 正则表达式非法: " + ex.getDescription(),
                        ex);
            }
            return;
        }
        if (RouteCondition.OP_IN.equals(op)) {
            List<String> values = condition.values();
            if (values == null || values.isEmpty()) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel + "' 的 in 条件 '" + condition.name() + "' 必须提供非空 values");
            }
            for (String item : values) {
                if (item == null) {
                    throw new IllegalArgumentException(
                            "路由 '" + routeLabel + "' 的 in 条件 '" + condition.name() + "' 的 values 不能包含 null");
                }
            }
            return;
        }
        if (RouteCondition.OP_EXISTS.equals(op)) {
            return;
        }
        throw new IllegalArgumentException(
                "路由 '" + routeLabel + "' 的 condition.operator 不支持: " + op);
    }

    /**
     * 计算路由的规范唯一性签名：同路径只要 hosts / methods / conditions 组合不同即视为独立路由，
     * 完全一致的匹配签名仍然判定为重复路由。
     */
    public static String routeSignature(RouteConfig route) {
        return routeSignature(
                route.getBusinessPrefix(),
                route.getHosts(),
                route.getMethods(),
                route.getConditions());
    }

    /** 基于路径模式与多维匹配条件构造规范签名。 */
    public static String routeSignature(
            String businessPrefix,
            List<String> hosts,
            List<String> methods,
            List<RouteCondition> conditions) {
        String normalizedPath = RouteConfig.normalizePrefix(businessPrefix);
        StringBuilder sig = new StringBuilder();
        sig.append("path=").append(normalizedPath == null ? "" : normalizedPath);

        TreeSet<String> sortedHosts = new TreeSet<>();
        if (hosts != null) {
            for (String host : hosts) {
                if (host != null && !host.isBlank()) {
                    sortedHosts.add(host.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        sig.append("|hosts=").append(String.join(",", sortedHosts));

        TreeSet<String> sortedMethods = new TreeSet<>();
        if (methods != null) {
            for (String method : methods) {
                if (method != null && !method.isBlank()) {
                    sortedMethods.add(method.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        sig.append("|methods=").append(String.join(",", sortedMethods));

        TreeSet<String> sortedConditions = new TreeSet<>();
        if (conditions != null) {
            for (RouteCondition cond : conditions) {
                if (cond == null) {
                    continue;
                }
                StringBuilder c = new StringBuilder();
                String condName = RouteCondition.SOURCE_HEADER.equals(cond.source()) && cond.name() != null
                        ? cond.name().toLowerCase(Locale.ROOT)
                        : String.valueOf(cond.name());
                c.append(cond.source()).append(':').append(condName).append(':').append(cond.operator());
                if (cond.value() != null) {
                    c.append('=').append(cond.value());
                }
                if (cond.values() != null && !cond.values().isEmpty()) {
                    TreeSet<String> vals = new TreeSet<>();
                    for (String val : cond.values()) {
                        if (val != null) {
                            vals.add(val);
                        }
                    }
                    c.append('[').append(String.join(",", vals)).append(']');
                }
                sortedConditions.add(c.toString());
            }
        }
        sig.append("|conditions=").append(String.join(";", sortedConditions));
        return sig.toString();
    }

    /** 路由级 plugins 基本形态校验：插件名必须非空字符串，配置值必须为 Map 对象（允许 null 视为空配置）。 */
    @SuppressWarnings("rawtypes")
    private void validateRawPlugins(RouteConfig route) {
        Map rawPlugins = route.getPlugins();
        if (rawPlugins == null || rawPlugins.isEmpty()) {
            return;
        }
        String label = route.getId() != null && !route.getId().isBlank()
                ? route.getId()
                : String.valueOf(route.getBusinessPrefix());
        for (Object item : rawPlugins.entrySet()) {
            Map.Entry entry = (Map.Entry) item;
            Object key = entry.getKey();
            if (!(key instanceof String pluginName) || pluginName.isBlank()) {
                throw new IllegalArgumentException("路由 '" + label + "' 的 plugins 插件名不能为空");
            }
            Object value = entry.getValue();
            if (value != null && !(value instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(
                        "路由 '" + label + "' 的插件 '" + pluginName + "' 配置必须是对象(Map)");
            }
        }
    }

    /** 路由级超时：null 沿用全局；请求超时必须为正，流空闲超时允许 0（不限制）。 */
    private void validateTimeouts(RouteConfig route) {
        Integer request = route.getRequestTimeoutMillis();
        if (request != null && (request <= 0 || request > RouteConfig.MAX_REQUEST_TIMEOUT_MILLIS)) {
            throw new IllegalArgumentException("requestTimeoutMillis 必须在 1~"
                    + RouteConfig.MAX_REQUEST_TIMEOUT_MILLIS + " 之间: " + route.getBusinessPrefix());
        }
        Integer idle = route.getStreamIdleTimeoutSeconds();
        if (idle != null && (idle < 0 || idle > RouteConfig.MAX_STREAM_IDLE_TIMEOUT_SECONDS)) {
            throw new IllegalArgumentException("streamIdleTimeoutSeconds 必须在 0~"
                    + RouteConfig.MAX_STREAM_IDLE_TIMEOUT_SECONDS + " 之间（0 表示不限制）: "
                    + route.getBusinessPrefix());
        }
    }

    /**
     * 校验动态上游的版本目标列表。
     *
     * 刻意收窄成「同一服务的多个版本」：所有 target 必须同 serviceName。
     * 否则这里会变成通用的多服务聚合路由，后续按版本看指标、按版本回滚都没有确定的语义。
     */
    private void validateTargets(RouteConfig route) {
        List<RouteTarget> targets = route.getTargets();
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException(
                    "动态路由需要 targets（serviceName/group/weight），或改成静态地址 targetUrl/targetUrls: "
                            + route.getBusinessPrefix());
        }
        Set<String> targetKeys = new HashSet<>();
        String serviceName = null;
        int totalWeight = 0;
        for (RouteTarget target : targets) {
            if (target == null) {
                throw new IllegalArgumentException("targets 不允许出现空元素: " + route.getBusinessPrefix());
            }
            if (target.serviceName() == null || target.serviceName().isBlank()) {
                throw new IllegalArgumentException("targets 每项的 serviceName 不能为空: " + route.getBusinessPrefix());
            }
            if (target.weight() < 0 || target.weight() > RouteTarget.MAX_WEIGHT) {
                throw new IllegalArgumentException(
                        "targets 权重必须在 0~" + RouteTarget.MAX_WEIGHT + " 之间: " + target.label());
            }
            if (serviceName == null) {
                serviceName = target.serviceName();
            } else if (!serviceName.equals(target.serviceName())) {
                throw new IllegalArgumentException(
                        "同一条路由的 targets 必须是同一个 serviceName 的不同 group: "
                                + serviceName + " 与 " + target.serviceName());
            }
            if (!targetKeys.add(target.clusterKey())) {
                throw new IllegalArgumentException("targets 出现重复目标: " + target.label());
            }
            totalWeight += target.weight();
        }
        if (totalWeight <= 0) {
            throw new IllegalArgumentException(
                    "targets 权重之和必须大于 0，否则这条路由没有版本可接流: " + route.getBusinessPrefix());
        }
    }

    /** 粘性头名要么不写，要么是合法的 HTTP 头字段名。 */
    private void validateStickyHeader(RouteConfig route) {
        String header = route.getStickyHeader();
        if (header == null || header.isBlank()) {
            return;
        }
        if (!header.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("stickyHeader 不是合法的请求头名: " + header);
        }
    }

    private void validateStaticUpstream(RouteConfig route) {
        List<ServiceInstance> staticInstances = StaticUpstreamCluster.resolve(route);
        if (staticInstances.isEmpty()) {
            throw new IllegalArgumentException(
                    "静态上游没有合法地址: " + route.getBusinessPrefix());
        }
        if (route.getTargetUrl() != null && !route.getTargetUrl().isBlank()) {
            validateTargetUrl(StaticUpstreamCluster.stripWeightSuffix(route.getTargetUrl()));
        }
        if (route.getTargetUrls() != null) {
            for (String raw : route.getTargetUrls()) {
                if (raw != null && !raw.isBlank()) {
                    validateTargetUrl(StaticUpstreamCluster.stripWeightSuffix(raw.trim()));
                }
            }
        }
    }

    /** 校验 targetUrl：必须包含主机，netty 与 jdk 出站均支持 http/https。 */
    private void validateTargetUrl(String targetUrl) {
        try {
            URI uri = URI.create(targetUrl);
            String outbound = proxyOutbound == null
                    ? GatewayOptions.fromSystemProperties().proxyOutbound()
                    : proxyOutbound;
            GatewaySystemProperties.requireUpstreamScheme(uri.getScheme(), targetUrl, outbound);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("targetUrl 必须包含主机: " + targetUrl);
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("targetUrl 非法: " + targetUrl, ex);
        }
    }

    /**
     * 拷贝路由并 trim 各字符串字段。
     *
     * 公开是为了让「改一个版本的权重」这类局部修改能在副本上做——
     * 直接改 {@code RouteMatcher.listRoutes()} 返回的元素会动到正在接流的活对象，
     * 一旦后续校验失败或版本冲突，内存就已经被改坏了。
     */
    public static RouteConfig copyRoute(RouteConfig route) {
        RouteConfig copy = new RouteConfig();
        copy.setId(trimToNull(route.getId()));
        copy.setResourceUid(route.getResourceUid());
        copy.setGeneration(route.getGeneration());
        copy.setBusinessPrefix(RouteConfig.normalizePrefix(route.getBusinessPrefix()));
        copy.setHosts(copyHosts(route.getHosts()));
        copy.setMethods(copyMethods(route.getMethods()));
        copy.setPriority(route.getPriority());
        copy.setConditions(copyConditions(route.getConditions()));
        copy.setTargetUrl(trimToNull(route.getTargetUrl()));
        copy.setStickyHeader(trimToNull(route.getStickyHeader()));
        copy.setStripPrefix(RouteConfig.normalizePrefix(route.getStripPrefix()));
        copy.setRequestTimeoutMillis(route.getRequestTimeoutMillis());
        copy.setStreamIdleTimeoutSeconds(route.getStreamIdleTimeoutSeconds());
        List<String> urls = new ArrayList<>();
        if (route.getTargetUrls() != null) {
            for (String raw : route.getTargetUrls()) {
                String trimmed = trimToNull(raw);
                if (trimmed != null) {
                    urls.add(trimmed);
                }
            }
        }
        copy.setTargetUrls(urls);
        List<RouteTarget> targets = new ArrayList<>();
        if (route.getTargets() != null) {
            for (RouteTarget target : route.getTargets()) {
                if (target != null) {
                    targets.add(new RouteTarget(target.serviceName(), target.group(), target.weight()));
                }
            }
        }
        copy.setTargets(targets);
        copy.setPluginConfigId(trimToNull(route.getPluginConfigId()));
        copy.setPlugins(copyPlugins(route.getPlugins()));
        return copy;
    }

    private static Map<String, Map<String, Object>> copyPlugins(Map<String, Map<String, Object>> source) {
        Map<String, Map<String, Object>> copied = new LinkedHashMap<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            String pluginName = trimToNull(entry.getKey());
            if (pluginName == null) {
                continue;
            }
            copied.put(pluginName, copyPluginMap(entry.getValue()));
        }
        return copied;
    }

    private static Map<String, Object> copyPluginMap(Map<String, Object> source) {
        Map<String, Object> copied = new LinkedHashMap<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
        }
        return copied;
    }

    private static Object deepCopyPluginValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copied = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
            }
            return copied;
        }
        if (value instanceof List<?> list) {
            List<Object> copied = new ArrayList<>(list.size());
            for (Object item : list) {
                copied.add(deepCopyPluginValue(item));
            }
            return copied;
        }
        return value;
    }

    private static List<String> copyHosts(List<String> source) {
        List<String> copied = new ArrayList<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (String raw : source) {
            String trimmed = trimToNull(raw);
            if (trimmed != null) {
                copied.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return copied;
    }

    private static List<String> copyMethods(List<String> source) {
        List<String> copied = new ArrayList<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (String raw : source) {
            String trimmed = trimToNull(raw);
            if (trimmed != null) {
                copied.add(trimmed.toUpperCase(Locale.ROOT));
            }
        }
        return copied;
    }

    private static List<RouteCondition> copyConditions(List<RouteCondition> source) {
        List<RouteCondition> copied = new ArrayList<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (RouteCondition cond : source) {
            if (cond != null) {
                copied.add(new RouteCondition(
                        cond.source(), cond.name(), cond.operator(), cond.value(), cond.values()));
            }
        }
        return copied;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
