package com.rover.agent.runtime.timeline;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.rover.agent.core.model.EvidenceEnvelope;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.timeline.ChangeEvent;
import com.rover.agent.core.timeline.ChangeEvent.Subject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Uses the Agent connection/monitor: events and observation baselines commit together. */
public final class JdbcChangeTimeline {

    private static final ObjectMapper JSON = JsonMapper.builder()
            .disable(MapperFeature.AUTO_DETECT_IS_GETTERS)
            .build();

    private static final String ROUTE_MATCH_PREDICATE = "(e.route_id = ? OR e.route_prefix = ? "
            + "OR (e.route_prefix = '/' AND SUBSTR(?, 1, 1) = '/') "
            + "OR (e.route_prefix <> '' AND SUBSTR(?, 1, LENGTH(e.route_prefix)) = e.route_prefix "
            + "AND SUBSTR(?, LENGTH(e.route_prefix) + 1, 1) = '/'))";

    private final Connection connection;
    private final Object monitor;

    public JdbcChangeTimeline(Connection connection, Object monitor) {
        this.connection = connection;
        this.monitor = monitor;
    }

    public record Observation(Subject subject, Map<String, Object> values, String sourceRevision) {

        public Observation(Subject subject, Map<String, Object> values) {
            this(subject, values, null);
        }

        public Observation {
            if (subject == null) {
                throw new IllegalArgumentException("缺少观测资源身份");
            }
            values = new EvidenceEnvelope(
                    1,
                    "timeline",
                    "EVENT",
                    "",
                    "timeline-v1",
                    null,
                    null,
                    null,
                    1,
                    null,
                    "POLL",
                    1,
                    null,
                    null,
                    List.of(),
                    values,
                    List.of(),
                    null,
                    null,
                    "allowlist-v1").facts();
        }
    }

    public record Baseline(long firstObservedAt, long observedAt, long lastAttemptAt, String runId,
                           boolean available, long gapCount, Map<String, Observation> resources) { }

    public record AppendResult(ChangeEvent event, boolean duplicate) { }

    public static final class Conflict extends RuntimeException {

        public Conflict(String message) {
            super(message);
        }
    }

    public Baseline baseline(String namespace, String source) {
        synchronized (monitor) {
            return select(
                    "SELECT payload_json FROM agent_timeline_source WHERE resource_namespace = ? AND source_id = ?",
                    Baseline.class,
                    namespace,
                    source).stream().findFirst().orElse(null);
        }
    }

