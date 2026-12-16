package com.rover.agent.core.capability;

import com.rover.agent.core.investigation.EvidenceNarration;
import com.rover.agent.core.investigation.EvidenceNarrator;
import com.rover.agent.core.investigation.RouteMatcher;
import com.rover.agent.core.model.Evidence;
import com.rover.agent.core.model.EvidenceEnvelope;
import com.rover.agent.core.model.EvidenceQuality;
import com.rover.agent.core.model.EvidenceType;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.MetricReadPort;
import com.rover.agent.core.port.RouteReadPort;
import com.rover.agent.core.port.TraceReadPort;
import com.rover.agent.core.snapshot.GatewayMetricSnapshot;
import com.rover.agent.core.snapshot.RouteSnapshot;
import com.rover.agent.core.snapshot.RouteUpstreamSnapshot;
import com.rover.agent.core.snapshot.TraceObservation;
import com.rover.agent.core.snapshot.TraceRow;
import com.rover.agent.core.snapshot.TraceSnapshot;
import com.rover.agent.core.snapshot.TraceWindowStatistics;
import com.rover.agent.core.util.Texts;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 指标与追踪只读能力执行器：全局实时指标、路由最终响应窗口、按上游实例窗口观测与抽样追踪。
 */
final class ObservabilityCapabilityReader {

    private static final Logger log = LoggerFactory.getLogger(ObservabilityCapabilityReader.class);

    /** 单条「路由 × 上游实例」能力最多列举的实例证据条数：证据要能复核，但不能把结论塞满。 */
    private static final int MAX_UPSTREAM_EVIDENCE = 10;

    private static final String SOURCE_METRICS = "Gateway 实时指标";
    private static final String SOURCE_UPSTREAM_METRICS_ID = "gateway.route-upstreams";
    private static final String SOURCE_TRACES = "Gateway 抽样追踪";

    private final RouteReadPort routes;
    private final MetricReadPort metrics;
    private final TraceReadPort traces;

    ObservabilityCapabilityReader(RouteReadPort routes, MetricReadPort metrics, TraceReadPort traces) {
        this.routes = routes;
        this.metrics = metrics;
        this.traces = traces;
    }

    /**
     * 读取全局指标和路由的上游实例观测；缺少路由时补做匹配。
     * 路由不可用时记录判断边界，保留全局指标。
     */
    CapabilityResult readMetrics(AgentCapability capability, CapabilityDescriptor descriptor,
                                 RouteSnapshot route, String lookup, String taskId) {
        long observedAt = System.currentTimeMillis();
        List<Evidence> evidence = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        GatewayMetricSnapshot metric = null;
        boolean[] retryable = {false};
        try {
            metric = metrics.gatewayWindow(CapabilityExecutor.METRIC_WINDOW_SECONDS);
        } catch (Exception ex) {
            log.warn("Agent 读取指标失败", ex);
            limitations.add(EvidenceNarrator.metricsUnavailable());
            retryable[0] |= CapabilityResult.transientFailure(ex);
        }
        if (metric != null) {
            EvidenceNarration narration = EvidenceNarrator.metrics(metric);
            evidence.add(Evidence.of(taskId, EvidenceType.METRIC, SOURCE_METRICS, "最近一分钟流量",
                    narration.detail(), "/api/live?range=" + CapabilityExecutor.METRIC_WINDOW_SECONDS,
                    CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt));
            limitations.addAll(narration.limitations());
        }

        String routeId = resolveRouteId(route, lookup, limitations);
        List<RouteUpstreamSnapshot> upstreams = List.of();
        if (!routeId.isBlank()) {
            readFinalWindow(routeId, taskId, evidence, limitations, TimeRange.unspecified(), retryable);
            upstreams = readRouteUpstreams(routeId, taskId, observedAt, evidence, limitations, retryable);
        }
        return CapabilityResult.success(capability, descriptor, evidence, limitations)
                .withMetric(metric)
                .withRouteUpstreams(upstreams)
                .retryable(retryable[0]);
    }

    CapabilityResult readHistoricalWindow(AgentCapability capability, CapabilityDescriptor descriptor,
                                          RouteSnapshot route, String lookup, String taskId, TimeRange range) {
        List<Evidence> evidence = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        String routeId = resolveRouteId(route, lookup, limitations);
        if (routeId.isBlank()) {
            return CapabilityResult.failed(capability, descriptor, "缺少明确路由标识，不能回溯最终响应窗口。");
        }
        boolean[] retryable = {false};
        readFinalWindow(routeId, taskId, evidence, limitations, range, retryable);
        limitations.add("路由标识通过当前路径配置定位；请求时身份以窗口维度与追踪中的 UID 为准，不能据当前配置重建历史路由映射。");
        return CapabilityResult.success(capability, descriptor, evidence, limitations)
                .retryable(retryable[0]);
    }

