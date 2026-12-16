package com.rover.admin.agent.adapter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.admin.service.AdminConfigService;
import com.rover.agent.core.model.EvidenceQuality;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.MetricReadPort;
import com.rover.agent.core.port.SnapshotUnavailableException;
import com.rover.agent.core.snapshot.GatewayMetricSnapshot;
import com.rover.agent.core.snapshot.RouteUpstreamSnapshot;
import com.rover.agent.core.snapshot.RouteWindowSnapshot;
import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 从 Admin 管理口读取 Gateway 全局指标与「路由 × 上游实例」窗口观测。 */
@Component
public class AdminMetricReadAdapter implements MetricReadPort {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private static final List<String> REQUIRED_COUNTER_KEYS = List.of(
            "finalRequests",
            "final5xx",
            "upstream5xx",
            "gateway5xx",
            "incompleteResponses",
            "attemptCount",
            "latencySamples");

    private final AdminConfigService admin;

    public AdminMetricReadAdapter(AdminConfigService admin) {
        this.admin = admin;
    }

    @Override
    public RouteWindowSnapshot routeWindow(String routeId, int windowSeconds) {
        try {
            return decodeWindow(routeId, admin.loadRouteUpstreams(routeId, windowSeconds));
        } catch (SnapshotUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw AdminValues.unavailable("读取原生最终响应窗口失败", ex);
        }
    }

    @Override
    public RouteWindowSnapshot routeWindow(String routeId, TimeRange range) {
        try {
            JsonNode payload = admin.loadRouteWindow(routeId, range.fromMillis(), range.toMillis());
            return decodeWindow(routeId, payload);
        } catch (SnapshotUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw AdminValues.unavailable("读取历史最终响应窗口失败", ex);
        }
    }

    @Override
    public GatewayMetricSnapshot gatewayWindow(int windowSeconds) {
        try {
            JsonNode metrics = admin.loadMetrics();
            if (!metrics.path("enabled").asBoolean(false)) {
                throw new SnapshotUnavailableException("Gateway 指标采集未启用或状态未知");
            }
            Map<String, Object> snapshot = admin.loadLive(windowSeconds);
            JsonNode live = (JsonNode) snapshot.get("gateway");
            if (live == null || live.has("error")) {
                throw new SnapshotUnavailableException("Gateway live 数据不可用");
            }
            return new GatewayMetricSnapshot(
                    live.path("traffic").path("windowRequests").asLong(-1),
                    live.path("traffic").path("status").path("5xx").asLong(-1),
                    live.path("resources").path("rejects").path("noUpstream").asLong(-1),
                    System.currentTimeMillis());
        } catch (SnapshotUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw AdminValues.unavailable("读取 Gateway 指标失败", ex);
        }
    }

    /**
     * 读取路由的上游窗口观测；未知路由或无转发记录返回空列表。
     * 指标未启用或端点不可达时抛 {@link SnapshotUnavailableException}。
     */
    @Override
    public List<RouteUpstreamSnapshot> routeUpstreams(String routeId, int windowSeconds) {
        try {
            JsonNode payload = admin.loadRouteUpstreams(routeId, windowSeconds);
            if (!payload.path("enabled").asBoolean(true)) {
                throw new SnapshotUnavailableException("Gateway 指标采集未启用，无法读取按上游实例指标");
            }
            int window = payload.path("windowSeconds").asInt(windowSeconds);
            long observedAt = payload.path("observedAtMillis").asLong(System.currentTimeMillis());
            List<RouteUpstreamSnapshot> rows = new ArrayList<>();
            for (JsonNode row : payload.path("rows")) {
                // group 是版本归属：网关在每条实例行上都带了它（空串 = 无版本 / 默认组）。
                // 之前没有读，导致 Agent 只能说「某台机器有问题」而无法归因到具体版本。
                String group = row.path("groupKnown").asBoolean(true)
                        ? row.path("group").asText(RouteUpstreamSnapshot.NO_GROUP)
                        : "未知（旧接口按端点混合了多个版本）";
                rows.add(new RouteUpstreamSnapshot(
                        row.path("routeId").asText(routeId == null ? "" : routeId),
                        row.path("hostPort").asText(""),
                        group,
                        window,
                        row.path("windowRequests").asLong(0),
                        row.path("status").path("5xx").asLong(0),
                        row.path("connectFail").asLong(0),
                        row.path("timeout").asLong(0),
                        row.path("avgMillis").asDouble(0),
                        row.path("p95Millis").asLong(0),
                        observedAt));
            }
            return rows;
        } catch (SnapshotUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw AdminValues.unavailable("读取 Gateway 按上游实例指标失败", ex);
        }
    }

