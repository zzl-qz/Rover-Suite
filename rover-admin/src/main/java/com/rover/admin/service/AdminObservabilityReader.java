package com.rover.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.rover.admin.client.ManageHttpClient;
import com.rover.admin.config.AdminProperties;
import com.rover.common.config.ConfigApplyMode;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.constants.RoverComponent;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;

/**
 * 聚合读取 Gateway / Nameserver 的只读观测数据：组件状态、实时指标、路由指标、链路、实例、事件与配置清单。
 */
@Slf4j
final class AdminObservabilityReader {

    /** Gateway 状态接口缺失 discoveryType 字段时的默认展示值 */
    private static final String DISCOVERY_TYPE_STATIC = "STATIC";
    /** 无法获取状态时展示为未知 */
    private static final String DISCOVERY_TYPE_UNKNOWN = "UNKNOWN";

    private final ManageHttpClient httpClient;
    private final AdminProperties properties;

    AdminObservabilityReader(ManageHttpClient httpClient, AdminProperties properties) {
        this.httpClient = httpClient;
        this.properties = properties;
    }

    Map<String, Object> loadStatus() {
        CompletableFuture<Map<String, Object>> gateway = CompletableFuture.supplyAsync(
                () -> fetchStatus(properties.getGatewayUrl(), RoverComponent.GATEWAY));
        CompletableFuture<Map<String, Object>> nameserver = CompletableFuture.supplyAsync(
                () -> fetchStatus(properties.getNameserverManageUrl(), RoverComponent.NAMESERVER));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(RoverComponent.GATEWAY.id(), gateway.join());
        result.put(RoverComponent.NAMESERVER.id(), nameserver.join());
        return result;
    }

