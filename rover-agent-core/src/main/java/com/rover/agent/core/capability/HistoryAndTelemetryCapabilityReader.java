package com.rover.agent.core.capability;

import com.rover.agent.core.investigation.EvidenceNarration;
import com.rover.agent.core.investigation.EvidenceNarrator;
import com.rover.agent.core.model.Evidence;
import com.rover.agent.core.model.EvidenceEnvelope;
import com.rover.agent.core.model.EvidenceType;
import com.rover.agent.core.model.InvestigationContext;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.KnowledgeEntry;
import com.rover.agent.core.port.KnowledgeReadPort;
import com.rover.agent.core.port.LogEntry;
import com.rover.agent.core.port.LogQueryPort;
import com.rover.agent.core.port.LogRequest;
import com.rover.agent.core.port.TelemetryReadPort;
import com.rover.agent.core.port.TimelineReadPort;
import com.rover.agent.core.timeline.ChangeEvent;
import com.rover.agent.core.timeline.TimelineQuery;
import com.rover.agent.core.timeline.TimelineSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 历史与扩展只读能力执行器：持久变更时间线、外部应用遥测、落盘历史日志与运维知识库。
 */
final class HistoryAndTelemetryCapabilityReader {

    private static final Logger log = LoggerFactory.getLogger(HistoryAndTelemetryCapabilityReader.class);

    /** 历史日志单次查询最多取回条数：证据要能复核，但不能把整表塞进结论。 */
    private static final int LOG_LIMIT = 50;

    /** 知识检索单次最多返回条数：回答「怎么配置」时给出最相关几条即可。 */
    private static final int KNOWLEDGE_LIMIT = 5;

    private static final int TIMELINE_QUERY_LIMIT = 100;
    private static final int TIMELINE_TEXT_LIMIT = 20;
    private static final long TIMELINE_DEFAULT_WINDOW_MILLIS = 3_600_000L;
    private static final long TIMELINE_LOOKBACK_CAP_MILLIS = 900_000L;
    private static final long TIMELINE_MAX_SPAN_MILLIS = 7L * 24 * 3_600_000L;

    private static final String SOURCE_LOGS = "落盘历史日志";
    private static final String SOURCE_KNOWLEDGE = "运维知识库";

    private final LogQueryPort logs;
    private final KnowledgeReadPort knowledge;
    private final CapabilityRegistry registry;
    private final Function<String, InvestigationContext> contexts;
    private final TimelineReadPort timeline;
    private final TelemetryReadPort telemetry;

    HistoryAndTelemetryCapabilityReader(LogQueryPort logs, KnowledgeReadPort knowledge,
                                        CapabilityRegistry registry,
                                        Function<String, InvestigationContext> contexts,
                                        TimelineReadPort timeline, TelemetryReadPort telemetry) {
        this.logs = logs;
        this.knowledge = knowledge;
        this.registry = registry;
        this.contexts = contexts;
        this.timeline = timeline;
        this.telemetry = telemetry;
    }

    CapabilityResult readTelemetry(AgentCapability capability, CapabilityDescriptor descriptor,
                                   ResourceTarget target, String taskId, TimeRange range) {
        try {
            List<Evidence> evidence = telemetry.query(capability, contexts.apply(taskId).query(target, range));
            List<String> limitations = evidence.stream()
                    .flatMap(item -> item.envelope().limitations().stream())
                    .distinct()
                    .toList();
            return CapabilityResult.success(capability, descriptor, evidence, limitations);
        } catch (AgentAccess.Denied ex) {
            throw ex;
        } catch (Exception ex) {
            return CapabilityResult.failed(capability, descriptor, "外部遥测不可用；没有可用证据，不能判断健康。");
        }
    }

