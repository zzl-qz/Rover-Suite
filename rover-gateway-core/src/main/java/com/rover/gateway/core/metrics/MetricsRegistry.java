package com.rover.gateway.core.metrics;

import com.rover.common.constants.HttpConstants;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.trace.ResponseObservation;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Author: Daylight
 * Description: 网关指标统一数据源。累计值用 LongAdder 无锁累加；窗口按秒聚合，
 * 环形数组实现（内存固定）；耗时百分位基于窗口内原始样本（蓄水池采样）计算。
 * 所有派生指标（QPS/平均/P95/路由维度）都从本类派生，保证数据自洽。
 */
public class MetricsRegistry {

    /** 环形数组固定长度（秒），即窗口上限 5 分钟。 */
    public static final int RING_SECONDS = GatewayDefaults.METRICS_WINDOW_SECONDS;

    /** 每秒耗时样本蓄水池容量，够算 P99 且内存极小。 */
    static final int RESERVOIR_SIZE = MetricsTimeRing.RESERVOIR_SIZE;

    /** 路由维度中"未匹配任何路由"的归类键。 */
    public static final String UNMATCHED_ROUTE = "__unmatched__";

    /** 实例在同路由下同时出现多版本归属时的聚合标记。 */
    private static final String MIXED_GROUP = "__mixed__";
    private static final int HTTP_NOT_FOUND = 404;
    private static final long MILLIS_PER_SECOND = 1000L;

    /**
     * 版本级汇总判定「样本是否足够」的下限，与 rover-agent-core 的
     * {@code InvestigationRules.MIN_INSTANCE_SAMPLE} 保持一致（=5）：
     * 低于该值只报告样本量，不据此下异常结论。
     */
    public static final int MIN_VERSION_SAMPLE = 5;

    /** 采集配置，支持热更新。 */
    final MetricsSettings settings;

    /** 启动纳秒时间（单调时钟），用于 uptime 与耗时统计。 */
    final long startNanos = System.nanoTime();

    /** 全局累计请求数。 */
    final LongAdder totalRequests = new LongAdder();

    /** 全局状态码累计（四类互斥且穷尽，加和恒等于 totalRequests）。 */
    final LongAdder status2xx = new LongAdder();
    final LongAdder status3xx = new LongAdder();
    final LongAdder status4xx = new LongAdder();
    final LongAdder status5xx = new LongAdder();

    /** 网关自身错误累计（按类型）。 */
    final LongAdder errRouteUnmatched = new LongAdder();
    final LongAdder errProxyTimeout = new LongAdder();
    final LongAdder errUpstreamConnect = new LongAdder();

    /** 拒绝计数：只在 503 路径加，metrics.enabled=false 也记，方便压测对原因。 */
    final LongAdder rejectInflightLimit = new LongAdder();
    final LongAdder rejectNoUpstream = new LongAdder();
    final LongAdder rejectCircuitOpen = new LongAdder();

    /** 因连接失败换台次数。关指标也记。 */
    final LongAdder retryConnect = new LongAdder();

    /** 活跃连接数（Netty 接入连接，只增只减不随窗口过期）。 */
    final AtomicInteger activeConnections = new AtomicInteger();

    /** 在途请求数（正在处理中未返回的请求），底层使用 LongAdder 消除高并发 CAS 争用。 */
    final InflightCounter inflightRequests = new InflightCounter();

    /** 全局按秒环形窗口。 */
    final MetricsTimeRing globalRing = new MetricsTimeRing(RING_SECONDS);

    /** 路由维度统计，键为 routeId（未匹配归 UNMATCHED_ROUTE）。 */
    final ConcurrentHashMap<String, RouteMetrics> routes = new ConcurrentHashMap<>();

    /** 上游维度统计，键为 host:port，记录上游响应时间与连接失败/超时。 */
    final ConcurrentHashMap<String, UpstreamMetrics> upstreams = new ConcurrentHashMap<>();