    public List<Map<String, Object>> sources(String namespace) {
        synchronized (monitor) {
            String sql = "SELECT source_id, payload_json FROM agent_timeline_source "
                    + "WHERE resource_namespace = ? ORDER BY source_id";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, namespace);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> result = new ArrayList<>();
                    while (rs.next()) {
                        Baseline baseline = decode(rs.getString(2), Baseline.class);
                        result.add(Map.of(
                                "sourceId", rs.getString(1),
                                "firstObservedAtMillis", baseline.firstObservedAt(),
                                "lastSuccessAtMillis", baseline.observedAt(),
                                "lastAttemptAtMillis", baseline.lastAttemptAt(),
                                "available", baseline.available(),
                                "gapCount", baseline.gapCount()));
                    }
                    return List.copyOf(result);
                }
            } catch (SQLException ex) {
                throw failure(ex);
            }
        }
    }

    public void observation(String namespace, String source, Baseline baseline, List<ChangeEvent> events) {
        synchronized (monitor) {
            transaction(() -> {
                for (ChangeEvent event : events) {
                    insert(namespace, event, event.eventId());
                }
                String payload = encode(baseline);
                int updated = update(
                        "UPDATE agent_timeline_source SET payload_json = ? "
                                + "WHERE resource_namespace = ? AND source_id = ?",
                        payload,
                        namespace,
                        source);
                if (updated == 0) {
                    update(
                            "INSERT INTO agent_timeline_source(resource_namespace, source_id, payload_json) "
                                    + "VALUES (?, ?, ?)",
                            namespace,
                            source,
                            payload);
                }
                return null;
            });
        }
    }

    public AppendResult append(String namespace, ChangeEvent event, String intentDigest) {
        synchronized (monitor) {
            return transaction(() -> {
                AppendResult existing = findExistingRelease(namespace, event, intentDigest);
                if (existing != null) {
                    return existing;
                }
                ChangeEvent storedEvent = annotateOutOfOrderIfNeeded(namespace, event);
                insert(namespace, storedEvent, intentDigest);
                update(
                        "INSERT INTO agent_audit(event_kind, aggregate_id, actor, resource_namespace, "
                                + "payload_json, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                        "RELEASE_INGESTED",
                        storedEvent.eventId(),
                        storedEvent.sourceId(),
                        namespace,
                        encode(storedEvent.json()),
                        storedEvent.observedAtMillis());
                return new AppendResult(storedEvent, false);
            });
        }
    }

    /** Historical route observations only. Current configuration is never used to assign past service events. */
    public List<ChangeEvent> routeHistory(String namespace, String path, long toMillis) {
        synchronized (monitor) {
            String sql = "SELECT e.payload_json FROM agent_change_event e "
                    + "WHERE e.resource_namespace = ? AND e.source_id = 'rover.routes' "
                    + "AND e.range_from <= ? AND " + ROUTE_MATCH_PREDICATE + " "
                    + "ORDER BY e.range_to DESC, e.event_id DESC LIMIT 1001";
            return select(sql, ChangeEvent.class, namespace, toMillis, path, path, path, path, path);
        }
    }

    public List<ChangeEvent> query(String namespace, ResourceTarget target, TimeRange range,
                                   Set<String> services, int limit) {
        synchronized (monitor) {
            List<Object> args = new ArrayList<>(List.of(
                    namespace,
                    range.fromMillis(),
                    range.toMillis(),
                    range.fromMillis(),
                    range.toMillis()));
            StringBuilder predicate = new StringBuilder();
            switch (target.type()) {
                case ROUTE -> {
                    predicate.append(ROUTE_MATCH_PREDICATE);
                    String value = target.value();
                    args.add(value);
                    args.add(value);
                    args.add(value);
                    args.add(value);
                    args.add(value);
                }
                case SERVICE -> {
                    predicate.append(linkPredicate("SERVICE"));
                    args.add(target.value());
                }
                case INSTANCE -> {
                    predicate.append("(")
                            .append(linkPredicate("INSTANCE"))
                            .append(" OR ")
                            .append(linkPredicate("HOST"))
                            .append(")");
                    args.add(target.value());
                    args.add(target.value());
                }
                default -> throw new IllegalArgumentException("时间线查询必须指定路由、服务或实例");
            }
            for (String service : services) {
                predicate.append(" OR ").append(linkPredicate("SERVICE"));
                args.add(service);
            }
            // Global component config is relevant context, explicitly marked global in its subject.
            predicate.append(" OR (e.event_kind LIKE 'CONFIG_%' AND e.component <> '')");
            args.add(limit);
            String sql = "SELECT e.payload_json FROM agent_change_event e WHERE e.resource_namespace = ? "
                    + "AND ((e.range_to >= ? AND e.range_from <= ?) "
                    + "OR (e.source_id LIKE 'release:%' AND e.observed_at >= ? AND e.observed_at <= ?)) "
                    + "AND (" + predicate + ") "
                    + "ORDER BY e.range_from DESC, e.observed_at DESC, e.event_id DESC LIMIT ?";
            return select(sql, ChangeEvent.class, args.toArray());
        }
    }

    private AppendResult findExistingRelease(String namespace, ChangeEvent event, String intentDigest) {
        String sql = "SELECT payload_json, intent_digest FROM agent_change_event "
                + "WHERE resource_namespace = ? AND source_id = ? AND source_event_id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, event.sourceId());
            ps.setString(3, event.sourceEventId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    if (!intentDigest.equals(rs.getString(2))) {
                        throw new Conflict("同一发布事件号携带了不同内容");
                    }
                    return new AppendResult(decode(rs.getString(1), ChangeEvent.class), true);
                }
            }
            return null;
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private ChangeEvent annotateOutOfOrderIfNeeded(String namespace, ChangeEvent event) {
        String sql = "SELECT MAX(range_from) FROM agent_change_event WHERE resource_namespace = ? AND source_id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, event.sourceId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getLong(1) > event.occurrenceRange().fromMillis()) {
                    List<String> limits = new ArrayList<>(event.limitations());
                    limits.add("同一来源已有更晚的源时间：本事件乱序或迟到到达，不能以接收顺序代表发生顺序。");
                    return new ChangeEvent(
                            event.eventId(),
                            event.scope(),
                            event.controlTargetId(),
                            event.sourceId(),
                            event.sourceEventId(),
                            event.kind(),
                            event.occurredAtMillis(),
                            event.observedAtMillis(),
                            event.occurrenceRange(),
                            event.subject(),
                            event.facts(),
                            limits);
                }
            }
            return event;
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private static String linkPredicate(String kind) {
        return "EXISTS(SELECT 1 FROM agent_change_link l WHERE l.resource_namespace = e.resource_namespace "
                + "AND l.event_id = e.event_id AND l.link_kind = '" + kind + "' AND l.resource_id = ?)";
    }

    private void insert(String namespace, ChangeEvent event, String intentDigest) {
        Subject subject = event.subject();
        update(
                "INSERT INTO agent_change_event(resource_namespace, event_id, source_id, source_event_id, "
                        + "event_kind, range_from, range_to, observed_at, route_id, route_prefix, component, "
                        + "intent_digest, payload_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                namespace,
                event.eventId(),
                event.sourceId(),
                event.sourceEventId(),
                event.kind(),
                event.occurrenceRange().fromMillis(),
                event.occurrenceRange().toMillis(),
                event.observedAtMillis(),
                text(subject.routeId()),
                text(subject.businessPrefix()),
                text(subject.component()),
                intentDigest,
                encode(event));
        for (String service : subject.services()) {
            link(namespace, event.eventId(), "SERVICE", service);
        }
        link(namespace, event.eventId(), "INSTANCE", subject.instanceId());
        link(namespace, event.eventId(), "HOST", subject.hostPort());
    }

    private void link(String namespace, String eventId, String kind, String value) {
        if (value != null && !value.isBlank()) {
            update("INSERT INTO agent_change_link VALUES (?, ?, ?, ?)", namespace, eventId, kind, value);
        }
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private <T> List<T> select(String sql, Class<T> type, Object... args) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> result = new ArrayList<>();
                while (rs.next()) {
                    result.add(decode(rs.getString(1), type));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private int update(String sql, Object... args) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    private <T> T transaction(Supplier<T> work) {
        try {
            boolean autoCommit = connection.getAutoCommit();
            if (!autoCommit) {
                return work.get();
            }
            connection.setAutoCommit(false);
            try {
                T result = work.get();
                connection.commit();
                return result;
            } catch (RuntimeException ex) {
                connection.rollback();
                throw ex;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception ex) {
            throw failure(ex);
        }
    }

    private static <T> T decode(String json, Class<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (Exception ex) {
            throw failure(ex);
        }
    }

    private static IllegalStateException failure(Exception ex) {
        return new IllegalStateException("持久变更时间线操作失败", ex);
    }
}
