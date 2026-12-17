package com.rover.gateway.core.k8s;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.util.Checks;
import com.rover.gateway.core.plugin.builtin.HeaderRewritePluginFactory;
import com.rover.gateway.core.plugin.builtin.ResponseRewritePluginFactory;
import com.rover.gateway.core.route.RouteCondition;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RoutePathPattern;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kubernetes {@code networking.k8s.io/v1 Ingress} 与 Gateway API
 * {@code gateway.networking.k8s.io/v1 HTTPRoute} 路由翻译器。
 *
 * <p>纯 Jackson {@link JsonNode} 解析，零 Fabric8 / Kubernetes Client 重型依赖，
 * 产物直接对应 Rover 原生 {@link RouteConfig}（支持精确/前缀路径、多维匹配、多权重灰度分流与插件编排）。
 */
public final class K8sRouteTranslator {

    private static final Logger log = LoggerFactory.getLogger(K8sRouteTranslator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Map<String, Object>>> PLUGINS_TYPE =
            new TypeReference<>() {
            };

    /** 标准旧版 IngressClass 注解键。 */
    public static final String ANNOTATION_LEGACY_INGRESS_CLASS = "kubernetes.io/ingress.class";

    /** Rover 扩展注解：JSON 对象格式的路由级插件配置。 */
    public static final String ANNOTATION_PLUGINS = "rover.gateway/plugins";

    /** Rover 扩展注解：显式路由优先级（整数，越大越优先）。 */
    public static final String ANNOTATION_PRIORITY = "rover.gateway/priority";

    /** Rover 扩展注解：转发前去前缀规则（支持 {@code true} 自动剥离匹配路径或显式 {@code /prefix}）。 */
    public static final String ANNOTATION_STRIP_PREFIX = "rover.gateway/strip-prefix";

    /** Rover 扩展注解：路由级上游请求超时（毫秒）。 */
    public static final String ANNOTATION_TIMEOUT_MS = "rover.gateway/timeout-ms";

    /** Rover 扩展注解：上游协议（http / https / h2c / h2，默认 http）。 */
    public static final String ANNOTATION_BACKEND_PROTOCOL = "rover.gateway/backend-protocol";

    /** Rover 扩展注解：灰度粘性键请求头。 */
    public static final String ANNOTATION_STICKY_HEADER = "rover.gateway/sticky-header";

    /** Rover 扩展注解：引用的命名插件组合 ID。 */
    public static final String ANNOTATION_PLUGIN_CONFIG_ID = "rover.gateway/plugin-config-id";

    private static final String DEFAULT_NAMESPACE = "default";
    private static final String DEFAULT_PATH = "/";
    private static final String DEFAULT_SCHEME = "http";
    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int DEFAULT_BACKEND_WEIGHT = 1;

    private static final String PATH_TYPE_EXACT = "Exact";
    private static final String MATCH_TYPE_REGEX = "RegularExpression";
    private static final String FILTER_REQUEST_HEADER_MODIFIER = "RequestHeaderModifier";
    private static final String FILTER_RESPONSE_HEADER_MODIFIER = "ResponseHeaderModifier";
    private static final String FILTER_URL_REWRITE = "URLRewrite";
    private static final String REWRITE_REPLACE_PREFIX_MATCH = "ReplacePrefixMatch";
    private static final String REWRITE_REPLACE_FULL_PATH = "ReplaceFullPath";

    private static final Pattern DURATION_TOKEN = Pattern.compile("(\\d+)(ms|s|m|h)");

    private final K8sSyncSettings settings;

    public K8sRouteTranslator(K8sSyncSettings settings) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("settings 不能为空"));
    }

    /** 将单个 {@code Ingress} JSON 对象翻译为 Rover {@link RouteConfig} 列表。 */
    public List<RouteConfig> translateIngress(JsonNode ingress) {
        if (ingress == null || !ingress.isObject()) {
            return List.of();
        }
        JsonNode metadata = ingress.path("metadata");
        JsonNode spec = ingress.path("spec");
        String namespace = textOrDefault(metadata, "namespace", DEFAULT_NAMESPACE);
        String name = textOrNull(metadata, "name");
        if (name == null) {
            return List.of();
        }
        Map<String, String> annotations = readAnnotations(metadata);
        if (!matchesIngressClass(spec, annotations)) {
            return List.of();
        }

        AnnotationOverrides overrides = parseAnnotations(annotations, namespace, name);
        List<RouteConfig> routes = new ArrayList<>();
        JsonNode rules = spec.path("rules");
        if (rules.isArray() && !rules.isEmpty()) {
            for (int r = 0; r < rules.size(); r++) {
                JsonNode rule = rules.get(r);
                String host = textOrNull(rule, "host");
                JsonNode paths = rule.path("http").path("paths");
                if (!paths.isArray()) {
                    continue;
                }
                for (int p = 0; p < paths.size(); p++) {
                    RouteConfig route = buildIngressPathRoute(
                            namespace, name, r, p, host, paths.get(p), overrides);
                    if (route != null) {
                        routes.add(route);
                    }
                }
            }
        } else {
            RouteConfig fallback = buildIngressDefaultBackend(
                    namespace, name, spec.path("defaultBackend"), overrides);
            if (fallback != null) {
                routes.add(fallback);
            }
        }
        return routes;
    }

    /** 将单个 Gateway API {@code HTTPRoute} JSON 对象翻译为 Rover {@link RouteConfig} 列表。 */
    public List<RouteConfig> translateHttpRoute(JsonNode httpRoute) {
        if (httpRoute == null || !httpRoute.isObject()) {
            return List.of();
        }
        JsonNode metadata = httpRoute.path("metadata");
        JsonNode spec = httpRoute.path("spec");
        String namespace = textOrDefault(metadata, "namespace", DEFAULT_NAMESPACE);
        String name = textOrNull(metadata, "name");
        if (name == null) {
            return List.of();
        }
        if (!matchesGatewayParent(spec)) {
            return List.of();
        }

        AnnotationOverrides overrides = parseAnnotations(readAnnotations(metadata), namespace, name);
        List<String> hostnames = readStringList(spec.path("hostnames"));
        JsonNode rules = spec.path("rules");
        if (!rules.isArray() || rules.isEmpty()) {
            return List.of();
        }

        List<RouteConfig> routes = new ArrayList<>();
        for (int r = 0; r < rules.size(); r++) {
            translateHttpRouteRule(namespace, name, r, hostnames, rules.get(r), overrides, routes);
        }
        return routes;
    }

    private RouteConfig buildIngressPathRoute(String namespace, String name, int ruleIdx, int pathIdx,
            String host, JsonNode pathNode, AnnotationOverrides overrides) {
        String upstreamUrl = resolveIngressBackendUrl(namespace, pathNode.path("backend"), overrides.scheme);
        if (upstreamUrl == null) {
            return null;
        }
        String rawPath = normalizePath(textOrDefault(pathNode, "path", DEFAULT_PATH));
        String pathType = textOrDefault(pathNode, "pathType", "Prefix");
        String businessPrefix = PATH_TYPE_EXACT.equalsIgnoreCase(pathType)
                ? RoutePathPattern.EXACT_MARKER + rawPath : rawPath;
        RouteConfig route = new RouteConfig();
        route.setId("k8s-ingress-" + namespace + "-" + name + "-r" + ruleIdx + "-p" + pathIdx);
        route.setBusinessPrefix(businessPrefix);
        if (host != null) {
            route.setHosts(List.of(host.toLowerCase(Locale.ROOT)));
        }
        route.setTargetUrl(upstreamUrl);
        applyAnnotationOverrides(route, rawPath, overrides);
        return route;
    }

    private RouteConfig buildIngressDefaultBackend(String namespace, String name,
            JsonNode backendNode, AnnotationOverrides overrides) {
        String upstreamUrl = resolveIngressBackendUrl(namespace, backendNode, overrides.scheme);
        if (upstreamUrl == null) {
            return null;
        }
        RouteConfig route = new RouteConfig();
        route.setId("k8s-ingress-" + namespace + "-" + name + "-default");
        route.setBusinessPrefix(DEFAULT_PATH);
        route.setTargetUrl(upstreamUrl);
        applyAnnotationOverrides(route, DEFAULT_PATH, overrides);
        return route;
    }

    private void translateHttpRouteRule(String namespace, String name, int ruleIdx, List<String> hostnames,
            JsonNode ruleNode, AnnotationOverrides overrides, List<RouteConfig> out) {
        List<WeightedBackend> backends = parseHttpRouteBackends(namespace, ruleNode.path("backendRefs"), overrides.scheme);
        if (backends.isEmpty()) {
            return;
        }
        Integer ruleTimeoutMillis = parseGatewayDurationMillis(textOrNull(ruleNode.path("timeouts"), "request"));
        JsonNode matches = ruleNode.path("matches");
        JsonNode filters = ruleNode.path("filters");
        if (!matches.isArray() || matches.isEmpty()) {
            out.add(buildHttpRouteMatch(namespace, name, ruleIdx, 0, hostnames, null, backends, filters,
                    ruleTimeoutMillis, overrides));
            return;
        }
        for (int m = 0; m < matches.size(); m++) {
            out.add(buildHttpRouteMatch(namespace, name, ruleIdx, m, hostnames, matches.get(m), backends, filters,
                    ruleTimeoutMillis, overrides));
        }
    }

    private RouteConfig buildHttpRouteMatch(String namespace, String name, int ruleIdx, int matchIdx,
            List<String> hostnames, JsonNode matchNode, List<WeightedBackend> backends, JsonNode filters,
            Integer ruleTimeoutMillis, AnnotationOverrides overrides) {
        String rawPath = DEFAULT_PATH;
        String pathType = "PathPrefix";
        List<String> methods = new ArrayList<>();
        List<RouteCondition> conditions = new ArrayList<>();

        if (matchNode != null && matchNode.isObject()) {
            JsonNode pathNode = matchNode.path("path");
            if (pathNode.isObject()) {
                rawPath = normalizePath(textOrDefault(pathNode, "value", DEFAULT_PATH));
                pathType = textOrDefault(pathNode, "type", "PathPrefix");
            }
            String method = textOrNull(matchNode, "method");
            if (method != null) {
                methods.add(method.toUpperCase(Locale.ROOT));
            }
            appendMatchConditions(matchNode.path("headers"), RouteCondition.SOURCE_HEADER, conditions);
            appendMatchConditions(matchNode.path("queryParams"), RouteCondition.SOURCE_QUERY, conditions);
        }

        String businessPrefix = PATH_TYPE_EXACT.equalsIgnoreCase(pathType)
                ? RoutePathPattern.EXACT_MARKER + rawPath
                : rawPath;

        RouteConfig route = new RouteConfig();
        route.setId("k8s-httproute-" + namespace + "-" + name + "-r" + ruleIdx + "-m" + matchIdx);
        route.setBusinessPrefix(businessPrefix);
        if (!hostnames.isEmpty()) {
            List<String> normalizedHosts = new ArrayList<>(hostnames.size());
            for (String h : hostnames) {
                normalizedHosts.add(h.toLowerCase(Locale.ROOT));
            }
            route.setHosts(normalizedHosts);
        }
        if (!methods.isEmpty()) {
            route.setMethods(methods);
        }
        if (!conditions.isEmpty()) {
            route.setConditions(conditions);
        }
        applyBackends(route, backends);
        applyAnnotationOverrides(route, rawPath, overrides);
        if (route.getRequestTimeoutMillis() == null && ruleTimeoutMillis != null) {
            route.setRequestTimeoutMillis(ruleTimeoutMillis);
        }
        applyHttpRouteFilters(route, rawPath, filters);
        return route;
    }

    private void applyBackends(RouteConfig route, List<WeightedBackend> backends) {
        if (backends.size() == 1) {
            route.setTargetUrl(backends.get(0).url);
            return;
        }
        List<String> weightedUrls = new ArrayList<>(backends.size());
        for (WeightedBackend backend : backends) {
            weightedUrls.add(backend.url + "|" + backend.weight);
        }
        route.setTargetUrls(weightedUrls);
    }

    private void applyAnnotationOverrides(
            RouteConfig route,
            String matchedPath,
            AnnotationOverrides overrides) {
        if (overrides.priority != null) {
            route.setPriority(overrides.priority);
        }
        if (overrides.timeoutMillis != null) {
            route.setRequestTimeoutMillis(overrides.timeoutMillis);
        }
        if (overrides.stripPrefix != null) {
            if ("true".equalsIgnoreCase(overrides.stripPrefix)) {
                if (!DEFAULT_PATH.equals(matchedPath)) {
                    route.setStripPrefix(matchedPath);
                }
            } else if (!"false".equalsIgnoreCase(overrides.stripPrefix)) {
                route.setStripPrefix(overrides.stripPrefix);
            }
        }
        if (overrides.stickyHeader != null) {
            route.setStickyHeader(overrides.stickyHeader);
        }
        if (overrides.pluginConfigId != null) {
            route.setPluginConfigId(overrides.pluginConfigId);
        }
        if (!overrides.plugins.isEmpty()) {
            route.setPlugins(deepCopyPlugins(overrides.plugins));
        }
    }

    private void applyHttpRouteFilters(RouteConfig route, String matchedPath, JsonNode filters) {
        if (!filters.isArray() || filters.isEmpty()) {
            return;
        }
        Map<String, String> reqSet = new LinkedHashMap<>();
        Map<String, String> reqAdd = new LinkedHashMap<>();
        List<String> reqRemove = new ArrayList<>();
        List<String> uriPrefix = null;
        List<String> regexUri = null;

        Map<String, String> respSet = new LinkedHashMap<>();
        Map<String, String> respAdd = new LinkedHashMap<>();
        List<String> respRemove = new ArrayList<>();

        for (JsonNode filter : filters) {
            String type = textOrNull(filter, "type");
            if (FILTER_REQUEST_HEADER_MODIFIER.equals(type)) {
                readHeaderModifier(filter.path("requestHeaderModifier"), reqSet, reqAdd, reqRemove);
            } else if (FILTER_RESPONSE_HEADER_MODIFIER.equals(type)) {
                readHeaderModifier(filter.path("responseHeaderModifier"), respSet, respAdd, respRemove);
            } else if (FILTER_URL_REWRITE.equals(type)) {
                JsonNode rewrite = filter.path("urlRewrite");
                String hostname = textOrNull(rewrite, "hostname");
                if (hostname != null) {
                    reqSet.put("Host", hostname);
                }
                JsonNode pathRewrite = rewrite.path("path");
                String pathRewriteType = textOrNull(pathRewrite, "type");
                if (REWRITE_REPLACE_PREFIX_MATCH.equals(pathRewriteType)) {
                    String replacement = normalizePrefixReplacement(
                            matchedPath, pathRewrite.path("replacePrefixMatch").asText(""));
                    uriPrefix = List.of(matchedPath, replacement);
                } else if (REWRITE_REPLACE_FULL_PATH.equals(pathRewriteType)) {
                    String fullPath = normalizePath(pathRewrite.path("replaceFullPath").asText(DEFAULT_PATH));
                    regexUri = List.of("^.*$", fullPath);
                }
            }
        }

        if (!reqSet.isEmpty() || !reqAdd.isEmpty() || !reqRemove.isEmpty()
                || uriPrefix != null || regexUri != null) {
            Map<String, Object> headerCfg = ensurePluginConfig(route, HeaderRewritePluginFactory.NAME);
            mergeStringMap(headerCfg, "set", reqSet);
            mergeStringMap(headerCfg, "add", reqAdd);
            mergeStringList(headerCfg, "remove", reqRemove);
            if (uriPrefix != null) {
                headerCfg.put("uriPrefix", uriPrefix);
            }
            if (regexUri != null) {
                headerCfg.put("regexUri", regexUri);
            }
        }
        if (!respSet.isEmpty() || !respAdd.isEmpty() || !respRemove.isEmpty()) {
            Map<String, Object> respCfg = ensurePluginConfig(route, ResponseRewritePluginFactory.NAME);
            mergeStringMap(respCfg, "set", respSet);
            mergeStringMap(respCfg, "add", respAdd);
            mergeStringList(respCfg, "remove", respRemove);
        }
    }

    private static void readHeaderModifier(
            JsonNode modifier,
            Map<String, String> setOut,
            Map<String, String> addOut,
            List<String> removeOut) {
        if (!modifier.isObject()) {
            return;
        }
        readHeaderNameValueList(modifier.path("set"), setOut);
        readHeaderNameValueList(modifier.path("add"), addOut);
        JsonNode remove = modifier.path("remove");
        if (remove.isArray()) {
            for (JsonNode item : remove) {
                String headerName = trimToNull(item.asText(null));
                if (headerName != null && !removeOut.contains(headerName)) {
                    removeOut.add(headerName);
                }
            }
        }
    }

    private static void readHeaderNameValueList(JsonNode arrayNode, Map<String, String> target) {
        if (!arrayNode.isArray()) {
            return;
        }
        for (JsonNode entry : arrayNode) {
            String headerName = textOrNull(entry, "name");
            if (headerName != null) {
                target.put(headerName, entry.path("value").asText(""));
            }
        }
    }

    private static Map<String, Object> ensurePluginConfig(RouteConfig route, String pluginName) {
        Map<String, Map<String, Object>> plugins = route.getPlugins();
        if (plugins == null) {
            plugins = new LinkedHashMap<>();
            route.setPlugins(plugins);
        }
        return plugins.computeIfAbsent(pluginName, key -> new LinkedHashMap<>());
    }

    @SuppressWarnings("unchecked")
    private static void mergeStringMap(
            Map<String, Object> pluginCfg,
            String key,
            Map<String, String> incoming) {
        if (incoming.isEmpty()) {
            return;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        Object existing = pluginCfg.get(key);
        if (existing instanceof Map<?, ?> existingMap) {
            for (Map.Entry<?, ?> entry : existingMap.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey().toString(), entry.getValue().toString());
                }
            }
        }
        merged.putAll(incoming);
        pluginCfg.put(key, merged);
    }

    private static void mergeStringList(
            Map<String, Object> pluginCfg,
            String key,
            List<String> incoming) {
        if (incoming.isEmpty()) {
            return;
        }
        List<String> merged = new ArrayList<>();
        Object existing = pluginCfg.get(key);
        if (existing instanceof List<?> existingList) {
            for (Object item : existingList) {
                if (item != null && !merged.contains(item.toString())) {
                    merged.add(item.toString());
                }
            }
        }
        for (String item : incoming) {
            if (!merged.contains(item)) {
                merged.add(item);
            }
        }
        pluginCfg.put(key, merged);
    }

    private static void appendMatchConditions(JsonNode items, String source, List<RouteCondition> out) {
        if (!items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            String fieldName = textOrNull(item, "name");
            String value = item.path("value").asText(null);
            if (fieldName == null || value == null) {
                continue;
            }
            String op = MATCH_TYPE_REGEX.equalsIgnoreCase(textOrDefault(item, "type", PATH_TYPE_EXACT))
                    ? RouteCondition.OP_REGEX : RouteCondition.OP_EQUALS;
            out.add(RouteCondition.of(source, fieldName, op, value));
        }
    }

    private boolean matchesIngressClass(JsonNode spec, Map<String, String> annotations) {
        String expected = settings.ingressClassName();
        if (expected == null) {
            return true;
        }
        String actual = textOrNull(spec, "ingressClassName");
        if (actual == null) {
            actual = trimToNull(annotations.get(ANNOTATION_LEGACY_INGRESS_CLASS));
        }
        return expected.equals(actual);
    }

    private boolean matchesGatewayParent(JsonNode spec) {
        String expected = settings.gatewayName();
        if (expected == null) {
            return true;
        }
        JsonNode parentRefs = spec.path("parentRefs");
        if (!parentRefs.isArray()) {
            return false;
        }
        for (JsonNode ref : parentRefs) {
            if (expected.equals(textOrNull(ref, "name"))) {
                return true;
            }
        }
        return false;
    }

    private String resolveIngressBackendUrl(String namespace, JsonNode backendNode, String scheme) {
        JsonNode service = backendNode.path("service");
        String serviceName = textOrNull(service, "name");
        if (serviceName == null) {
            return null;
        }
        JsonNode portNode = service.path("port");
        int port = resolveServicePort(portNode, scheme);
        return buildServiceUrl(scheme, serviceName, namespace, port);
    }

    private List<WeightedBackend> parseHttpRouteBackends(
            String routeNamespace,
            JsonNode backendRefs,
            String scheme) {
        if (!backendRefs.isArray() || backendRefs.isEmpty()) {
            return List.of();
        }
        List<WeightedBackend> result = new ArrayList<>();
        for (JsonNode ref : backendRefs) {
            String serviceName = textOrNull(ref, "name");
            if (serviceName == null) {
                continue;
            }
            int weight = ref.has("weight") && ref.get("weight").isNumber()
                    ? ref.get("weight").asInt()
                    : DEFAULT_BACKEND_WEIGHT;
            if (weight <= 0) {
                continue;
            }
            String targetNs = textOrDefault(ref, "namespace", routeNamespace);
            int port = ref.has("port") && ref.get("port").isNumber()
                    ? ref.get("port").asInt()
                    : defaultPortForScheme(scheme);
            String url = buildServiceUrl(scheme, serviceName, targetNs, port);
            result.add(new WeightedBackend(url, weight));
        }
        return result;
    }

    private String buildServiceUrl(String scheme, String serviceName, String namespace, int port) {
        String domain = settings.clusterDomain();
        String host = domain == null
                ? serviceName + "." + namespace + ".svc"
                : serviceName + "." + namespace + ".svc." + domain;
        return scheme + "://" + host + ":" + port;
    }

    private static int resolveServicePort(JsonNode portNode, String scheme) {
        if (portNode != null && portNode.isObject()) {
            if (portNode.has("number") && portNode.get("number").isNumber()) {
                int num = portNode.get("number").asInt();
                if (num > 0 && num <= 65_535) {
                    return num;
                }
            }
            String portName = textOrNull(portNode, "name");
            if ("https".equalsIgnoreCase(portName)) {
                return DEFAULT_HTTPS_PORT;
            }
        }
        return defaultPortForScheme(scheme);
    }

    private static int defaultPortForScheme(String scheme) {
        return "https".equalsIgnoreCase(scheme) || "h2".equalsIgnoreCase(scheme)
                ? DEFAULT_HTTPS_PORT
                : DEFAULT_HTTP_PORT;
    }

    private static AnnotationOverrides parseAnnotations(
            Map<String, String> annotations,
            String namespace,
            String name) {
        String scheme = normalizeScheme(annotations.get(ANNOTATION_BACKEND_PROTOCOL));
        Integer priority = parseInteger(annotations.get(ANNOTATION_PRIORITY), ANNOTATION_PRIORITY, namespace, name);
        Integer timeoutMillis = parsePositiveInt(
                annotations.get(ANNOTATION_TIMEOUT_MS), ANNOTATION_TIMEOUT_MS, namespace, name);
        String stripPrefix = trimToNull(annotations.get(ANNOTATION_STRIP_PREFIX));
        String stickyHeader = trimToNull(annotations.get(ANNOTATION_STICKY_HEADER));
        String pluginConfigId = trimToNull(annotations.get(ANNOTATION_PLUGIN_CONFIG_ID));
        Map<String, Map<String, Object>> plugins = parsePluginsAnnotation(
                annotations.get(ANNOTATION_PLUGINS), namespace, name);
        return new AnnotationOverrides(
                scheme, priority, timeoutMillis, stripPrefix, stickyHeader, pluginConfigId, plugins);
    }

    private static Map<String, Map<String, Object>> parsePluginsAnnotation(
            String rawJson,
            String namespace,
            String name) {
        String trimmed = trimToNull(rawJson);
        if (trimmed == null) {
            return Map.of();
        }
        try {
            Map<String, Map<String, Object>> parsed = MAPPER.readValue(trimmed, PLUGINS_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            log.warn("忽略 K8s 资源 {}/{} 上非法的 {} 注解: {}",
                    namespace, name, ANNOTATION_PLUGINS, ex.getMessage());
            return Map.of();
        }
    }

    /** 解析 Gateway API 时长字面量（如 {@code 5s}、{@code 500ms}、{@code 1m30s}）为毫秒。 */
    static Integer parseGatewayDurationMillis(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        Matcher matcher = DURATION_TOKEN.matcher(trimmed);
        long totalMillis = 0L;
        int matchedLen = 0;
        while (matcher.find()) {
            if (matcher.start() != matchedLen) {
                return null;
            }
            long value = Long.parseLong(matcher.group(1));
            String unit = matcher.group(2);
            totalMillis += switch (unit) {
                case "ms" -> value;
                case "s" -> value * 1_000L;
                case "m" -> value * 60_000L;
                case "h" -> value * 3_600_000L;
                default -> 0L;
            };
            matchedLen = matcher.end();
        }
        if (matchedLen != trimmed.length() || totalMillis <= 0L) {
            return null;
        }
        return (int) Math.min(totalMillis, RouteConfig.MAX_REQUEST_TIMEOUT_MILLIS);
    }

    private static String normalizePrefixReplacement(String matchedPath, String rawReplacement) {
        String trimmed = rawReplacement == null ? "" : rawReplacement.trim();
        if (trimmed.isEmpty() || (DEFAULT_PATH.equals(trimmed) && !DEFAULT_PATH.equals(matchedPath))) {
            return "";
        }
        return normalizePath(trimmed);
    }

    private static String normalizePath(String rawPath) {
        String trimmed = trimToNull(rawPath);
        if (trimmed == null) {
            return DEFAULT_PATH;
        }
        String normalized = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String normalizeScheme(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return DEFAULT_SCHEME;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return ("http".equals(lower) || "https".equals(lower) || "h2c".equals(lower) || "h2".equals(lower))
                ? lower : DEFAULT_SCHEME;
    }

    private static Integer parseInteger(String raw, String key, String namespace, String name) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException ex) {
            log.warn("忽略 K8s 资源 {}/{} 上非法的整数注解 {}={}", namespace, name, key, trimmed);
            return null;
        }
    }

    private static Integer parsePositiveInt(String raw, String key, String namespace, String name) {
        Integer value = parseInteger(raw, key, namespace, name);
        if (value != null && value <= 0) {
            log.warn("忽略 K8s 资源 {}/{} 上非正数注解 {}={}", namespace, name, key, value);
            return null;
        }
        return value;
    }

    private static Map<String, String> readAnnotations(JsonNode metadata) {
        JsonNode node = metadata.path("annotations");
        if (!node.isObject()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText("")));
        return result;
    }

    private static List<String> readStringList(JsonNode arrayNode) {
        if (!arrayNode.isArray() || arrayNode.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>(arrayNode.size());
        for (JsonNode item : arrayNode) {
            String value = trimToNull(item.asText(null));
            if (value != null) {
                list.add(value);
            }
        }
        return list;
    }

    private static Map<String, Map<String, Object>> deepCopyPlugins(Map<String, Map<String, Object>> source) {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            copy.put(entry.getKey(), entry.getValue() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entry.getValue()));
        }
        return copy;
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        String value = textOrNull(node, field);
        return value == null ? fallback : value;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : trimToNull(child.asText());
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record WeightedBackend(String url, int weight) {
    }

    private record AnnotationOverrides(String scheme, Integer priority, Integer timeoutMillis,
            String stripPrefix, String stickyHeader, String pluginConfigId,
            Map<String, Map<String, Object>> plugins) {
    }
}
