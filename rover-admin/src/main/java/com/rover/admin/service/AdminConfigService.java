package com.rover.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.rover.admin.client.ManageApiCallException;
import com.rover.admin.client.ManageHttpClient;
import com.rover.admin.config.AdminProperties;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.constants.RoverComponent;
import com.rover.common.json.JsonCodec;
import com.rover.common.log.RecordStore;
import com.rover.common.log.RecordType;
import com.rover.common.util.Checks;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Author: Daylight
 * Created: 2026-08-11 14:08:00
 * Description: 通过 HTTP 聚合 Gateway / Nameserver 管理口数据的服务层门面。
 * 写控制操作（路由、实例隔离、配置动作、热更新）在此执行并写入操作审计；
 * 只读观测聚合与历史记录查询分别委托给 {@link AdminObservabilityReader} 与 {@link AdminAuditLogger}。
 */
@Service
public class AdminConfigService {

    private static final int ISOLATION_PAGE_LIMIT = 1000;

    private final ManageHttpClient httpClient;
    private final AdminProperties properties;
    private final AdminObservabilityReader observability;
    private final AdminAuditLogger auditLogger = new AdminAuditLogger();

    public AdminConfigService(ManageHttpClient httpClient, AdminProperties properties) {
        this.httpClient = httpClient;
        this.properties = properties;
        this.observability = new AdminObservabilityReader(httpClient, properties);
    }

    /**
     * 落盘记录库（可选）：通过 {@code @Autowired(required = false)} 注入，避免改动构造函数签名、
     * 不影响现有 Web 层测试。为空时查询返回空、写操作不记日志（优雅降级）。
     */
    @Autowired(required = false)
    public void setRecordStore(RecordStore recordStore) {
        this.auditLogger.setRecordStore(recordStore);
    }

    public Map<String, Object> loadStatus() {
        return observability.loadStatus();
    }

    public String discoveryType() {
        return observability.discoveryType();
    }