    private static RouteWindowSnapshot decodeWindow(String routeId, JsonNode payload) {
        try {
            JsonNode window = payload.path("routeWindow");
            boolean supported = payload.path("enabled").asBoolean(true)
                    && window.path("schemaVersion").asInt() == 1
                    && routeId.equals(window.path("routeId").asText())
                    && window.path("finalRequests").canConvertToLong()
                    && window.path("final5xx").canConvertToLong();
            if (!supported) {
                throw new SnapshotUnavailableException("Gateway 未提供有效的原生最终响应窗口，不能用旧上游统计替代");
            }

            long total = window.path("finalRequests").asLong();
            long errors = window.path("final5xx").asLong();
            validateWindowCounters(window, total, errors);
            validateLatencyHistogram(window, total);

            TimeRange requested = new TimeRange(
                    window.required("requestedFromMillis").asLong(),
                    window.required("requestedToMillis").asLong());
            TimeRange coverage = window.path("coverageFromMillis").isNull()
                    ? null
                    : new TimeRange(
                            window.required("coverageFromMillis").asLong(),
                            window.required("coverageToMillis").asLong());
            long observed = window.required("observedAtMillis").asLong();
            EvidenceQuality quality = EvidenceQuality.valueOf(window.required("qualityStatus").asText());
            validateCoverageAndQuality(requested, coverage, observed, quality, total);

            double coverageRatio = computeCoverageRatio(requested, coverage);
            List<String> limitations = new ArrayList<>();
            window.path("limitations").forEach(item -> limitations.add(item.asText()));
            Map<String, Object> facts = JSON.convertValue(window, MAP_TYPE);
            facts.put("coverageRatio", coverageRatio);
            return new RouteWindowSnapshot(
                    routeId,
                    requested,
                    coverage,
                    observed,
                    quality,
                    total,
                    errors,
                    window.required("samplingMode").asText(),
                    facts,
                    List.copyOf(limitations));
        } catch (SnapshotUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            throw AdminValues.unavailable("读取原生最终响应窗口失败", ex);
        }
    }

    private static void validateWindowCounters(JsonNode window, long total, long errors) {
        Checks.isTrue(
                total >= 0 && errors >= 0 && errors <= total,
                () -> new IllegalArgumentException("窗口计数不一致"));
        for (String key : REQUIRED_COUNTER_KEYS) {
            JsonNode node = window.path(key);
            boolean validCounter = node.isIntegralNumber()
                    && node.canConvertToLong()
                    && node.asLong() >= 0;
            Checks.isTrue(validCounter, () -> new IllegalArgumentException("窗口缺失有效计数：" + key));
        }
        boolean consistent = window.path("upstream5xx").asLong() <= errors - window.path("gateway5xx").asLong()
                && window.path("incompleteResponses").asLong() <= total
                && window.path("latencySamples").asLong() == total
                && "ALL_FINAL_REQUESTS".equals(window.path("samplingMode").asText())
                && "HISTOGRAM_UPPER_BOUND".equals(window.path("p95Method").asText());
        Checks.isTrue(consistent, () -> new IllegalArgumentException("窗口来源或计数口径不一致"));
    }

    private static void validateLatencyHistogram(JsonNode window, long total) {
        JsonNode buckets = window.path("latencyBucketCounts");
        JsonNode bounds = window.path("latencyBucketUpperBoundsMillis");
        Checks.isTrue(
                buckets.isArray() && !buckets.isEmpty() && buckets.size() == bounds.size(),
                () -> new IllegalArgumentException("窗口直方图缺失"));
        long samples = 0;
        long previous = -1;
        for (int index = 0; index < buckets.size(); index++) {
            JsonNode bucket = buckets.get(index);
            JsonNode bound = bounds.get(index);
            boolean validBucket = bucket.isIntegralNumber()
                    && bucket.asLong() >= 0
                    && bound.isIntegralNumber()
                    && bound.asLong() > previous;
            Checks.isTrue(validBucket, () -> new IllegalArgumentException("窗口直方图无效"));
            samples = Math.addExact(samples, bucket.asLong());
            previous = bound.asLong();
        }
        Checks.isTrue(samples == total, () -> new IllegalArgumentException("直方图样本与请求数不一致"));
    }

    private static void validateCoverageAndQuality(
            TimeRange requested,
            TimeRange coverage,
            long observed,
            EvidenceQuality quality,
            long total) {
        if (coverage != null) {
            boolean coverageValid = coverage.fromMillis() >= requested.fromMillis()
                    && coverage.toMillis() <= requested.toMillis()
                    && observed >= coverage.toMillis();
            Checks.isTrue(coverageValid, () -> new IllegalArgumentException("窗口覆盖不一致"));
        }
        if (coverage == null && quality != EvidenceQuality.OUT_OF_RANGE) {
            throw new IllegalArgumentException("缺失覆盖范围不能声明数据可用");
        }
        boolean invalidQuality = (quality == EvidenceQuality.EMPTY && total != 0)
                || (quality == EvidenceQuality.OUT_OF_RANGE && (total != 0 || coverage != null))
                || (quality == EvidenceQuality.AVAILABLE && !requested.equals(coverage));
        Checks.isTrue(!invalidQuality, () -> new IllegalArgumentException("窗口质量声明与覆盖不一致"));
    }

    private static double computeCoverageRatio(TimeRange requested, TimeRange coverage) {
        if (coverage == null || requested.toMillis() <= requested.fromMillis()) {
            return 0.0;
        }
        double covered = coverage.toMillis() - coverage.fromMillis();
        double span = requested.toMillis() - requested.fromMillis();
        return Math.min(1.0, Math.max(0.0, covered / span));
    }
}