    CapabilityResult readTimeline(CapabilityDescriptor descriptor, ResourceTarget target,
                                  String taskId, TimeRange range) {
        long now = System.currentTimeMillis();
        TimeRange requested = range.isUnspecified()
                ? new TimeRange(Math.max(1, now - TIMELINE_DEFAULT_WINDOW_MILLIS), now)
                : range;
        long span = requested.toMillis() - requested.fromMillis();
        long lookback = range.isUnspecified()
                ? 0
                : Math.min(TIMELINE_LOOKBACK_CAP_MILLIS, Math.max(0, TIMELINE_MAX_SPAN_MILLIS - span));
        TimeRange queryRange = new TimeRange(Math.max(0, requested.fromMillis() - lookback), requested.toMillis());
        try {
            InvestigationContext context = contexts.apply(taskId).query(target, requested);
            TimelineSnapshot snapshot = timeline.query(
                    new TimelineQuery(context, target, queryRange, TIMELINE_QUERY_LIMIT));
            Map<String, Object> facts = buildTimelineFacts(snapshot, requested, queryRange);
            String summary = formatTimelineSummary(snapshot, requested, queryRange);
            List<ResourceRef> refs = collectTimelineRefs(snapshot, context);
            String queryUrl = "/api/agent/timeline?fromMillis=" + queryRange.fromMillis()
                    + "&toMillis=" + queryRange.toMillis();
            EvidenceEnvelope envelope = new EvidenceEnvelope(
                    1, "rover.change-timeline", "EVENT", queryUrl, "timeline-v1",
                    requested, null, null, snapshot.observedAtMillis(), null, "POLL_AND_PUSH_PARTIAL",
                    snapshot.events().size(), snapshot.quality(), context, refs, facts, snapshot.limitations(),
                    null, null, "timeline-allowlist-v1");
            Evidence evidence = Evidence.of(taskId, EvidenceType.EVENT, "持久变更时间线", "发布与变更时间线",
                    summary, "/api/agent/timeline",
                    Map.of("sampleSize", Integer.toString(snapshot.events().size())),
                    snapshot.observedAtMillis())
                    .withEnvelope(envelope);
            return CapabilityResult.success(
                    AgentCapability.CHANGE_TIMELINE_QUERY, descriptor, List.of(evidence), snapshot.limitations());
        } catch (Exception ex) {
            if (ex instanceof AgentAccess.Denied denied) {
                throw denied;
            }
            log.warn("Agent 查询变更时间线失败", ex);
            return CapabilityResult.failed(
                    AgentCapability.CHANGE_TIMELINE_QUERY,
                    descriptor,
                    "变更时间线不可用，无法核对发布、配置或实例变化，不能据此排除变更相关故障。")
                    .retryable(CapabilityResult.transientFailure(ex));
        }
    }

