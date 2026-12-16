package com.rover.agent.core.capability;

import com.rover.agent.core.investigation.EvidenceNarrator;
import com.rover.agent.core.model.InvestigationContext;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TargetType;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.ConfigReadPort;
import com.rover.agent.core.port.EventReadPort;
import com.rover.agent.core.port.InstanceReadPort;
import com.rover.agent.core.port.KnowledgeReadPort;
import com.rover.agent.core.port.LogQueryPort;
import com.rover.agent.core.port.MetricReadPort;
import com.rover.agent.core.port.RouteReadPort;
import com.rover.agent.core.port.SnapshotUnavailableException;
import com.rover.agent.core.port.TelemetryReadPort;
import com.rover.agent.core.port.TimelineReadPort;
import com.rover.agent.core.port.TraceReadPort;
import com.rover.agent.core.snapshot.RouteSnapshot;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 执行只读能力并生成包含窗口、样本量和取证时间的证据。
 * 读取失败记录为失败步骤和判断边界；管理口地址与凭证不进入提示词。
 */
public final class CapabilityExecutor {

    /** Gateway 指标窗口：与证据来源 {@code /api/live?range=60} 同口径，常量唯一出处见证据表述层。 */
    public static final int METRIC_WINDOW_SECONDS = EvidenceNarrator.METRIC_WINDOW_SECONDS;

    private static final long DEFAULT_LOG_LOOKBACK_MILLIS = 24L * 3_600_000L;

    private final CapabilityRegistry registry;
    private final Consumer<String> authorize;
    private final Function<String, InvestigationContext> contexts;
    private final GatewayTopologyCapabilityReader topologyReader;
    private final ObservabilityCapabilityReader observabilityReader;
    private final HistoryAndTelemetryCapabilityReader historyReader;

    public CapabilityExecutor(RouteReadPort routes, InstanceReadPort instances, MetricReadPort metrics,
                              TraceReadPort traces, ConfigReadPort configs, EventReadPort events,
                              LogQueryPort logs, KnowledgeReadPort knowledge, CapabilityRegistry registry) {
        this(routes, instances, metrics, traces, configs, events, logs, knowledge, registry, taskId -> { });
    }

    public CapabilityExecutor(RouteReadPort routes, InstanceReadPort instances, MetricReadPort metrics,
                              TraceReadPort traces, ConfigReadPort configs, EventReadPort events,
                              LogQueryPort logs, KnowledgeReadPort knowledge, CapabilityRegistry registry,
                              Consumer<String> authorize) {
        this(routes, instances, metrics, traces, configs, events, logs, knowledge, registry, authorize,
                InvestigationContext::legacy);
    }

    public CapabilityExecutor(RouteReadPort routes, InstanceReadPort instances, MetricReadPort metrics,
                              TraceReadPort traces, ConfigReadPort configs, EventReadPort events,
                              LogQueryPort logs, KnowledgeReadPort knowledge, CapabilityRegistry registry,
                              Consumer<String> authorize, Function<String, InvestigationContext> contexts) {
        this(routes, instances, metrics, traces, configs, events, logs, knowledge, registry, authorize, contexts,
                query -> {
                    throw new SnapshotUnavailableException("变更时间线未接入");
                });
    }

    public CapabilityExecutor(RouteReadPort routes, InstanceReadPort instances, MetricReadPort metrics,
                              TraceReadPort traces, ConfigReadPort configs, EventReadPort events,
                              LogQueryPort logs, KnowledgeReadPort knowledge, CapabilityRegistry registry,
                              Consumer<String> authorize, Function<String, InvestigationContext> contexts,
                              TimelineReadPort timeline) {
        this(routes, instances, metrics, traces, configs, events, logs, knowledge, registry, authorize, contexts,
                timeline, TelemetryReadPort.disconnected());
    }

    public CapabilityExecutor(RouteReadPort routes, InstanceReadPort instances, MetricReadPort metrics,
                              TraceReadPort traces, ConfigReadPort configs, EventReadPort events,
                              LogQueryPort logs, KnowledgeReadPort knowledge, CapabilityRegistry registry,
                              Consumer<String> authorize, Function<String, InvestigationContext> contexts,
                              TimelineReadPort timeline, TelemetryReadPort telemetry) {
        this.registry = registry == null ? CapabilityRegistry.standard() : registry;
        this.authorize = authorize;
        this.contexts = contexts;
        this.topologyReader = new GatewayTopologyCapabilityReader(routes, instances, configs, events);
        this.observabilityReader = new ObservabilityCapabilityReader(routes, metrics, traces);
        this.historyReader = new HistoryAndTelemetryCapabilityReader(
                logs, knowledge, this.registry, contexts, timeline, telemetry);
    }

    /**
     * 执行一次只读能力。
     *
     * @param capability 能力标识；未注册或未接入时不会被调用
     * @param target     本次请求的目标对象；全局能力允许未知目标
     * @param path       取数用的请求路径（路由口径）；为空时按目标取值推断
     * @param taskId     产出证据归属的任务
     */
    public CapabilityResult execute(AgentCapability capability, ResourceTarget target, String path, String taskId) {
        return execute(capability, target, path, taskId, null);
    }