    /** 在途上游请求数来源，由 HttpProxyClient 提供（近似连接池使用情况）。 */
    volatile IntSupplier upstreamInFlightSupplier = () -> 0;
    /** 已结束的 SSE 流数量及其累计时长（毫秒），用来算平均流时长，不污染请求延迟。 */
    final LongAdder streamsEnded = new LongAdder();
    final LongAdder streamDurationMillisSum = new LongAdder();
    /** 活跃 SSE 流 / WebSocket 会话数来源（长连接不计入在途请求）。 */
    volatile IntSupplier activeSseSupplier = () -> 0;
    volatile IntSupplier activeWebSocketSupplier = () -> 0;
    /** 长连接准入拒绝：单 IP 超限 / 建连速率超限，以及当前持有名额的 IP 数。 */
    volatile LongSupplier streamIpLimitRejects = () -> 0;
    volatile LongSupplier streamRateRejects = () -> 0;
    volatile IntSupplier streamTrackedIps = () -> 0;
    volatile Supplier<Map<String, Object>> discoveryStatusSupplier = () -> Map.of("supported", false);

    /** 路由声明版本来源：routeId -> 配置里声明的版本目标；未注入时返回空。 */
    volatile Function<String, List<RouteTarget>> routeTargetsSupplier = routeId -> List.of();

    /** live 路由 Top 缓存：降低每秒排序成本。 */
    volatile List<Map<String, Object>> liveTopRoutesCache = List.of();
    final AtomicLong liveTopRoutesCachedAtMillis = new AtomicLong(0);

    private volatile FinalResponseWindow finalResponses = new FinalResponseWindow(System.currentTimeMillis());
    private volatile long collectionEpoch;
    private final MetricsExporter exporter = new MetricsExporter(this);

    public MetricsRegistry(MetricsSettings settings) {
        this.settings = settings == null ? new MetricsSettings() : settings;
    }

    /** 当前配置快照（供端点展示）。 */
    public MetricsSettings getSettings() {
        return settings;
    }

    /** 注入在途上游请求数来源（HttpProxyClient）。 */
    public void setUpstreamInFlightSupplier(IntSupplier supplier) {
        this.upstreamInFlightSupplier = supplier == null ? () -> 0 : supplier;
    }

    /** 注入长连接数量来源（SSE / WebSocket）。 */
    public void setStreamSuppliers(IntSupplier sse, IntSupplier webSocket) {
        this.activeSseSupplier = sse == null ? () -> 0 : sse;
        this.activeWebSocketSupplier = webSocket == null ? () -> 0 : webSocket;
    }

    /** 注入长连接准入拒绝计数来源（单 IP 超限 / 建连过快 / 当前被跟踪的 IP 数）。 */
    public void setStreamRejectSuppliers(LongSupplier ipLimit, LongSupplier rate, IntSupplier trackedIps) {
        this.streamIpLimitRejects = ipLimit == null ? () -> 0 : ipLimit;
        this.streamRateRejects = rate == null ? () -> 0 : rate;
        this.streamTrackedIps = trackedIps == null ? () -> 0 : trackedIps;
    }

    /** 注入服务发现状态来源，供 metrics 和 Prometheus 导出。 */
    public void setDiscoveryStatusSupplier(Supplier<Map<String, Object>> supplier) {
        this.discoveryStatusSupplier = supplier == null ? () -> Map.of("supported", false) : supplier;
    }

    /** 注入路由声明版本来源（routeId -> RouteConfig.getTargets()），供「声明版本 vs 观测版本」核对。 */
    public void setRouteTargetsSupplier(Function<String, List<RouteTarget>> supplier) {
        this.routeTargetsSupplier = supplier == null ? routeId -> List.of() : supplier;
    }

    /** 路由配置里声明过的版本目标；未注入来源或路由未知时返回空列表。 */
    public List<RouteTarget> declaredTargets(String routeId) {
        if (routeId == null || routeId.isBlank()) {
            return List.of();
        }
        List<RouteTarget> targets = routeTargetsSupplier.apply(routeId);
        return targets == null ? List.of() : targets;
    }

