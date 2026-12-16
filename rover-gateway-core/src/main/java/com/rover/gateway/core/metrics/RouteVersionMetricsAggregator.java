package com.rover.gateway.core.metrics;

import com.rover.gateway.core.metrics.MetricsRegistry.RouteMetrics;
import com.rover.gateway.core.metrics.MetricsRegistry.UpstreamMetrics;
import com.rover.gateway.core.route.RouteTarget;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 路由 × 实例 与 路由 × 版本维度的窗口观测聚合器。
 */
final class RouteVersionMetricsAggregator {

    private static final String MIXED_GROUP = "__mixed__";
    private static final String P95_LEGACY_METHOD = "MAX_INSTANCE_RESERVOIR_P95_LEGACY";

    private RouteVersionMetricsAggregator() {
    }

    /** 指定路由下各上游实例的窗口观测；路由未知或窗口内无转发记录时返回空列表。 */
    static List<Map<String, Object>> routeUpstreamRows(
            Map<String, RouteMetrics> routes,
            String routeId,
            int rangeSeconds) {
        if (routeId == null || routeId.isBlank()) {
            return List.of();
        }
        RouteMetrics routeMetrics = routes.get(routeId);
        if (routeMetrics == null) {
            return List.of();
        }
        long nowSecond = System.currentTimeMillis() / 1000;
        int window = MetricsRegistry.clampRange(rangeSeconds);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, UpstreamMetrics> entry : routeMetrics.upstreamMetrics.entrySet()) {
            Map<String, Object> row = entry.getValue()
                    .windowSnapshot(routeId, entry.getKey(), nowSecond, window);
            // 只输出窗口内确实有转发记录的实例，避免把历史实例当作当前观测
            if (((Number) row.get("windowRequests")).longValue() > 0) {
                String group = routeMetrics.instanceGroups.getOrDefault(entry.getKey(), "");
                row.put("group", group);
                row.put("groupKnown", !MIXED_GROUP.equals(group));
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * 按版本聚合窗口观测：把「路由 × 实例」行按 group 汇总，并合并配置声明的版本目标，
     * 使「配置里声明了哪些版本」与「实际收到了哪些版本的流量」可以逐条核对。
     */
    static List<Map<String, Object>> routeVersionRows(
            Map<String, RouteMetrics> routes,
            String routeId,
            List<Map<String, Object>> instanceRows,
            List<RouteTarget> declared) {
        Map<String, Map<String, Object>> byGroup = new LinkedHashMap<>();
        for (RouteTarget target : declared) {
            Map<String, Object> row = byGroup.computeIfAbsent(
                    MetricsRegistry.normalizeGroup(target.group()),
                    RouteVersionMetricsAggregator::newVersionRow);
            row.put("declared", true);
            row.put("serviceName", target.serviceName());
            row.put("weight", target.weight());
        }
        for (Map<String, Object> instanceRow : instanceRows) {
            String group = MetricsRegistry.normalizeGroup((String) instanceRow.get("group"));
            Map<String, Object> row = byGroup.computeIfAbsent(
                    group, RouteVersionMetricsAggregator::newVersionRow);
            long requests = ((Number) instanceRow.getOrDefault("windowRequests", 0)).longValue();
            row.put("windowRequests", ((Number) row.get("windowRequests")).longValue() + requests);
            row.put("status5xx", ((Number) row.get("status5xx")).longValue() + status5xxOf(instanceRow));
            row.put("connectFail", ((Number) row.get("connectFail")).longValue()
                    + ((Number) instanceRow.getOrDefault("connectFail", 0)).longValue());
            row.put("timeout", ((Number) row.get("timeout")).longValue()
                    + ((Number) instanceRow.getOrDefault("timeout", 0)).longValue());
            double avgMillis = ((Number) instanceRow.getOrDefault("avgMillis", 0)).doubleValue();
            row.put("sumMillis", ((Number) row.get("sumMillis")).doubleValue() + avgMillis * requests);
            // 版本内多实例的 p95 取最大值，作为保守上界（不做跨实例样本合并）
            long instanceP95 = ((Number) instanceRow.getOrDefault("p95Millis", 0)).longValue();
            long maxP95 = Math.max(((Number) row.get("p95Millis")).longValue(), instanceP95);
            row.put("p95Millis", maxP95);
            row.put("maxInstanceP95Millis", maxP95);
            row.put("p95Method", P95_LEGACY_METHOD);
        }
        // 拒绝原因按版本归因：容量问题与上游 5xx 分开算
        RouteMetrics routeMetrics = routeId == null ? null : routes.get(routeId);
        if (routeMetrics != null) {
            mergeRejects(byGroup, routeMetrics.noUpstreamByGroup, "noUpstreamRejects");
            mergeRejects(byGroup, routeMetrics.circuitOpenByGroup, "circuitOpenRejects");
        }
        List<Map<String, Object>> rows = new ArrayList<>(byGroup.size());
        for (Map<String, Object> row : byGroup.values()) {
            long requests = ((Number) row.get("windowRequests")).longValue();
            double sumMillis = ((Number) row.remove("sumMillis")).doubleValue();
            long status5xx = ((Number) row.get("status5xx")).longValue();
            row.put("sampleSize", requests);
            row.put("sufficient", requests >= MetricsRegistry.MIN_VERSION_SAMPLE);
            row.put("errorRate", requests == 0
                    ? 0
                    : MetricsRegistry.round2(status5xx / (double) requests));
            row.put("avgMillis", requests == 0 ? 0 : MetricsRegistry.round2(sumMillis / requests));
            long capacity = ((Number) row.get("noUpstreamRejects")).longValue()
                    + ((Number) row.get("circuitOpenRejects")).longValue();
            row.put("capacityProblem", capacity > 0);
            rows.add(row);
        }
        rows.sort((a, b) -> {
            long diff = ((Number) b.get("windowRequests")).longValue()
                    - ((Number) a.get("windowRequests")).longValue();
            if (diff != 0) {
                return Long.signum(diff);
            }
            return ((String) a.get("group")).compareTo((String) b.get("group"));
        });
        return rows;
    }

    /** 版本行骨架：字段齐全，便于调用方直接读取而不必判空。 */
    private static Map<String, Object> newVersionRow(String group) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("group", group);
        row.put("declared", false);
        row.put("serviceName", null);
        row.put("weight", null);
        row.put("windowRequests", 0L);
        row.put("status5xx", 0L);
        row.put("connectFail", 0L);
        row.put("timeout", 0L);
        row.put("p95Millis", 0L);
        row.put("maxInstanceP95Millis", 0L);
        row.put("p95Method", P95_LEGACY_METHOD);
        row.put("rejectCountScope", "LIFETIME");
        row.put("noUpstreamRejects", 0L);
        row.put("circuitOpenRejects", 0L);
        row.put("sumMillis", 0.0);
        return row;
    }

    /** 把某版本维度的拒绝累计并入版本行；该版本没有流量行时也要建出来。 */
    private static void mergeRejects(
            Map<String, Map<String, Object>> byGroup,
            Map<String, LongAdder> rejects,
            String field) {
        for (Map.Entry<String, LongAdder> entry : rejects.entrySet()) {
            Map<String, Object> row = byGroup.computeIfAbsent(
                    entry.getKey(), RouteVersionMetricsAggregator::newVersionRow);
            row.put(field, ((Number) row.get(field)).longValue() + entry.getValue().sum());
        }
    }

    /** 取实例行的 status.5xx，兼容字段缺失。 */
    private static long status5xxOf(Map<String, Object> instanceRow) {
        Object status = instanceRow.get("status");
        if (status instanceof Map<?, ?> map && map.get("5xx") instanceof Number number) {
            return number.longValue();
        }
        return 0;
    }
}