    CapabilityResult readLogs(String target, List<String> types, Long fromMillis, Long toMillis, String taskId) {
        CapabilityDescriptor descriptor = registry.descriptor(AgentCapability.LOG_QUERY).orElse(null);
        if (descriptor == null || !descriptor.available()) {
            return CapabilityResult.unavailable(AgentCapability.LOG_QUERY, descriptor);
        }
        long observedAt = System.currentTimeMillis();
        try {
            List<LogEntry> entries = logs.query(new LogRequest(target, fromMillis, toMillis, types, LOG_LIMIT));
            EvidenceNarration narration = EvidenceNarrator.logs(
                    entries, types, fromMillis == null ? 0L : fromMillis, toMillis == null ? 0L : toMillis);
            Evidence evidence = Evidence.of(taskId, EvidenceType.LOG, SOURCE_LOGS, "历史日志",
                    narration.detail(), "/api/logs",
                    CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt);
            return CapabilityResult.success(
                    AgentCapability.LOG_QUERY, descriptor, List.of(evidence), narration.limitations());
        } catch (Exception ex) {
            log.warn("Agent 查询历史日志失败", ex);
            return CapabilityResult.failed(AgentCapability.LOG_QUERY, descriptor, EvidenceNarrator.logsUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
    }

    /** 检索运维知识，证据不包含实时统计窗口。 */
    CapabilityResult readKnowledge(AgentCapability capability, CapabilityDescriptor descriptor,
                                   String query, String taskId) {
        if (query == null || query.isBlank()) {
            return CapabilityResult.failed(capability, descriptor, "缺少要检索的问题，无法查询知识库。");
        }
        long observedAt = System.currentTimeMillis();
        try {
            List<KnowledgeEntry> entries = knowledge.search(query, KNOWLEDGE_LIMIT);
            EvidenceNarration narration = EvidenceNarrator.knowledge(entries, query);
            Evidence evidence = Evidence.of(taskId, EvidenceType.KNOWLEDGE, SOURCE_KNOWLEDGE, "知识检索",
                    narration.detail(), "/api/knowledge",
                    CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt);
            return CapabilityResult.success(capability, descriptor, List.of(evidence), narration.limitations());
        } catch (Exception ex) {
            log.warn("Agent 检索知识失败", ex);
            return CapabilityResult.failed(capability, descriptor, EvidenceNarrator.knowledgeUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
    }

    private static Map<String, Object> buildTimelineFacts(TimelineSnapshot snapshot, TimeRange requested,
                                                          TimeRange queryRange) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("events", snapshot.events().stream().map(ChangeEvent::json).toList());
        facts.put("sources", snapshot.sources());
        facts.put("truncated", snapshot.truncated());
        facts.put("causalityConfirmed", false);
        facts.put("investigationRange",
                Map.of("fromMillis", requested.fromMillis(), "toMillis", requested.toMillis()));
        facts.put("queryRange",
                Map.of("fromMillis", queryRange.fromMillis(), "toMillis", queryRange.toMillis()));
        facts.put("lookbackMillis", requested.fromMillis() - queryRange.fromMillis());
        return facts;
    }

    private static String formatTimelineSummary(TimelineSnapshot snapshot, TimeRange requested, TimeRange queryRange) {
        StringBuilder summary = new StringBuilder("变更时间线（UTC，实际查询 ")
                .append(queryRange.describe())
                .append("；调查窗口 ").append(requested.describe())
                .append("，额外向前查询最多十五分钟）：")
                .append(snapshot.events().size())
                .append(" 条已记录事件，不能据空列表排除变更。");
        // Prefer release/change facts over baseline inventory when the model text is bounded.
        List<ChangeEvent> modelEvents = snapshot.events().stream()
                .sorted(Comparator
                        .comparingInt(HistoryAndTelemetryCapabilityReader::timelinePriority)
                        .thenComparing(Comparator.comparingLong(
                                (ChangeEvent event) -> event.occurrenceRange().fromMillis()).reversed()))
                .limit(TIMELINE_TEXT_LIMIT)
                .sorted(Comparator.comparingLong(event -> event.occurrenceRange().fromMillis()))
                .toList();
        for (ChangeEvent event : modelEvents) {
            String timeText = event.occurredAtMillis() == null
                    ? "观测区间 " + event.occurrenceRange().describe()
                    : "源时间 " + Instant.ofEpochMilli(event.occurredAtMillis());
            summary.append("\n[eventId=").append(event.eventId()).append("] ")
                    .append(event.kind()).append(" ").append(timeText)
                    .append("；接收/采集 ").append(Instant.ofEpochMilli(event.observedAtMillis()))
                    .append("；资源 ").append(event.subject())
                    .append("；事实 ").append(event.facts())
                    .append("；边界 ").append(String.join("；", event.limitations()));
        }
        if (snapshot.events().size() > TIMELINE_TEXT_LIMIT) {
            summary.append("\n文本最多展示 20 条，优先发布和变化事件；结构化证据保留所有本次返回事件。");
        }
        return summary.toString();
    }

    private static int timelinePriority(ChangeEvent event) {
        if (event.kind().startsWith("RELEASE_")) {
            return 0;
        }
        return event.kind().endsWith("_BASELINE") ? 2 : 1;
    }

    private static List<ResourceRef> collectTimelineRefs(TimelineSnapshot snapshot, InvestigationContext context) {
        List<ResourceRef> refs = new ArrayList<>();
        for (ChangeEvent event : snapshot.events()) {
            ChangeEvent.Subject subject = event.subject();
            CapabilityEvidenceSupport.addRef(refs, context, subject.routeId(), subject.routeUid(),
                    subject.generation());
        }
        return refs;
    }
}