    /**
     * 按已读取的路由服务与分组执行只读能力；无路由事实时传 null。
     *
     * @param route 已读到的路由快照；为 {@code null} 表示本次没有可用路由事实
     */
    public CapabilityResult execute(AgentCapability capability, ResourceTarget target, String path, String taskId,
                                    RouteSnapshot route) {
        return execute(capability, target, path, taskId, route, TimeRange.unspecified());
    }

    /** 指定时间范围贯穿工具调用；不支持绝对历史窗口的实时指标明确返回不可用。 */
    public CapabilityResult execute(AgentCapability capability, ResourceTarget target, String path, String taskId,
                                    RouteSnapshot route, TimeRange timeRange) {
        if (capability != AgentCapability.LOG_QUERY) {
            authorize.accept(taskId);
        }
        TimeRange range = timeRange == null ? TimeRange.unspecified() : timeRange;
        CapabilityDescriptor descriptor = registry.descriptor(capability).orElse(null);
        if (descriptor == null || !descriptor.available()) {
            return CapabilityResult.unavailable(capability, descriptor);
        }
        ResourceTarget resolved = target == null ? ResourceTarget.unknown() : target;
        String lookup = lookupPath(resolved, path);
        CapabilityResult result = dispatch(capability, descriptor, resolved, lookup, taskId, route, range);
        TimeRange evidenceRange = resolveEvidenceRange(capability, range, result);
        return CapabilityEvidenceSupport.enrich(
                result.inTimeRange(range), contexts.apply(taskId).query(resolved, evidenceRange));
    }

    /**
     * 按目标、类型和时间范围查询历史日志；未知类型忽略。
     *
     * @param target     目标实体（服务名/路由路径/实例），{@code null} 或空表示全部
     * @param types      类型过滤（枚举名字符串），{@code null} 或空表示全部类型
     * @param fromMillis 起始毫秒时间戳，{@code null} 表示不限
     * @param toMillis   截止毫秒时间戳，{@code null} 表示不限
     */
    public CapabilityResult queryLogs(String target, List<String> types, Long fromMillis, Long toMillis,
                                      String taskId) {
        authorize.accept(taskId);
        TimeRange range = fromMillis != null && toMillis != null
                ? new TimeRange(fromMillis, toMillis)
                : TimeRange.unspecified();
        ResourceTarget resolvedTarget = target != null && target.startsWith("/")
                ? ResourceTarget.route(target)
                : ResourceTarget.unknown();
        return CapabilityEvidenceSupport.enrich(
                historyReader.readLogs(target, types, fromMillis, toMillis, taskId).inTimeRange(range),
                contexts.apply(taskId).query(resolvedTarget, range));
    }

    private CapabilityResult dispatch(AgentCapability capability, CapabilityDescriptor descriptor,
                                      ResourceTarget resolved, String lookup, String taskId,
                                      RouteSnapshot route, TimeRange range) {
        return switch (capability) {
            case ROUTE_QUERY -> topologyReader.readRoute(capability, descriptor, lookup, taskId);
            case INSTANCE_QUERY -> topologyReader.readInstances(capability, descriptor, resolved, route, taskId);
            case GATEWAY_METRICS_QUERY -> range.isUnspecified()
                    ? observabilityReader.readMetrics(capability, descriptor, route, lookup, taskId)
                    : observabilityReader.readHistoricalWindow(capability, descriptor, route, lookup, taskId, range);
            case TRACE_QUERY -> observabilityReader.readTraces(capability, descriptor, lookup, taskId, range);
            case CONFIG_READ -> topologyReader.readConfigs(capability, descriptor, taskId);
            case EVENT_QUERY -> topologyReader.readEvents(capability, descriptor, taskId, range);
            case CHANGE_TIMELINE_QUERY -> historyReader.readTimeline(descriptor, resolved, taskId, range);
            case APPLICATION_METRICS_QUERY, APPLICATION_LOG_QUERY, APPLICATION_TRACE_QUERY ->
                    historyReader.readTelemetry(capability, descriptor, resolved, taskId, range);
            case LOG_QUERY -> queryLogs(
                    lookup,
                    null,
                    range.isUnspecified()
                            ? System.currentTimeMillis() - DEFAULT_LOG_LOOKBACK_MILLIS
                            : range.fromMillis(),
                    range.isUnspecified() ? null : range.toMillis(),
                    taskId);
            case KNOWLEDGE_RETRIEVAL -> historyReader.readKnowledge(capability, descriptor, lookup, taskId);
            default -> CapabilityResult.unavailable(capability, descriptor);
        };
    }

    private static TimeRange resolveEvidenceRange(AgentCapability capability, TimeRange range,
                                                  CapabilityResult result) {
        boolean usesProviderRange = capability == AgentCapability.CHANGE_TIMELINE_QUERY
                || capability == AgentCapability.APPLICATION_METRICS_QUERY
                || capability == AgentCapability.APPLICATION_LOG_QUERY
                || capability == AgentCapability.APPLICATION_TRACE_QUERY;
        if (usesProviderRange && range.isUnspecified() && !result.evidence().isEmpty()) {
            return result.evidence().get(0).envelope().requestedRange();
        }
        return range;
    }

    /** 取数路径：调用方给出的路径优先，其次用路由目标的取值。 */
    private static String lookupPath(ResourceTarget target, String path) {
        if (path != null && !path.isBlank()) {
            return path.trim();
        }
        return target.type() == TargetType.ROUTE ? target.value() : "";
    }
}
