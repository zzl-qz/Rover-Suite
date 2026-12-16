package com.rover.agent.runtime.repository;

import com.rover.agent.core.model.AgentMessage;
import com.rover.agent.core.model.Incident;
import com.rover.agent.core.model.IncidentOrigin;
import com.rover.agent.core.model.IncidentStatus;
import com.rover.agent.core.model.MessageRole;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.SessionStatus;
import com.rover.agent.core.model.TargetType;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.repository.AgentMessageRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.repository.GatewayConfigActionRepository;
import com.rover.agent.core.repository.IncidentRepository;
import com.rover.agent.core.util.Texts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * 会话、消息与事件聚合的 JDBC 仓储实现。
 */
final class JdbcSessionRepositories {

    private JdbcSessionRepositories() { }

    static final class Sessions implements AgentSessionRepository {

        private final AgentJdbcTemplate jdbc;
        private final GatewayConfigActionRepository gatewayConfigActions;

        Sessions(AgentJdbcTemplate jdbc, GatewayConfigActionRepository gatewayConfigActions) {
            this.jdbc = jdbc;
            this.gatewayConfigActions = gatewayConfigActions;
        }

        @Override
        public void save(Session session) {
            jdbc.withLock(() -> {
                Object[] values = {
                        AgentJdbcTemplate.blankToNull(session.userId()),
                        session.title(),
                        AgentJdbcTemplate.blankToNull(session.activeIncidentId()),
                        session.status().name(),
                        session.createdAtMillis(),
                        session.lastActiveAtMillis(),
                        AgentJdbcTemplate.toJson(session.scope()),
                        session.targetNamespace(),
                        session.sessionId()
                };
                // 会话上的事件列表不落库：它由 agent_incident.session_id 派生，存两份只会有一天对不上。
                jdbc.upsert(
                        "UPDATE agent_session SET user_id = ?, title = ?, active_incident_id = ?, status = ?, "
                                + "created_at = ?, last_active_at = ?, scope_json = ?, target_namespace = ? "
                                + "WHERE session_id = ?",
                        "INSERT INTO agent_session (user_id, title, active_incident_id, status, created_at, "
                                + "last_active_at, scope_json, target_namespace, session_id) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        values,
                        values);
                return null;
            });
        }