    FinalResponseWindow finalResponses() {
        if (collectionEpoch != settings.getCollectionEpoch()) {
            synchronized (this) {
                if (collectionEpoch != settings.getCollectionEpoch()) {
                    finalResponses = new FinalResponseWindow(System.currentTimeMillis());
                    collectionEpoch = settings.getCollectionEpoch();
                }
            }
        }
        return finalResponses;
    }

    public String routeWindowJson(String routeId, long fromMillis, long toMillis) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", settings.isEnabled());
        if (settings.isEnabled()) {
            payload.put("routeWindow", finalResponses().snapshotRange(
                    routeId, fromMillis, toMillis, System.currentTimeMillis()));
        }
        return JsonCodec.toJson(payload);
    }

    public void recordCompleted(GatewayRequestContext context) {
        if (!settings.isEnabled() || !context.markMetricsRecorded()) {
            return;
        }
        long nowMillis = System.currentTimeMillis();
        // SSE 的延迟记到首包，流本身的时长单独统计。
        long cost = context.metricsLatencyMillis();
        long upstreamCost = context.isStreaming()
                ? Math.min(context.getUpstreamCostMillis(), cost)
                : context.getUpstreamCostMillis();
        ResponseObservation observation = context.responseObservation();
        int status = context.getStatusCode() == null ? 500 : context.getStatusCode();
        String routeId = UNMATCHED_ROUTE.equals(observation.routeId()) ? null : observation.routeId();
        recordInternal(routeId, status, cost, context.getUpstreamHostPort(),
                upstreamCost, context.isUpstreamConnectFail(), context.isUpstreamTimeout(),
                observation.group(), nowMillis, true);
        if (context.isStreaming()) {
            long durationMillis = Math.max(0, (System.nanoTime() - context.getStartNanos()) / 1_000_000);
            streamsEnded.increment();
            streamDurationMillisSum.add(durationMillis);
        }
        finalResponses().record(nowMillis, status, cost, observation);
    }

    public void recordEarlyRejection(int status, String reason) {
        if (!settings.isEnabled()) {
            return;
        }
        long nowMillis = System.currentTimeMillis();
        // 入口早期拒绝（如 429 CONNECTION_BUSY / 503 INFLIGHT_LIMIT）发生在路由匹配之前，
        // 绝不能计入 errRouteUnmatched，仅真实 404 未命中路由才自增 routeUnmatched。
        recordInternal(null, status, 0, null, 0, false, false, null, nowMillis, false);
        ResponseObservation observation = new ResponseObservation(
                UNMATCHED_ROUTE, null, 0, null, null, null,
                "GATEWAY", "RECEIVE", reason, true, List.of());
        finalResponses().record(nowMillis, status, 0, observation);
    }

    /** 记录一次请求（无上游信息，用于路由未匹配/无可用上游等场景）。 */
    public void record(String routeId, int statusCode, long costMillis) {
        record(routeId, statusCode, costMillis, null, 0, false, false, null);
    }

    /** 记录一次请求（含上游维度，不含版本归属）。 */
    public void record(
            String routeId,
            int statusCode,
            long costMillis,
            String upstreamHostPort,
            long upstreamCostMillis,
            boolean connectFail,
            boolean timeout) {
        record(routeId, statusCode, costMillis, upstreamHostPort, upstreamCostMillis, connectFail, timeout, null);
    }

    /** 记录一次请求（含上游维度与版本归属）。 */
    public void record(
            String routeId,
            int statusCode,
            long costMillis,
            String upstreamHostPort,
            long upstreamCostMillis,
            boolean connectFail,
            boolean timeout,
            String group) {
        if (!settings.isEnabled()) {
            return;
        }
        recordInternal(routeId, statusCode, costMillis, upstreamHostPort, upstreamCostMillis,
                connectFail, timeout, group, System.currentTimeMillis(), true);
    }

    private void recordInternal(
            String routeId,
            int statusCode,
            long costMillis,
            String upstreamHostPort,
            long upstreamCostMillis,
            boolean connectFail,
            boolean timeout,
            String group,
            long nowMillis,
            boolean countRouteUnmatched) {
        long cost = Math.max(0, costMillis);
        long epochSecond = nowMillis / MILLIS_PER_SECOND;

        totalRequests.increment();
        addStatus(statusCode);

        boolean unmatched = routeId == null || routeId.isBlank();
        String routeKey = unmatched ? UNMATCHED_ROUTE : routeId;
        if (timeout) {
            errProxyTimeout.increment();
        } else if (connectFail) {
            errUpstreamConnect.increment();
        }
        if (countRouteUnmatched && unmatched && statusCode == HTTP_NOT_FOUND) {
            errRouteUnmatched.increment();
        }

        globalRing.record(epochSecond, cost, statusCode >= 500 && statusCode < 600, statusCode);
        RouteMetrics routeMetrics = routes.get(routeKey);
        if (routeMetrics == null) {
            routeMetrics = routes.computeIfAbsent(routeKey, key -> new RouteMetrics());
        }
        routeMetrics.record(statusCode, epochSecond, cost);

        // 上游维度 + 路由实例分布：只有真实转发到上游才统计
        if (upstreamHostPort != null && !upstreamHostPort.isBlank()) {
            UpstreamMetrics upstream = upstreams.get(upstreamHostPort);
            if (upstream == null) {
                upstream = upstreams.computeIfAbsent(upstreamHostPort, key -> new UpstreamMetrics());
            }
            upstream.record(epochSecond, upstreamCostMillis, connectFail, timeout);
            routeMetrics.recordInstance(upstreamHostPort, normalizeGroup(group));
            // 路由 × 实例维度：按真实 statusCode 归类，才能指出是哪台实例返回了 5xx
            UpstreamMetrics routeUpstream = routeMetrics.upstreamMetrics.get(upstreamHostPort);
            if (routeUpstream == null) {
                routeUpstream = routeMetrics.upstreamMetrics.computeIfAbsent(
                        upstreamHostPort, key -> new UpstreamMetrics());
            }
            routeUpstream.record(epochSecond, upstreamCostMillis, statusCode, connectFail, timeout);
        }
    }

    /** 记录一次连接建立（Netty channelActive）。 */
    public void connectionOpened() {
        if (!settings.isEnabled()) {
            return;
        }
        activeConnections.incrementAndGet();
    }

    /** 记录一次连接关闭（Netty channelInactive），夹到 0 防止并发下负数。 */
    public void connectionClosed() {
        if (!settings.isEnabled()) {
            return;
        }
        activeConnections.updateAndGet(v -> Math.max(0, v - 1));
    }

    /** 记录一个请求开始处理（在途 +1）。 */
    public void requestStarted() {
        if (!settings.isEnabled()) {
            return;
        }
        inflightRequests.increment();
    }

    /** 记录一个请求处理结束（在途 -1），读取时夹到 0 消除热路径 CAS 争用。 */
    public void requestFinished() {
        if (!settings.isEnabled()) {
            return;
        }
        inflightRequests.decrement();
    }

    /** 当前在途请求数（非负快照）。 */
    public int getInflightRequests() {
        return inflightRequests.get();
    }

    /** 记一次 503 原因。只在拒绝路径调用，关指标也加。 */
    public void recordReject(String reason) {
        recordReject(reason, null, null);
    }

    /** 记一次 503 原因，并把它归因到路由与版本。 */
    public void recordReject(String reason, String routeId, String group) {
        if (HttpConstants.REJECT_INFLIGHT_LIMIT.equals(reason)) {
            rejectInflightLimit.increment();
        } else if (HttpConstants.REJECT_NO_UPSTREAM.equals(reason)) {
            rejectNoUpstream.increment();
        } else if (HttpConstants.REJECT_CIRCUIT_OPEN.equals(reason)) {
            rejectCircuitOpen.increment();
        }
        if (!settings.isEnabled() || routeId == null || routeId.isBlank()) {
            return;
        }
        String groupKey = normalizeGroup(group);
        RouteMetrics routeMetrics = routes.computeIfAbsent(routeId, key -> new RouteMetrics());
        if (HttpConstants.REJECT_NO_UPSTREAM.equals(reason)) {
            routeMetrics.noUpstreamByGroup.computeIfAbsent(groupKey, key -> new LongAdder()).increment();
        } else if (HttpConstants.REJECT_CIRCUIT_OPEN.equals(reason)) {
            routeMetrics.circuitOpenByGroup.computeIfAbsent(groupKey, key -> new LongAdder()).increment();
        }
    }

    /** 记一次「连不上换台」。 */
    public void recordRetryConnect() {
        retryConnect.increment();
    }

    /** 组装 /_manage/metrics 的 JSON 内容。 */
    public String snapshotJson() {
        return exporter.snapshotJson();
    }

    /** 轻量实时快照：给 Admin 1 秒轮询用。 */
    public String liveJson(int rangeSeconds) {
        return exporter.liveJson(rangeSeconds);
    }

    /** 组装 /_manage/metrics/routes 的 JSON 内容。 */
    public String routeMetricsJson(String routeId, int rangeSeconds) {
        return exporter.routeMetricsJson(routeId, rangeSeconds);
    }

    /** 指定路由下各上游实例的窗口观测；路由未知或窗口内无转发记录时返回空列表。 */
    public List<Map<String, Object>> routeUpstreamRows(String routeId, int rangeSeconds) {
        return RouteVersionMetricsAggregator.routeUpstreamRows(routes, routeId, rangeSeconds);
    }

    /** 按版本聚合窗口观测：把「路由 × 实例」行按 group 汇总，并合并配置声明的版本目标。 */
    public List<Map<String, Object>> routeVersionRows(
            String routeId,
            List<Map<String, Object>> instanceRows,
            List<RouteTarget> declared,
            int rangeSeconds) {
        return RouteVersionMetricsAggregator.routeVersionRows(routes, routeId, instanceRows, declared);
    }

    /** 自洽性自检：校验各加和关系，返回 JSON。 */
    public String selfcheckJson() {
        return exporter.selfcheckJson();
    }

    /** Prometheus 文本格式导出。 */
    public String prometheusText() {
        return exporter.prometheusText();
    }

    /** 版本键归一化：null/空白统一成空串，表示未分版本（静态路由或默认组）。 */
    static String normalizeGroup(String group) {
        return group == null ? "" : group.trim();
    }

    static int clampRange(int rangeSeconds) {
        if (rangeSeconds <= ManageApiPaths.LIVE_RANGE_1M) {
            return ManageApiPaths.LIVE_RANGE_1M;
        }
        return ManageApiPaths.LIVE_RANGE_5M;
    }

    /** 合并窗口内样本算百分位，基于原始样本而非平均的平均。 */
    static long percentile(long[] samples, double ratio) {
        if (samples.length == 0) {
            return 0;
        }
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(ratio * sorted.length) - 1;
        index = Math.max(0, Math.min(sorted.length - 1, index));
        return sorted[index];
    }

    /** 保留两位小数，路由/上游 snapshot 与导出共用。 */
    static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /** 状态码归类累加，四类互斥穷尽。 */
    private void addStatus(int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            status2xx.increment();
        } else if (statusCode >= 300 && statusCode < 400) {
            status3xx.increment();
        } else if (statusCode >= 400 && statusCode < 500) {
            status4xx.increment();
        } else {
            // 1xx/5xx 及以上都归 5xx 桶，保证四桶穷尽、加和恒等
            status5xx.increment();
        }
    }

    /** 路由维度统计：累计 + 状态码 + 按秒窗口 + 上游实例分布。 */
    static final class RouteMetrics {
        final LongAdder total = new LongAdder();
        final LongAdder s2 = new LongAdder();
        final LongAdder s3 = new LongAdder();
        final LongAdder s4 = new LongAdder();
        final LongAdder s5 = new LongAdder();
        final MetricsTimeRing ring = new MetricsTimeRing(RING_SECONDS);
        /** 命中的上游实例分布，键为 host:port，用于观察负载均衡是否均匀。 */
        final ConcurrentHashMap<String, LongAdder> instanceCounts = new ConcurrentHashMap<>();
        /** 路由 × 上游实例的窗口观测，键为 host:port，用于定位是哪台实例返回了 5xx。 */
        final ConcurrentHashMap<String, UpstreamMetrics> upstreamMetrics = new ConcurrentHashMap<>();
        /** 路由 × 实例的版本归属：host:port -> group（空串表示无版本/默认组）。 */
        final ConcurrentHashMap<String, String> instanceGroups = new ConcurrentHashMap<>();
        /** 版本维度的「没有可接流实例」拒绝累计，键为 group；属容量问题而非上游 5xx。 */
        final ConcurrentHashMap<String, LongAdder> noUpstreamByGroup = new ConcurrentHashMap<>();
        /** 版本维度的「实例全熔断」拒绝累计，键为 group。 */
        final ConcurrentHashMap<String, LongAdder> circuitOpenByGroup = new ConcurrentHashMap<>();

        void record(int statusCode, long epochSecond, long costMillis) {
            total.increment();
            if (statusCode >= 200 && statusCode < 300) {
                s2.increment();
            } else if (statusCode >= 300 && statusCode < 400) {
                s3.increment();
            } else if (statusCode >= 400 && statusCode < 500) {
                s4.increment();
            } else {
                s5.increment();
            }
            ring.record(epochSecond, costMillis, statusCode >= 500, statusCode);
        }

        void recordInstance(String hostPort, String group) {
            LongAdder counter = instanceCounts.get(hostPort);
            if (counter == null) {
                counter = instanceCounts.computeIfAbsent(hostPort, key -> new LongAdder());
            }
            counter.increment();
            // 无锁快路径：同实例稳定归属同一版本或已标记多版本混跑时直接返回，避免每请求 CHM 桶锁。
            String prev = instanceGroups.get(hostPort);
            if (group.equals(prev) || MIXED_GROUP.equals(prev)) {
                return;
            }
            instanceGroups.compute(hostPort, (ignored, previous) -> previous == null || previous.equals(group)
                    ? group : MIXED_GROUP);
        }

        boolean statusSumEqualsTotal() {
            return s2.sum() + s3.sum() + s4.sum() + s5.sum() == total.sum();
        }

        long windowRequestCount(long nowSecond, int windowSeconds) {
            return ring.view(nowSecond, windowSeconds).requestCount;
        }

        Map<String, Object> snapshot(String routeId, long nowSecond, int windowSeconds) {
            MetricsTimeRing.WindowView view = ring.view(nowSecond, windowSeconds);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("routeId", routeId);
            row.put("requests", total.sum());
            row.put("windowRequests", view.requestCount);
            row.put("qps", round2(view.requestCount / (double) view.actualSeconds));
            row.put("lastSecondRequests", ring.countAt(nowSecond - 1));
            row.put("errorRate", view.requestCount == 0
                    ? 0 : round2(view.errorCount / (double) view.requestCount));
            row.put("avgMillis", view.requestCount == 0
                    ? 0 : round2(view.sumMillis / (double) view.requestCount));
            row.put("p95Millis", percentile(view.samples, 0.95));
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("2xx", s2.sum());
            status.put("3xx", s3.sum());
            status.put("4xx", s4.sum());
            status.put("5xx", s5.sum());
            row.put("status", status);
            row.put("instances", snapshotInstances());
            return row;
        }

        /** live 用：窗口 + 上一秒；不算 p95，避免每秒对每条 Top 路由排序样本。 */
        Map<String, Object> liveSnapshot(String routeId, long nowSecond, int windowSeconds) {
            MetricsTimeRing.WindowView view = ring.view(nowSecond, windowSeconds);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("routeId", routeId);
            row.put("lastSecondRequests", ring.countAt(nowSecond - 1));
            row.put("windowRequests", view.requestCount);
            row.put("errorRate", view.requestCount == 0
                    ? 0 : round2(view.errorCount / (double) view.requestCount));
            row.put("avgMillis", view.requestCount == 0
                    ? 0 : round2(view.sumMillis / (double) view.requestCount));
            row.put("instances", snapshotInstances());
            Map<String, String> groups = new LinkedHashMap<>(instanceGroups);
            row.put("instanceGroups", groups);
            return row;
        }

        private Map<String, Long> snapshotInstances() {
            Map<String, Long> instances = new LinkedHashMap<>();
            for (Map.Entry<String, LongAdder> entry : instanceCounts.entrySet()) {
                instances.put(entry.getKey(), entry.getValue().sum());
            }
            return instances;
        }
    }

    /** 上游维度统计：按 host:port 记录响应时间、连接失败、超时。 */
    static final class UpstreamMetrics {
        final LongAdder requests = new LongAdder();
        final LongAdder sumMillis = new LongAdder();
        final LongAdder connectFail = new LongAdder();
        final LongAdder timeout = new LongAdder();
        final MetricsTimeRing ring = new MetricsTimeRing(RING_SECONDS);

        void record(long epochSecond, long costMillis, boolean connectFailFlag, boolean timeoutFlag) {
            requests.increment();
            sumMillis.add(Math.max(0, costMillis));
            if (connectFailFlag) {
                connectFail.increment();
            }
            if (timeoutFlag) {
                timeout.increment();
            }
            int status = connectFailFlag || timeoutFlag ? 502 : 200;
            ring.record(epochSecond, Math.max(0, costMillis), connectFailFlag || timeoutFlag, status);
        }

        /** 路由 × 实例维度专用：按真实 statusCode 归类，并把连接失败/超时写入按秒窗口。 */
        void record(long epochSecond, long costMillis, int statusCode,
                    boolean connectFailFlag, boolean timeoutFlag) {
            requests.increment();
            sumMillis.add(Math.max(0, costMillis));
            if (connectFailFlag) {
                connectFail.increment();
            }
            if (timeoutFlag) {
                timeout.increment();
            }
            ring.record(epochSecond, Math.max(0, costMillis), statusCode >= 500, statusCode,
                    connectFailFlag, timeoutFlag);
        }

        long windowRequestCount(long nowSecond, int windowSeconds) {
            return ring.view(nowSecond, windowSeconds).requestCount;
        }

        /** 路由 × 实例的窗口观测：全部字段取窗口口径。 */
        Map<String, Object> windowSnapshot(String routeId, String hostPort, long nowSecond, int windowSeconds) {
            MetricsTimeRing.WindowView view = ring.view(nowSecond, windowSeconds);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("routeId", routeId);
            row.put("hostPort", hostPort);
            row.put("windowRequests", view.requestCount);
            row.put("errorRate", view.requestCount == 0
                    ? 0 : round2(view.status5xx / (double) view.requestCount));
            row.put("avgMillis", view.requestCount == 0
                    ? 0 : round2(view.sumMillis / (double) view.requestCount));
            row.put("p95Millis", percentile(view.samples, 0.95));
            row.put("p95Samples", view.samples.length);
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("2xx", view.status2xx);
            status.put("3xx", view.status3xx);
            status.put("4xx", view.status4xx);
            status.put("5xx", view.status5xx);
            row.put("status", status);
            row.put("connectFail", view.connectFail);
            row.put("timeout", view.timeout);
            return row;
        }

        Map<String, Object> snapshot(String hostPort, long nowSecond, int windowSeconds) {
            MetricsTimeRing.WindowView view = ring.view(nowSecond, windowSeconds);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("hostPort", hostPort);
            row.put("requests", requests.sum());
            row.put("lastSecondRequests", ring.countAt(nowSecond - 1));
            row.put("windowRequests", view.requestCount);
            row.put("avgMillis", view.requestCount == 0
                    ? 0 : round2(view.sumMillis / (double) view.requestCount));
            row.put("connectFail", connectFail.sum());
            row.put("timeout", timeout.sum());
            return row;
        }
    }

    /**
     * 基于 {@link LongAdder} 的无锁在途请求计数器。
     * 保留 {@link #get()} 签名兼容同包只读导出器，读取时夹到 0 防止瞬态交叉观测出现负值。
     */
    static final class InflightCounter {
        private final LongAdder adder = new LongAdder();

        void increment() {
            adder.increment();
        }

        void decrement() {
            adder.decrement();
        }

        int get() {
            return Math.max(0, (int) adder.sum());
        }

        long sum() {
            return adder.sum();
        }
    }
}