    /** 读取 Gateway 路由表及当前版本号（原样透传，前端要 revision 才能安全提交）。 */
    public Map<String, Object> routesState() {
        try {
            JsonNode node = httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.ROUTES);
            return JsonCodec.parseObjectMap(node.toString());
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 路由失败: " + ex.getMessage(), ex);
        }
    }

    public Map<String, Object> routeInstanceIsolations() {
        try {
            List<Map<String, Object>> rows = new ArrayList<>();
            int offset = 0;
            int total = 0;
            do {
                String path = ManageApiPaths.ROUTE_INSTANCE_ISOLATIONS
                        + "?offset=" + offset + "&limit=" + ISOLATION_PAGE_LIMIT;
                JsonNode node = httpClient.getJson(properties.getGatewayUrl(), path);
                Map<String, Object> page = JsonCodec.parseObjectMap(node.toString());
                appendStringKeyRows(page.get("isolations"), rows);
                total = page.get("total") instanceof Number number ? number.intValue() : rows.size();
                offset = rows.size();
            } while (offset < total && !rows.isEmpty());
            return Map.of("isolations", List.copyOf(rows), "total", total, "durable", true);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 实例隔离状态失败: " + ex.getMessage(), ex);
        }
    }

    public Map<String, Object> changeRouteInstanceIsolation(Map<String, Object> body) {
        String routeId = String.valueOf(body.getOrDefault("routeId", ""));
        String instanceId = String.valueOf(body.getOrDefault("instanceId", ""));
        body.putIfAbsent("source", "MANUAL");
        try {
            Map<String, Object> result = httpClient.postJson(
                    properties.getGatewayUrl(),
                    ManageApiPaths.ROUTE_INSTANCE_ISOLATIONS,
                    body);
            String detail = body.getOrDefault("operation", "") + ":" + result.get("status");
            auditLogger.recordOperation(
                    RecordType.CONFIG_CHANGE, "routeInstanceIsolation", routeId, instanceId, detail);
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "routeInstanceIsolation", routeId, instanceId, "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "routeInstanceIsolation", routeId, instanceId, "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 实例隔离接口失败", ex);
        }
    }

    /** 只要路由行，给 Agent 只读适配器用。 */
    public List<Map<String, Object>> listRoutes() {
        Object rows = routesState().get("routes");
        if (!(rows instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>(list.size());
        appendStringKeyRows(list, result);
        return result;
    }

    /**
     * 新增或更新路由，revision 冲突时透传 409，不自动重试。
     * 优先使用调用方的 operationId，未提供时生成。
     */
    public Map<String, Object> saveRoute(Map<String, Object> route) {
        Map<String, Object> payload = new LinkedHashMap<>(route);
        payload.putIfAbsent(ManageApiPaths.PARAM_OPERATION_ID, UUID.randomUUID().toString());
        String routeId = String.valueOf(route.getOrDefault("businessPrefix", ""));
        try {
            Map<String, Object> result = httpClient.postJson(
                    properties.getGatewayUrl(), ManageApiPaths.ROUTES, payload);
            auditLogger.recordOperation(RecordType.CONFIG_CHANGE, "saveRoute", routeId, "", "ok");
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(RecordType.ERROR, "saveRoute", routeId, "", "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(RecordType.ERROR, "saveRoute", routeId, "", "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 保存路由失败", ex);
        }
    }

    /** 校验并预览候选路由表的差异，不提交变更；失败原因透传。 */
    public Map<String, Object> previewRoutes(List<Map<String, Object>> routes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("routes", routes);
        try {
            return httpClient.postJson(
                    properties.getGatewayUrl(), ManageApiPaths.ROUTES_PREVIEW, payload);
        } catch (ManageApiCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ManageApiCallException(0, "调用 Gateway 预览路由失败", ex);
        }
    }

    /** 按 id/businessPrefix 删除路由，同样需要调用方带上读到的版本号。 */
    public Map<String, Object> deleteRoute(String idOrPrefix, int revision) {
        try {
            String encoded = URLEncoder.encode(idOrPrefix, StandardCharsets.UTF_8);
            String path = ManageApiPaths.ROUTES
                    + "?" + ManageApiPaths.PARAM_BUSINESS_PREFIX + "=" + encoded
                    + "&" + ManageApiPaths.PARAM_REVISION + "=" + revision
                    + "&" + ManageApiPaths.PARAM_OPERATION_ID + "=" + UUID.randomUUID();
            Map<String, Object> result = httpClient.delete(properties.getGatewayUrl(), path);
            auditLogger.recordOperation(RecordType.CONFIG_CHANGE, "deleteRoute", idOrPrefix, "", "ok");
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "deleteRoute", idOrPrefix, "", "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "deleteRoute", idOrPrefix, "", "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 删除路由失败", ex);
        }
    }

    /** 按 operationId 查询写操作结果；管理口不可达时抛出异常。 */
    public Map<String, Object> routeOperation(String operationId) {
        requireOperationId(operationId);
        try {
            String path = ManageApiPaths.ROUTES_OPERATIONS
                    + URLEncoder.encode(operationId, StandardCharsets.UTF_8);
            JsonNode node = httpClient.getJson(properties.getGatewayUrl(), path);
            return JsonCodec.parseObjectMap(node.toString());
        } catch (ManageApiCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 操作记录失败: " + ex.getMessage(), ex);
        }
    }

    /** Submit one allowlisted Gateway config action. The caller must persist operationId before calling. */
    public Map<String, Object> executeGatewayConfigAction(
            String operationId,
            String key,
            String expectedValue,
            String desiredValue) {
        requireOperationId(operationId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ManageApiPaths.PARAM_OPERATION_ID, operationId);
        body.put("key", key);
        body.put("expectedValue", expectedValue);
        body.put("desiredValue", desiredValue);
        try {
            return httpClient.postJson(properties.getGatewayUrl(), ManageApiPaths.CONFIG_ACTIONS, body);
        } catch (ManageApiCallException ex) {
            throw ex;
        } catch (Exception ex) {
            // A timeout may happen after Gateway persisted intent or changed the config. Preserve unknown outcome.
            throw new ManageApiCallException(0, "调用 Gateway 配置动作失败；请使用原 operationId 回查", ex);
        }
    }

    /** Read a config action receipt without retrying or replaying the write. */
    public Map<String, Object> gatewayConfigAction(String operationId) {
        requireOperationId(operationId);
        try {
            String path = ManageApiPaths.CONFIG_ACTIONS + "/"
                    + URLEncoder.encode(operationId, StandardCharsets.UTF_8);
            JsonNode node = httpClient.getJson(properties.getGatewayUrl(), path);
            return JsonCodec.parseObjectMap(node.toString());
        } catch (ManageApiCallException ex) {
            if (ex.statusCode() == 404) {
                return Map.of(
                        ManageApiPaths.PARAM_OPERATION_ID, operationId,
                        "status", "UNKNOWN",
                        "notFound", true);
            }
            throw ex;
        } catch (Exception ex) {
            throw new ManageApiCallException(0, "读取 Gateway 配置动作回执失败", ex);
        }
    }

    /**
     * 调整单个版本目标的权重，通过整表提交和 revision 乐观锁更新。
     * @param body routeId、serviceName、group、weight 和 revision
     */
    public Map<String, Object> adjustTargetWeight(Map<String, Object> body) {
        Map<String, Object> payload = new LinkedHashMap<>(body);
        payload.putIfAbsent(ManageApiPaths.PARAM_OPERATION_ID, UUID.randomUUID().toString());
        String routeId = String.valueOf(body.getOrDefault("routeId", ""));
        String serviceName = String.valueOf(body.getOrDefault("serviceName", ""));
        try {
            Map<String, Object> result = httpClient.postJson(
                    properties.getGatewayUrl(), ManageApiPaths.ROUTES_TARGET_WEIGHT, payload);
            auditLogger.recordOperation(
                    RecordType.CONFIG_CHANGE,
                    "adjustTargetWeight",
                    routeId,
                    serviceName,
                    "weight=" + body.get("weight"));
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "adjustTargetWeight", routeId, serviceName, "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "adjustTargetWeight", routeId, serviceName, "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 调整版本权重失败", ex);
        }
    }

    /**
     * 将历史路由快照应用为新版本。
     * @param body toRevision 和当前 revision
     */
    public Map<String, Object> rollbackRoutes(Map<String, Object> body) {
        Map<String, Object> payload = new LinkedHashMap<>(body);
        payload.putIfAbsent(ManageApiPaths.PARAM_OPERATION_ID, UUID.randomUUID().toString());
        String toRevision = String.valueOf(body.getOrDefault("toRevision", ""));
        try {
            Map<String, Object> result = httpClient.postJson(
                    properties.getGatewayUrl(), ManageApiPaths.ROUTES_ROLLBACK, payload);
            auditLogger.recordOperation(
                    RecordType.ROLLBACK, "rollbackRoutes", "", "", "toRevision=" + toRevision);
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "rollbackRoutes", "", "", "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "rollbackRoutes", "", "", "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 回滚路由失败", ex);
        }
    }

    /** 读取 Gateway 已注册插件目录、可复用模板及各路由插件生效摘要。 */
    public Map<String, Object> loadPlugins() {
        try {
            JsonNode node = httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.PLUGINS);
            return JsonCodec.parseObjectMap(node.toString());
        } catch (ManageApiCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 插件目录失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 原子热更新单条路由的插件编排配置，revision 冲突时透传 409。
     * @param body 包含 routeId/businessPrefix、revision、可选 operationId/pluginConfigId/plugins
     */
    public Map<String, Object> updateRoutePlugins(Map<String, Object> body) {
        Checks.isNotNull(body, () -> new IllegalArgumentException("请求体不能为空"));
        String routeKey = resolveRouteKey(body);
        Checks.isTrue(!routeKey.isBlank(), () -> new IllegalArgumentException("需要 routeId 或 businessPrefix"));
        requireValidRevision(body.get(ManageApiPaths.PARAM_REVISION));

        Map<String, Object> payload = new LinkedHashMap<>(body);
        if (textValue(payload.get(ManageApiPaths.PARAM_OPERATION_ID)).isBlank()) {
            payload.put(ManageApiPaths.PARAM_OPERATION_ID, UUID.randomUUID().toString());
        }
        String templateId = textValue(payload.get("pluginConfigId"));
        int pluginCount = payload.get("plugins") instanceof Map<?, ?> map ? map.size() : 0;
        String detail = "plugins=" + pluginCount + (templateId.isEmpty() ? "" : ",template=" + templateId);

        try {
            Map<String, Object> result = httpClient.putJson(
                    properties.getGatewayUrl(), ManageApiPaths.ROUTES_PLUGINS, payload);
            auditLogger.recordOperation(
                    RecordType.CONFIG_CHANGE, "updateRoutePlugins", routeKey, templateId, detail);
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "updateRoutePlugins", routeKey, templateId, "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "updateRoutePlugins", routeKey, templateId, "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 更新路由插件失败", ex);
        }
    }

    /** 读取 Gateway 当前可复用命名插件组合模板（pluginConfigs）。 */
    public Map<String, Object> loadPluginConfigs() {
        try {
            JsonNode node = httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.PLUGIN_CONFIGS);
            return JsonCodec.parseObjectMap(node.toString());
        } catch (ManageApiCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 插件组合模板失败: " + ex.getMessage(), ex);
        }
    }

    /** 原子热更新 Gateway 可复用命名插件组合模板并记录配置变更审计。 */
    public Map<String, Object> updatePluginConfigs(Map<String, Object> body) {
        Checks.isNotNull(body, () -> new IllegalArgumentException("请求体不能为空"));
        Object rawTemplates = body.containsKey("pluginConfigs") ? body.get("pluginConfigs") : body;
        int templateCount = rawTemplates instanceof Map<?, ?> map ? map.size() : 0;
        try {
            Map<String, Object> result = httpClient.putJson(
                    properties.getGatewayUrl(), ManageApiPaths.PLUGIN_CONFIGS, body);
            auditLogger.recordOperation(
                    RecordType.CONFIG_CHANGE, "updatePluginConfigs", "plugin-configs", "", "count=" + templateCount);
            return result;
        } catch (ManageApiCallException ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "updatePluginConfigs", "plugin-configs", "", "FAILED:" + ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            auditLogger.recordOperation(
                    RecordType.ERROR, "updatePluginConfigs", "plugin-configs", "", "FAILED:" + ex.getMessage());
            throw new ManageApiCallException(0, "调用 Gateway 更新插件组合模板失败", ex);
        }
    }

    public List<Map<String, Object>> listInstances() {
        return observability.listInstances();
    }

    public List<Map<String, Object>> listConfigs() {
        return observability.listConfigs();
    }

    /** 读取 Gateway / Nameserver 轻量实时快照，给仪表盘 1 秒轮询。 */
    public Map<String, Object> loadLive(int rangeSeconds) {
        return observability.loadLive(rangeSeconds);
    }

    /** 读取 Gateway 指标快照（/api/metrics）。 */
    public JsonNode loadMetrics() {
        return observability.loadMetrics();
    }

    /**
     * 读取路由的上游实例观测，支持 60/300 秒窗口。
     * 未知路由或无转发记录返回空 rows。
     */
    public JsonNode loadRouteUpstreams(String routeId, int rangeSeconds) {
        return observability.loadRouteUpstreams(routeId, rangeSeconds);
    }

    public JsonNode loadRouteWindow(String routeId, long fromMillis, long toMillis) {
        return observability.loadRouteWindow(routeId, fromMillis, toMillis);
    }

    /** 读取 Gateway 指标自洽校验结果（/api/selfcheck）。 */
    public JsonNode loadSelfcheck() {
        return observability.loadSelfcheck();
    }

    /** 读取 Nameserver 指标快照（注册概况 + 生命周期计数 + TCP 连接 + JVM）。 */
    public JsonNode loadNameserverMetrics() {
        return observability.loadNameserverMetrics();
    }

    /** 读取 Nameserver 最近事件列表（注册/注销/剔除/标不健康/推送）。 */
    public List<Map<String, Object>> loadEvents() {
        return observability.loadEvents();
    }

    /** 读取 Gateway 请求链路时间线（支持 traceId/path/slow 过滤）。 */
    public JsonNode loadTraces(Map<String, String> params) {
        return observability.loadTraces(params);
    }

    public ConfigUpdateResult updateConfig(String component, String key, String value) {
        String baseUrl = resolveBaseUrl(component);
        try {
            Map<String, Object> payload = httpClient.postConfig(baseUrl, key, value);
            String message = payload.get("message") == null
                    ? "已提交"
                    : String.valueOf(payload.get("message"));
            return new ConfigUpdateResult(component, payload, message);
        } catch (Exception ex) {
            String message = ex.getMessage() == null ? "更新失败" : ex.getMessage();
            throw new IllegalArgumentException(message, ex);
        }
    }

    /**
     * 区间查询落盘记录（配置变更/回滚/部署/实例事件等证据）。
     * recordStore 为空时返回空列表（优雅降级，不影响页面其余功能）。
     */
    public List<Map<String, Object>> queryLogs(
            String target,
            Long from,
            Long to,
            List<String> types,
            int limit) {
        return auditLogger.queryLogs(target, from, to, types, limit);
    }

    private String resolveBaseUrl(String component) {
        return switch (RoverComponent.from(component)) {
            case GATEWAY -> properties.getGatewayUrl();
            case NAMESERVER -> properties.getNameserverManageUrl();
        };
    }

    private static void requireOperationId(String operationId) {
        Checks.isTrue(
                operationId != null && !operationId.isBlank(),
                () -> new IllegalArgumentException("需要 operationId"));
    }

    private static String resolveRouteKey(Map<String, Object> body) {
        String routeId = textValue(body.get(ManageApiPaths.PARAM_ROUTE_ID));
        if (!routeId.isBlank()) {
            return routeId;
        }
        return textValue(body.get(ManageApiPaths.PARAM_BUSINESS_PREFIX));
    }

    private static void requireValidRevision(Object rawRevision) {
        Checks.isNotNull(rawRevision, () -> new IllegalArgumentException("需要有效的 revision"));
        if (rawRevision instanceof Integer || rawRevision instanceof Long) {
            long value = ((Number) rawRevision).longValue();
            Checks.isTrue(value >= 0 && value <= Integer.MAX_VALUE,
                    () -> new IllegalArgumentException("revision 必须为非负整数"));
            return;
        }
        if (rawRevision instanceof String text && !text.isBlank()) {
            try {
                int parsed = Integer.parseInt(text.strip());
                Checks.isTrue(parsed >= 0, () -> new IllegalArgumentException("revision 必须为非负整数"));
                return;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("revision 必须为非负整数", ex);
            }
        }
        throw new IllegalArgumentException("revision 必须为非负整数");
    }

    private static String textValue(Object raw) {
        return raw == null ? "" : String.valueOf(raw).strip();
    }

    private static void appendStringKeyRows(Object rawItems, List<Map<String, Object>> target) {
        if (!(rawItems instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> row = new LinkedHashMap<>();
                map.forEach((key, value) -> row.put(String.valueOf(key), value));
                target.add(row);
            }
        }
    }
}