        @Override
        public Optional<Session> find(String sessionId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_session WHERE session_id = ?",
                    JdbcSessionRepositories::readSessionRow,
                    sessionId).map(this::assembleSession));
        }

        @Override
        public List<Session> findByUserId(String userId) {
            return jdbc.withLock(() -> {
                List<SessionRow> rows = userId == null || userId.isBlank()
                        ? jdbc.query(
                                "SELECT * FROM agent_session WHERE user_id IS NULL ORDER BY created_at, session_id",
                                JdbcSessionRepositories::readSessionRow)
                        : jdbc.query(
                                "SELECT * FROM agent_session WHERE user_id = ? ORDER BY created_at, session_id",
                                JdbcSessionRepositories::readSessionRow,
                                userId);
                return rows.stream().map(this::assembleSession).toList();
            });
        }

        @Override
        public List<Session> listAll() {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_session ORDER BY created_at, session_id",
                    JdbcSessionRepositories::readSessionRow).stream()
                    .map(this::assembleSession)
                    .toList());
        }

        @Override
        public void remove(String sessionId) {
            jdbc.withLock(() -> {
                if (gatewayConfigActions.hasNonTerminalForSession(sessionId)) {
                    throw new IllegalStateException("会话存在未决 Gateway 配置动作，不能删除其原操作号");
                }
                // 外键级联：会话下的事件、消息与任务一并清掉，不留孤儿。
                jdbc.run("DELETE FROM agent_session WHERE session_id = ?", sessionId);
                return null;
            });
        }

        private Session assembleSession(SessionRow row) {
            List<String> incidentIds = jdbc.query(
                    "SELECT incident_id FROM agent_incident WHERE session_id = ? ORDER BY created_at, incident_id",
                    result -> result.getString(1),
                    row.sessionId());
            return new Session(
                    row.sessionId(),
                    row.userId(),
                    row.title(),
                    row.activeIncidentId(),
                    row.status(),
                    row.createdAtMillis(),
                    row.lastActiveAtMillis(),
                    incidentIds).withScope(row.scope(), row.targetNamespace());
        }
    }

    static final class Messages implements AgentMessageRepository {

        private final AgentJdbcTemplate jdbc;

        Messages(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public void save(AgentMessage message) {
            jdbc.withLock(() -> {
                Object[] values = {
                        message.sessionId(),
                        message.role().name(),
                        message.content(),
                        AgentJdbcTemplate.blankToNull(message.relatedTaskId()),
                        message.createdAtMillis(),
                        message.messageId()
                };
                // 自增 seq 只在首次落库时分配，之后重写同一条消息不会改变它在会话里的位置。
                jdbc.upsert(
                        "UPDATE agent_message SET session_id = ?, role = ?, content = ?, related_task_id = ?, "
                                + "created_at = ? WHERE message_id = ?",
                        "INSERT INTO agent_message (session_id, role, content, related_task_id, created_at, "
                                + "message_id) VALUES (?, ?, ?, ?, ?, ?)",
                        values,
                        values);
                return null;
            });
        }

        @Override
        public List<AgentMessage> bySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_message WHERE session_id = ? ORDER BY seq",
                    JdbcSessionRepositories::readMessage,
                    sessionId));
        }

        @Override
        public List<AgentMessage> listAll() {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_message ORDER BY seq",
                    JdbcSessionRepositories::readMessage));
        }

        @Override
        public Optional<AgentMessage> oldest() {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_message ORDER BY seq LIMIT 1",
                    JdbcSessionRepositories::readMessage));
        }

        @Override
        public void remove(String messageId) {
            jdbc.withLock(() -> {
                jdbc.run("DELETE FROM agent_message WHERE message_id = ?", messageId);
                return null;
            });
        }

        @Override
        public int removeBySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_message WHERE session_id = ?", sessionId));
        }
    }

    static final class Incidents implements IncidentRepository {

        private final AgentJdbcTemplate jdbc;

        Incidents(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public void save(Incident incident) {
            jdbc.withLock(() -> {
                ResourceTarget target = targetOf(incident.target());
                Object[] values = {
                        incident.sessionId(),
                        incident.origin().name(),
                        incident.status().name(),
                        incident.title(),
                        incident.summary(),
                        target.type().name(),
                        target.value(),
                        incident.timeRange().fromMillis(),
                        incident.timeRange().toMillis(),
                        incident.createdAtMillis(),
                        System.currentTimeMillis(),
                        incident.triggeredBy(),
                        incident.incidentId()
                };
                jdbc.upsert(
                        "UPDATE agent_incident SET session_id = ?, origin = ?, status = ?, title = ?, summary = ?, "
                                + "target_type = ?, target_key = ?, time_from = ?, time_to = ?, created_at = ?, "
                                + "updated_at = ?, triggered_by = ?, version = version + 1 WHERE incident_id = ?",
                        "INSERT INTO agent_incident (session_id, origin, status, title, summary, target_type, "
                                + "target_key, time_from, time_to, created_at, updated_at, triggered_by, version, "
                                + "incident_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
                        values,
                        values);
                return null;
            });
        }

        @Override
        public Optional<Incident> find(String incidentId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_incident WHERE incident_id = ?",
                    JdbcSessionRepositories::readIncidentRow,
                    incidentId).map(this::assembleIncident));
        }

        /**
         * 追加任务并置为调查中。
         *
         * <p>任务关联由 {@code agent_task.incident_id} 反向派生（见 {@link #assembleIncident}），
         * 这里只原子更新状态与时间戳，避免「读旧快照再整行写回」覆盖并发写入的摘要。
         */
        @Override
        public boolean appendTaskAndMarkInvestigating(String incidentId, String taskId, long nowMillis) {
            return jdbc.withLock(() -> jdbc.run(
                    "UPDATE agent_incident SET status = ?, updated_at = ?, version = version + 1 "
                            + "WHERE incident_id = ?",
                    IncidentStatus.INVESTIGATING.name(), nowMillis, incidentId) > 0);
        }

        /** 只更新摘要与状态，不碰 taskIds。 */
        @Override
        public boolean updateSummary(String incidentId, String summary, boolean resolved, long nowMillis) {
            return jdbc.withLock(() -> jdbc.run(
                    "UPDATE agent_incident SET summary = ?, status = ?, updated_at = ?, version = version + 1 "
                            + "WHERE incident_id = ?",
                    summary == null ? "" : summary,
                    resolved ? IncidentStatus.RESOLVED.name() : IncidentStatus.INVESTIGATING.name(),
                    nowMillis, incidentId) > 0);
        }

        @Override
        public List<Incident> listAll() {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_incident ORDER BY created_at, incident_id",
                    JdbcSessionRepositories::readIncidentRow).stream()
                    .map(this::assembleIncident)
                    .toList());
        }

        @Override
        public List<Incident> bySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_incident WHERE session_id = ? ORDER BY created_at, incident_id",
                    JdbcSessionRepositories::readIncidentRow,
                    sessionId).stream()
                    .map(this::assembleIncident)
                    .toList());
        }

        @Override
        public void remove(String incidentId) {
            jdbc.withLock(() -> {
                // 外键：指向它的事件指针被置空；它挂着的任务保留，但不再指向任何一个事件。
                jdbc.run("DELETE FROM agent_incident WHERE incident_id = ?", incidentId);
                return null;
            });
        }

        @Override
        public int removeBySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_incident WHERE session_id = ?", sessionId));
        }

        private Incident assembleIncident(IncidentRow row) {
            List<String> taskIds = jdbc.query(
                    "SELECT task_id FROM agent_task WHERE incident_id = ? ORDER BY created_at, task_id",
                    result -> result.getString(1),
                    row.incidentId());
            return new Incident(
                    row.incidentId(),
                    row.sessionId(),
                    row.origin(),
                    row.title(),
                    row.status(),
                    row.target(),
                    row.timeRange(),
                    row.summary(),
                    row.createdAtMillis(),
                    row.updatedAtMillis(),
                    taskIds,
                    row.triggeredBy());
        }
    }

    static ResourceTarget targetOf(ResourceTarget target) {
        return target == null ? ResourceTarget.unknown() : target;
    }

    static ResourceTarget readTarget(ResultSet rows) throws SQLException {
        String type = rows.getString("target_type");
        return type == null
                ? ResourceTarget.unknown()
                : new ResourceTarget(TargetType.valueOf(type), Texts.raw(rows.getString("target_key")));
    }

    private static SessionRow readSessionRow(ResultSet rows) throws SQLException {
        return new SessionRow(
                rows.getString("session_id"),
                AgentJdbcTemplate.blankToNull(rows.getString("user_id")),
                rows.getString("title"),
                AgentJdbcTemplate.blankToNull(rows.getString("active_incident_id")),
                SessionStatus.valueOf(rows.getString("status")),
                rows.getLong("created_at"),
                rows.getLong("last_active_at"),
                AgentJdbcTemplate.fromJson(rows.getString("scope_json"), ResourceScope.class),
                Texts.raw(rows.getString("target_namespace")));
    }

    private static AgentMessage readMessage(ResultSet rows) throws SQLException {
        return new AgentMessage(
                rows.getString("message_id"),
                rows.getString("session_id"),
                MessageRole.valueOf(rows.getString("role")),
                rows.getString("content"),
                rows.getLong("created_at"),
                AgentJdbcTemplate.blankToNull(rows.getString("related_task_id")));
    }

    private static IncidentRow readIncidentRow(ResultSet rows) throws SQLException {
        // 未指定时间范围落库时是两列 NULL：读回来仍是 TimeRange.unspecified()，语义与运行时一致。
        boolean unspecified = rows.getObject("time_from") == null;
        TimeRange timeRange = unspecified
                ? TimeRange.unspecified()
                : new TimeRange(rows.getLong("time_from"), rows.getLong("time_to"));
        return new IncidentRow(
                rows.getString("incident_id"),
                rows.getString("session_id"),
                IncidentOrigin.valueOf(rows.getString("origin")),
                IncidentStatus.valueOf(rows.getString("status")),
                rows.getString("title"),
                Texts.raw(rows.getString("summary")),
                readTarget(rows),
                timeRange,
                rows.getLong("created_at"),
                rows.getLong("updated_at"),
                rows.getString("triggered_by"));
    }

    private record SessionRow(
            String sessionId,
            String userId,
            String title,
            String activeIncidentId,
            SessionStatus status,
            long createdAtMillis,
            long lastActiveAtMillis,
            ResourceScope scope,
            String targetNamespace) { }

    private record IncidentRow(
            String incidentId,
            String sessionId,
            IncidentOrigin origin,
            IncidentStatus status,
            String title,
            String summary,
            ResourceTarget target,
            TimeRange timeRange,
            long createdAtMillis,
            long updatedAtMillis,
            String triggeredBy) { }
}
