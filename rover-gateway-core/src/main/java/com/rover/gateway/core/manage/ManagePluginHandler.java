package com.rover.gateway.core.manage;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.util.Checks;
import com.rover.gateway.core.plugin.CompiledPlugin;
import com.rover.gateway.core.plugin.RoutePluginSnapshot;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteField;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 处理 Gateway 路由级插件管理端点：/_manage/plugins、/_manage/routes/plugins、/_manage/plugin-configs。 */
final class ManagePluginHandler {

    private static final String FIELD_PLUGIN_CONFIGS = "pluginConfigs";

    private final GatewayRuntime runtime;

    ManagePluginHandler(GatewayRuntime runtime) {
        this.runtime = runtime;
    }

    /** 处理 GET /_manage/plugins：返回已注册插件元数据、当前可复用模板与各路由生效插件摘要。 */
    void handlePlugins(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.GET.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "plugins 只支持 GET")));
            return;
        }
        List<PluginMetadata> metadataList = runtime.getPluginRegistry().listMetadata();
        List<Map<String, Object>> pluginRows = new ArrayList<>(metadataList.size());
        for (PluginMetadata meta : metadataList) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", meta.name());
            row.put("defaultPriority", meta.defaultPriority());
            row.put("description", meta.description());
            row.put("source", meta.source());
            pluginRows.add(row);
        }

        RoutePluginSnapshot snapshot = runtime.currentPluginSnapshot();
        List<RouteConfig> routes = runtime.getRouteMatcher().listRoutes();
        List<Map<String, Object>> routeSummaries = new ArrayList<>(routes.size());
        for (RouteConfig route : routes) {
            CompiledPlugin[] active = snapshot.pluginsFor(route);
            List<Map<String, Object>> activeRows = new ArrayList<>(active.length);
            for (CompiledPlugin plugin : active) {
                Map<String, Object> activeRow = new LinkedHashMap<>();
                activeRow.put("name", plugin.name());
                activeRow.put("priority", plugin.priority());
                activeRows.add(activeRow);
            }
            Map<String, Object> routeRow = new LinkedHashMap<>();
            routeRow.put("routeId", ManageRequestSupport.nullToEmpty(route.getId()));
            routeRow.put("businessPrefix", ManageRequestSupport.nullToEmpty(route.getBusinessPrefix()));
            routeRow.put("pluginConfigId", ManageRequestSupport.nullToEmpty(route.getPluginConfigId()));
            routeRow.put("plugins", activeRows);
            routeSummaries.add(routeRow);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("count", pluginRows.size());
        resp.put("plugins", pluginRows);
        resp.put(FIELD_PLUGIN_CONFIGS, snapshot.pluginConfigs());
        resp.put("routes", routeSummaries);
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(resp));
    }

    /** 处理 PUT / PATCH /_manage/routes/plugins：原子热更新单条路由的插件编排配置。 */
    void handleRoutePlugins(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!HttpMethod.PUT.equals(request.method()) && !HttpMethod.PATCH.equals(request.method())) {
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    JsonCodec.toJson(Map.of("message", "routes/plugins 只支持 PUT/PATCH")));
            return;
        }
        Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
        String routeKey = ManageRequestSupport.text(body.get(ManageApiPaths.PARAM_ROUTE_ID));
        if (routeKey.isBlank()) {
            routeKey = ManageRequestSupport.text(body.get(ManageApiPaths.PARAM_BUSINESS_PREFIX));
        }
        Checks.isTrue(!routeKey.isBlank(), () -> new IllegalArgumentException("需要 routeId 或 businessPrefix"));

        String pluginConfigId = parseOptionalString(body, RouteField.PLUGIN_CONFIG_ID.jsonName());
        Map<String, Map<String, Object>> plugins = parseRoutePluginsMap(body.get(RouteField.PLUGINS.jsonName()));

        GatewayRuntime.RouteChangeResult result = runtime.updateRoutePlugins(
                ManageRequestSupport.requiredRevision(body),
                ManageRequestSupport.operationId(body),
                routeKey,
                pluginConfigId,
                plugins);
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, changeResponse(result));
    }

    /** 处理 GET / PUT /_manage/plugin-configs：查询或原子热更新可复用命名插件组合模板。 */
    void handlePluginConfigs(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (HttpMethod.GET.equals(request.method())) {
            Map<String, Map<String, Map<String, Object>>> current = runtime.currentPluginSnapshot().pluginConfigs();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("count", current.size());
            resp.put(FIELD_PLUGIN_CONFIGS, current);
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(resp));
            return;
        }
        if (HttpMethod.PUT.equals(request.method())) {
            Map<String, Object> body = JsonCodec.parseObjectMap(ManageRequestSupport.bodyOf(request));
            Object raw = body.containsKey(FIELD_PLUGIN_CONFIGS) ? body.get(FIELD_PLUGIN_CONFIGS) : body;
            Map<String, Map<String, Map<String, Object>>> parsed = parsePluginConfigsMap(raw);
            runtime.applyPluginConfigs(parsed);

            Map<String, Map<String, Map<String, Object>>> active = runtime.currentPluginSnapshot().pluginConfigs();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("status", "APPLIED");
            resp.put("message", "插件组合模板已热更新");
            resp.put("count", active.size());
            resp.put(FIELD_PLUGIN_CONFIGS, active);
            GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, JsonCodec.toJson(resp));
            return;
        }
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED,
                JsonCodec.toJson(Map.of("message", "plugin-configs 只支持 GET/PUT")));
    }

    private static String parseOptionalString(Map<String, Object> body, String field) {
        Object value = body.get(field);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(field + " 必须是字符串");
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Map<String, Map<String, Object>> parseRoutePluginsMap(Object raw) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        if (raw == null) {
            return result;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("plugins 必须是对象（以插件名为键）");
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String pluginName = ManageRequestSupport.text(entry.getKey());
            if (pluginName.isEmpty()) {
                throw new IllegalArgumentException("plugins 的插件名不能为空");
            }
            Object cfg = entry.getValue();
            if (cfg == null) {
                result.put(pluginName, new LinkedHashMap<>());
            } else if (cfg instanceof Map<?, ?> cfgMap) {
                result.put(pluginName, toStringKeyMap(cfgMap));
            } else {
                throw new IllegalArgumentException("插件 '" + pluginName + "' 的配置必须是对象");
            }
        }
        return result;
    }

    private static Map<String, Map<String, Map<String, Object>>> parsePluginConfigsMap(Object raw) {
        Map<String, Map<String, Map<String, Object>>> result = new LinkedHashMap<>();
        if (raw == null) {
            return result;
        }
        if (!(raw instanceof Map<?, ?> templates)) {
            throw new IllegalArgumentException("pluginConfigs 必须是对象（以模板 ID 为键）");
        }
        for (Map.Entry<?, ?> entry : templates.entrySet()) {
            String templateId = ManageRequestSupport.text(entry.getKey());
            if (templateId.isEmpty()) {
                throw new IllegalArgumentException("pluginConfigs 模板 ID 不能为空");
            }
            Object bundleRaw = entry.getValue();
            if (bundleRaw == null) {
                result.put(templateId, new LinkedHashMap<>());
            } else if (bundleRaw instanceof Map<?, ?>) {
                result.put(templateId, parseRoutePluginsMap(bundleRaw));
            } else {
                throw new IllegalArgumentException("pluginConfigs 模板 '" + templateId + "' 必须是对象");
            }
        }
        return result;
    }

    private static Map<String, Object> toStringKeyMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>(source.size());
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static String changeResponse(GatewayRuntime.RouteChangeResult result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", result.status());
        resp.put("revision", result.revision());
        resp.put("operationId", result.operationId());
        resp.put("message", result.message());
        resp.put("routeCount", result.routes().size());
        resp.put("routes", RouteOverlayStore.toResourceRows(result.routes()));
        return JsonCodec.toJson(resp);
    }
}