    CapabilityResult readTraces(AgentCapability capability, CapabilityDescriptor descriptor,
                                String path, String taskId, TimeRange range) {
        if (path.isBlank()) {
            return CapabilityResult.failed(capability, descriptor, "缺少可调查的请求路径，无法读取追踪数据。");
        }
        try {
            TraceSnapshot snapshot = traces.byPath(path);
            if (!range.isUnspecified() && snapshot.rows() != null) {
                List<TraceRow> filteredRows = snapshot.rows().stream()
                        .filter(row -> row != null && range.contains(row.startMillis()))
                        .toList();
                snapshot = snapshot.filtered(filteredRows);
            }
            EvidenceNarration narration = EvidenceNarrator.traces(snapshot, path, range);
            long observedAt = System.currentTimeMillis();
            Evidence evidence = Evidence.of(taskId, EvidenceType.TRACE, SOURCE_TRACES, "路径追踪记录",
                    narration.detail(),
                    "/api/traces?path=" + CapabilityEvidenceSupport.urlEncode(path),
                    CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt)
                    .withEnvelope(traceEnvelope(snapshot, path, range, narration));
            return CapabilityResult.success(capability, descriptor, List.of(evidence), narration.limitations())
                    .withTraces(snapshot);
        } catch (Exception ex) {
            log.warn("Agent 读取追踪失败", ex);
            return CapabilityResult.failed(capability, descriptor, EvidenceNarrator.tracesUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
    }

    /** 本次指标证据要归因到哪条路由：优先用已读到的路由事实，其次按路径补一次匹配。 */
    private String resolveRouteId(RouteSnapshot route, String lookup, List<String> limitations) {
        if (route != null && !Texts.orEmpty(route.routeId()).isBlank()) {
            return Texts.orEmpty(route.routeId());
        }
        if (lookup == null || lookup.isBlank()) {
            return "";
        }
        try {
            RouteSnapshot matched = RouteMatcher.match(routes.routes(), lookup);
            return matched == null ? "" : Texts.orEmpty(matched.routeId());
        } catch (Exception ex) {
            log.warn("Agent 按路径补匹配路由失败", ex);
            limitations.add(EvidenceNarrator.routeUnavailable());
            return "";
        }
    }

    private void readFinalWindow(String routeId, String taskId, List<Evidence> evidence,
                                 List<String> limitations, TimeRange range, boolean[] retryable) {
        long at = System.currentTimeMillis();
        String rangeQuery = range.isUnspecified()
                ? "&range=" + CapabilityExecutor.METRIC_WINDOW_SECONDS
                : "&fromMillis=" + range.fromMillis() + "&toMillis=" + range.toMillis();
        String query = "/api/metrics/routes?routeId=" + CapabilityEvidenceSupport.urlEncode(routeId) + rangeQuery;
        try {
            var window = range.isUnspecified()
                    ? metrics.routeWindow(routeId, CapabilityExecutor.METRIC_WINDOW_SECONDS)
                    : metrics.routeWindow(routeId, range);
            List<String> bounds = new ArrayList<>(window.limitations());
            bounds.add("按请求完成时间计数；转发尝试独立计数。HTTP 错误是现象，后端业务内部原因仍需日志证据。");
            String summary = EvidenceNarrator.routeWindow(window);
            EvidenceEnvelope envelope = new EvidenceEnvelope(
                    1, "gateway.final-responses", "METRIC", query, "final-window-v1",
                    window.requestedRange(), window.coverageRange(), window.coverageRange(),
                    window.observedAtMillis(), null, window.samplingMode(), window.finalRequests(),
                    window.qualityStatus(), null, List.of(), window.facts(), bounds,
                    null, null, "gateway-observation-v1");
            int windowSeconds = range.isUnspecified()
                    ? CapabilityExecutor.METRIC_WINDOW_SECONDS
                    : range.windowSeconds();
            Map<String, String> metadata = Map.of(
                    CapabilityEvidenceSupport.KEY_ROUTE_ID, routeId,
                    CapabilityEvidenceSupport.KEY_SAMPLE_SIZE, Long.toString(window.finalRequests()),
                    CapabilityEvidenceSupport.KEY_WINDOW_SECONDS, Integer.toString(windowSeconds),
                    CapabilityEvidenceSupport.KEY_OBSERVED_AT, Long.toString(window.observedAtMillis()));
            evidence.add(Evidence.of(taskId, EvidenceType.METRIC, SOURCE_METRICS,
                    "路由最终响应窗口", summary, query, metadata, at).withEnvelope(envelope));
            limitations.addAll(bounds);
        } catch (Exception ex) {
            String bound = "该路由的原生最终响应窗口不可用，不能回溯指定时间范围；不能用当前指标、累计拒绝数或抽样追踪替代完整请求计数。";
            retryable[0] |= CapabilityResult.transientFailure(ex);
            limitations.add(bound);
            EvidenceEnvelope unavailableEnvelope = new EvidenceEnvelope(
                    1, "gateway.final-responses", "METRIC", query, "final-window-v1",
                    null, null, null, at, null, "UNKNOWN", 0, EvidenceQuality.UNAVAILABLE,
                    null, List.of(), Map.of(), List.of(bound), null, null, "gateway-observation-v1");
            evidence.add(Evidence.of(taskId, EvidenceType.METRIC, SOURCE_METRICS, "路由最终响应窗口不可用",
                    bound, query, Map.of(CapabilityEvidenceSupport.KEY_ROUTE_ID, routeId), at)
                    .withEnvelope(unavailableEnvelope));
        }
    }

    /**
     * 读取「路由 × 上游实例」窗口观测，并把每个实例的观测作为独立证据。
     * 取数失败只降级为判断边界：一条路由的实例维度指标不可用，不该让全局指标证据一起作废。
     */
    private List<RouteUpstreamSnapshot> readRouteUpstreams(String routeId, String taskId, long observedAt,
                                                           List<Evidence> evidence, List<String> limitations,
                                                           boolean[] retryable) {
        List<RouteUpstreamSnapshot> rows;
        try {
            rows = metrics.routeUpstreams(routeId, CapabilityExecutor.METRIC_WINDOW_SECONDS);
        } catch (Exception ex) {
            log.warn("Agent 读取按上游实例指标失败", ex);
            retryable[0] |= CapabilityResult.transientFailure(ex);
            limitations.add(EvidenceNarrator.routeUpstreamsUnavailable(routeId));
            return List.of();
        }
        List<RouteUpstreamSnapshot> sorted = rows == null
                ? List.of()
                : rows.stream()
                        .filter(item -> item != null)
                        .sorted(Comparator.comparingLong(RouteUpstreamSnapshot::windowRequests).reversed()
                                .thenComparing(Comparator.comparingLong(RouteUpstreamSnapshot::status5xx).reversed()))
                        .toList();
        String queryPath = "/api/metrics/routes?routeId=" + CapabilityEvidenceSupport.urlEncode(routeId);
        if (sorted.isEmpty()) {
            EvidenceNarration empty = EvidenceNarrator.routeUpstreamsEmpty(
                    routeId, CapabilityExecutor.METRIC_WINDOW_SECONDS);
            evidence.add(Evidence.of(taskId, EvidenceType.METRIC, SOURCE_METRICS, "上游实例窗口观测",
                    empty.detail(), queryPath,
                    CapabilityEvidenceSupport.metadata(empty, observedAt,
                            CapabilityEvidenceSupport.KEY_ROUTE_ID, routeId),
                    observedAt));
            limitations.addAll(empty.limitations());
            return List.of();
        }
        List<RouteUpstreamSnapshot> listed = sorted.size() > MAX_UPSTREAM_EVIDENCE
                ? sorted.subList(0, MAX_UPSTREAM_EVIDENCE)
                : sorted;
        boolean complete = sorted.size() <= MAX_UPSTREAM_EVIDENCE;
        for (RouteUpstreamSnapshot row : listed) {
            EvidenceNarration item = EvidenceNarrator.routeUpstream(row);
            Evidence upstreamEvidence = Evidence.of(taskId, EvidenceType.METRIC, SOURCE_METRICS, "上游实例窗口观测",
                    item.detail(), queryPath,
                    CapabilityEvidenceSupport.metadata(item, observedAt,
                            CapabilityEvidenceSupport.KEY_ROUTE_ID, routeId,
                            CapabilityEvidenceSupport.KEY_HOST_PORT, Texts.orEmpty(row.hostPort())),
                    observedAt);
            evidence.add(upstreamEvidence.withEnvelope(
                    upstreamEnvelope(row, queryPath, observedAt, complete)));
            limitations.addAll(item.limitations());
        }
        if (sorted.size() > MAX_UPSTREAM_EVIDENCE) {
            limitations.add("该路由有 " + sorted.size() + " 个上游实例存在窗口观测，证据只列举请求数最多的 "
                    + MAX_UPSTREAM_EVIDENCE + " 个。");
        }
        return sorted;
    }

    private static EvidenceEnvelope upstreamEnvelope(RouteUpstreamSnapshot row, String queryPath,
                                                     long observedAt, boolean complete) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("routeId", Texts.orEmpty(row.routeId()));
        facts.put("hostPort", Texts.orEmpty(row.hostPort()));
        facts.put("group", row.group());
        facts.put("windowSeconds", row.windowSeconds());
        facts.put("windowRequests", row.windowRequests());
        facts.put("status5xx", row.status5xx());
        facts.put("complete", complete);
        long validUntil = observedAt + CapabilityExecutor.METRIC_WINDOW_SECONDS * 1000L;
        EvidenceQuality quality = row.windowRequests() > 0 ? EvidenceQuality.AVAILABLE : EvidenceQuality.EMPTY;
        return new EvidenceEnvelope(
                1, SOURCE_UPSTREAM_METRICS_ID, "METRIC", queryPath, "gateway-upstream-window-v1",
                TimeRange.unspecified(), null, null, observedAt, validUntil,
                "WINDOW_COUNTERS", Math.max(0L, row.windowRequests()), quality,
                null, List.of(), facts,
                List.of("按上游实例统计的窗口指标；5xx 可能由上游或 Gateway 生成，不能单独确认业务根因。"),
                "gateway-upstream-window-v1", null, "gateway-upstream-window-v1");
    }

    private static EvidenceEnvelope traceEnvelope(TraceSnapshot snapshot, String path,
                                                  TimeRange requested, EvidenceNarration narration) {
        long at = snapshot.observedAtMillis();
        TimeRange range = requested.isUnspecified() ? new TimeRange(Math.max(1, at - 300_000), at) : requested;
        List<Map<String, Object>> rows = new ArrayList<>();
        long first = Long.MAX_VALUE;
        long last = 0;
        List<TraceRow> sourceRows = snapshot.rows() == null ? List.of() : snapshot.rows();
        for (TraceRow row : sourceRows) {
            if (!path.equals(row.path()) || !range.contains(row.startMillis())) {
                continue;
            }
            rows.add(traceRowFact(row));
            first = Math.min(first, row.startMillis());
            last = Math.max(last, row.startMillis());
        }
        EvidenceQuality quality = !snapshot.enabled() && rows.isEmpty()
                ? EvidenceQuality.UNAVAILABLE
                : range.toMillis() > at || range.toMillis() < snapshot.collectionStartedAtMillis()
                        ? EvidenceQuality.OUT_OF_RANGE
                        : EvidenceQuality.PARTIAL;
        // 抽样/慢请求优先/环形覆盖均不能证明完整区间；没有 trace 也不能标作完整 EMPTY。
        Map<String, Object> facts = Map.of(
                "rows", rows,
                "samplePopulations", TraceWindowStatistics.populations(snapshot, path, requested),
                "sampleRate", snapshot.sampleRate(),
                "overwritten", snapshot.overwritten(),
                "collectionStartedAtMillis", snapshot.collectionStartedAtMillis());
        return new EvidenceEnvelope(
                1, "gateway.traces", "TRACE",
                "/api/traces?path=" + CapabilityEvidenceSupport.urlEncode(path),
                "trace-observation-v1", range,
                rows.isEmpty() ? null : new TimeRange(first, last),
                null, at, null, snapshot.samplingMode(), rows.size(), quality,
                null, List.of(), facts, narration.limitations(), null, null, "gateway-observation-v1");
    }

    private static Map<String, Object> traceRowFact(TraceRow row) {
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("traceId", row.traceId());
        fact.put("statusCode", row.statusCode());
        fact.put("startMillis", row.startMillis());
        TraceObservation observation = row.observation();
        if (observation != null) {
            fact.put("routeId", observation.routeId());
            fact.put("resourceUid", observation.resourceUid());
            fact.put("generation", observation.generation());
            fact.put("serviceName", observation.serviceName());
            fact.put("group", observation.group());
            fact.put("hostPort", observation.hostPort());
            fact.put("responseOrigin", observation.responseOrigin());
            fact.put("failurePhase", observation.failurePhase());
            fact.put("rejectReason", observation.rejectReason());
            fact.put("responseComplete", observation.responseComplete());
            fact.put("attempts", observation.attempts().stream()
                    .map(ObservabilityCapabilityReader::traceAttemptFact)
                    .toList());
        }
        return fact;
    }

    private static Map<String, Object> traceAttemptFact(TraceObservation.Attempt attemptRow) {
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("hostPort", attemptRow.hostPort());
        attempt.put("serviceName", attemptRow.serviceName());
        attempt.put("group", attemptRow.group());
        attempt.put("statusCode", attemptRow.statusCode());
        attempt.put("responseOrigin", attemptRow.responseOrigin());
        attempt.put("failurePhase", attemptRow.failurePhase());
        attempt.put("responseComplete", attemptRow.responseComplete());
        attempt.put("costMillis", attemptRow.costMillis());
        return attempt;
    }
}