    String discoveryType() {
        try {
            JsonNode status = httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.STATUS);
            return status.path("discoveryType").asText(DISCOVERY_TYPE_STATIC);
        } catch (Exception ex) {
            log.warn("读取 Gateway discoveryType 失败", ex);
            return DISCOVERY_TYPE_UNKNOWN;
        }
    }

    List<Map<String, Object>> listInstances() {
        try {
            return httpClient.getList(properties.getNameserverManageUrl(), ManageApiPaths.INSTANCES);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Nameserver 实例失败: " + ex.getMessage(), ex);
        }
    }

    List<Map<String, Object>> listConfigs() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.addAll(fetchConfigs(RoverComponent.GATEWAY, properties.getGatewayUrl()));
        items.addAll(fetchConfigs(RoverComponent.NAMESERVER, properties.getNameserverManageUrl()));
        return items;
    }

    Map<String, Object> loadLive(int rangeSeconds) {
        int range = ManageApiPaths.clampLiveRange(String.valueOf(rangeSeconds));
        String query = "?" + ManageApiPaths.PARAM_RANGE + "=" + range;
        CompletableFuture<JsonNode> gateway = CompletableFuture.supplyAsync(
                () -> safeLive(properties.getGatewayUrl(), ManageApiPaths.METRICS_LIVE + query));
        CompletableFuture<JsonNode> nameserver = CompletableFuture.supplyAsync(
                () -> safeLive(properties.getNameserverManageUrl(), ManageApiPaths.METRICS_LIVE + query));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("serverTimeMillis", System.currentTimeMillis());
        result.put("rangeSeconds", range);
        result.put(RoverComponent.GATEWAY.id(), gateway.join());
        result.put(RoverComponent.NAMESERVER.id(), nameserver.join());
        return result;
    }

    JsonNode loadMetrics() {
        try {
            return httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.METRICS);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 指标失败: " + ex.getMessage(), ex);
        }
    }

    JsonNode loadRouteUpstreams(String routeId, int rangeSeconds) {
        try {
            int range = ManageApiPaths.clampLiveRange(String.valueOf(rangeSeconds));
            String encodedRouteId = URLEncoder.encode(routeId == null ? "" : routeId, StandardCharsets.UTF_8);
            String path = ManageApiPaths.METRICS_ROUTES
                    + "?" + ManageApiPaths.PARAM_ROUTE_ID + "=" + encodedRouteId
                    + "&" + ManageApiPaths.PARAM_RANGE + "=" + range;
            return httpClient.getJson(properties.getGatewayUrl(), path);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 按上游实例指标失败: " + ex.getMessage(), ex);
        }
    }

    JsonNode loadRouteWindow(String routeId, long fromMillis, long toMillis) {
        try {
            String encodedRouteId = URLEncoder.encode(routeId == null ? "" : routeId, StandardCharsets.UTF_8);
            String path = ManageApiPaths.METRICS_ROUTES
                    + "?routeId=" + encodedRouteId
                    + "&fromMillis=" + fromMillis
                    + "&toMillis=" + toMillis;
            return httpClient.getJson(properties.getGatewayUrl(), path);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Gateway 历史最终响应窗口失败", ex);
        }
    }

    JsonNode loadSelfcheck() {
        try {
            return httpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.METRICS_SELFCHECK);
        } catch (Exception ex) {
            throw new IllegalStateException("读取指标自洽校验失败: " + ex.getMessage(), ex);
        }
    }

    JsonNode loadNameserverMetrics() {
        try {
            return httpClient.getJson(properties.getNameserverManageUrl(), ManageApiPaths.METRICS);
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Nameserver 指标失败: " + ex.getMessage(), ex);
        }
    }

    List<Map<String, Object>> loadEvents() {
        try {
            List<Map<String, Object>> events = new ArrayList<>(
                    httpClient.getList(properties.getNameserverManageUrl(), ManageApiPaths.EVENTS));
            // 防御性按时间戳倒序排列，避免下游环形缓冲首条落为最旧事件导致列表首行错乱。
            events.sort(Comparator.comparingLong(AdminObservabilityReader::eventTimestampMillis).reversed());
            return events;
        } catch (Exception ex) {
            throw new IllegalStateException("读取 Nameserver 事件失败: " + ex.getMessage(), ex);
        }
    }

    private static long eventTimestampMillis(Map<String, Object> event) {
        if (event == null) {
            return Long.MIN_VALUE;
        }
        Object raw = event.get("timestampMillis");
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.strip());
            } catch (NumberFormatException ignored) {
                return Long.MIN_VALUE;
            }
        }
        return Long.MIN_VALUE;
    }

    JsonNode loadTraces(Map<String, String> params) {
        try {
            StringBuilder path = new StringBuilder(ManageApiPaths.TRACES);
            List<String> query = new ArrayList<>();
            params.forEach((key, value) -> {
                if (value != null && !value.isBlank()) {
                    query.add(key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
                }
            });
            if (!query.isEmpty()) {
                path.append('?').append(String.join("&", query));
            }
            return httpClient.getJson(properties.getGatewayUrl(), path.toString());
        } catch (Exception ex) {
            throw new IllegalStateException("读取请求链路失败: " + ex.getMessage(), ex);
        }
    }

    private JsonNode safeLive(String baseUrl, String path) {
        try {
            return httpClient.getJson(baseUrl, path);
        } catch (Exception ex) {
            log.warn("读取 live 指标失败: url={} path={}", baseUrl, path, ex);
            return JsonNodeFactory.instance.objectNode()
                    .put("error", "读取失败")
                    .put("reachable", false);
        }
    }

    private Map<String, Object> fetchStatus(String baseUrl, RoverComponent component) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("label", component.displayName());
        status.put("baseUrl", baseUrl);
        try {
            JsonNode node = httpClient.getJson(baseUrl, ManageApiPaths.STATUS);
            status.put("reachable", true);
            status.put("data", node);
            status.put("error", "");
        } catch (Exception ex) {
            log.warn("读取组件状态失败: component={}, baseUrl={}", component.id(), baseUrl, ex);
            status.put("reachable", false);
            status.put("data", null);
            status.put("error", "不可达");
        }
        return status;
    }

    private List<Map<String, Object>> fetchConfigs(RoverComponent component, String baseUrl) {
        try {
            List<Map<String, Object>> configs = httpClient.getList(baseUrl, ManageApiPaths.CONFIGS);
            for (Map<String, Object> item : configs) {
                item.put("component", component.id());
            }
            return configs;
        } catch (Exception ex) {
            log.warn("读取配置列表失败: component={}", component.id(), ex);
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("component", component.id());
            error.put("key", component.id() + ".*");
            error.put("description", "读取失败");
            error.put("value", "");
            error.put("defaultValue", "");
            error.put("applyMode", ConfigApplyMode.HOT_RELOAD.name());
            error.put("hotReloadable", false);
            error.put("error", true);
            return List.of(error);
        }
    }
}
