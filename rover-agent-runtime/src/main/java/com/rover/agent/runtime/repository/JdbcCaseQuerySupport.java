package com.rover.agent.runtime.repository;

import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.event.TaskEventType;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.GatewayConfigAction;
import com.rover.agent.core.model.IncidentRetrospective;
import com.rover.agent.core.model.KnowledgeDocumentVersion;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.model.TaskView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 审计日志读取与案例（Case）维度的有界投影查询。
 */
final class JdbcCaseQuerySupport {

    private final AgentJdbcTemplate jdbc;
    private final JdbcActionRepositories.Actions actions;

    JdbcCaseQuerySupport(AgentJdbcTemplate jdbc, JdbcActionRepositories.Actions actions) {
        this.jdbc = jdbc;
        this.actions = actions;
    }

    List<JdbcAgentStore.Audit> audit(String namespace, long after, int limit) {
        int boundedLimit = Math.max(1, Math.min(1000, limit));
        return jdbc.withLock(() -> jdbc.query(
                "SELECT * FROM agent_audit WHERE resource_namespace = ? AND audit_id > ? ORDER BY audit_id LIMIT ?",
                JdbcCaseQuerySupport::readAuditRow,
                namespace,
                after,
                boundedLimit));
    }

    /** Bounded audit history for case actions and scoped retrospective review decisions. */
    List<JdbcAgentStore.Audit> caseAudit(String incidentId, String sessionId, String namespace,
                                         ResourceScope scope, int limit) {
        if (incidentId == null || incidentId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || namespace == null || namespace.isBlank()
                || scope == null
                || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case audit query is invalid");
        }
        return jdbc.withLock(() -> jdbc.query(
                "SELECT a.* FROM agent_audit a WHERE ((a.resource_namespace = ? AND ("
                        + "a.aggregate_id IN (SELECT action_id FROM agent_action WHERE session_id = ? AND incident_id = ?) "
                        + "OR a.aggregate_id IN (SELECT action_id FROM agent_gateway_config_action "
                        + "WHERE session_id = ? AND incident_id = ?))) "
                        + "OR EXISTS (SELECT 1 FROM agent_incident_retrospective r "
                        + "JOIN agent_knowledge_document k ON k.document_id = r.document_id "
                        + "WHERE r.incident_id = ? AND k.organization_id = ? AND k.team_id = ? "
                        + "AND k.environment_id = ? AND a.resource_namespace = k.environment_id AND ("
                        + "(a.aggregate_id = r.incident_id "
                        + "AND a.event_kind = 'INCIDENT_RETROSPECTIVE_DRAFT_CREATED') OR "
                        + "(a.aggregate_id LIKE CONCAT(r.document_id, ':%') "
                        + "AND a.event_kind IN ('KNOWLEDGE_APPROVED','KNOWLEDGE_REJECTED','KNOWLEDGE_REVOKED'))))) "
                        + "ORDER BY a.audit_id DESC LIMIT ?",
                JdbcCaseQuerySupport::readAuditRow,
                namespace,
                sessionId,
                incidentId,
                sessionId,
                incidentId,
                incidentId,
                scope.organizationId(),
                scope.teamId(),
                scope.environmentId(),
                limit).stream()
                .sorted(Comparator.comparingLong(JdbcAgentStore.Audit::createdAtMillis)
                        .thenComparingLong(JdbcAgentStore.Audit::id))
                .toList());
    }

    List<TaskEvent> caseTaskEvents(String incidentId, String sessionId, int limit) {
        if (incidentId == null || incidentId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case task event query is invalid");
        }
        return jdbc.withLock(() -> {
            List<TaskEventType> lifecycleTypes = Arrays.stream(TaskEventType.values())
                    .filter(type -> type != TaskEventType.SNAPSHOT
                            && type != TaskEventType.ANALYSIS_DELTA
                            && type != TaskEventType.THINKING_DELTA)
                    .toList();
            String filter = lifecycleTypes.stream()
                    .map(type -> "?")
                    .collect(Collectors.joining(","));
            Object[] args = new Object[lifecycleTypes.size() + 3];
            args[0] = incidentId;
            args[1] = sessionId;
            for (int i = 0; i < lifecycleTypes.size(); i++) {
                args[i + 2] = lifecycleTypes.get(i).name();
            }
            args[args.length - 1] = limit;
            return jdbc.query(
                    "SELECT o.event_json FROM agent_task_outbox o JOIN agent_task t ON t.task_id = o.task_id "
                            + "WHERE t.incident_id = ? AND t.session_id = ? AND o.event_type IN (" + filter + ") "
                            + "ORDER BY o.created_at DESC, o.task_id DESC, o.event_id DESC LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), TaskEvent.class),
                    args).stream()
                    .sorted(Comparator.comparingLong(TaskEvent::timestampMillis)
                            .thenComparingLong(TaskEvent::eventId))
                    .toList();
        });
    }

    List<TaskView> caseTasks(String incidentId, String sessionId, int limit) {
        if (incidentId == null || incidentId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case task query is invalid");
        }
        return jdbc.withLock(() -> JdbcTaskRepositories.assembleAll(
                jdbc,
                jdbc.query(
                        "SELECT * FROM agent_task WHERE incident_id = ? AND session_id = ? "
                                + "ORDER BY created_at DESC, task_id DESC LIMIT ?",
                        JdbcTaskRepositories::readTaskRow,
                        incidentId,
                        sessionId,
                        limit)).stream()
                .sorted(Comparator.comparingLong(TaskView::createdAtMillis)
                        .thenComparing(TaskView::taskId))
                .toList());
    }

    List<AgentAction> caseActions(String incidentId, String sessionId, int limit) {
        if (incidentId == null || incidentId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case action query is invalid");
        }
        return jdbc.withLock(() -> jdbc.query(
                "SELECT * FROM agent_action WHERE incident_id = ? AND session_id = ? "
                        + "ORDER BY created_at DESC, action_id DESC LIMIT ?",
                actions::readActionRow,
                incidentId,
                sessionId,
                limit).stream()
                .sorted(Comparator.comparingLong(AgentAction::createdAtMillis)
                        .thenComparing(AgentAction::actionId))
                .toList());
    }

    List<GatewayConfigAction> caseConfigActions(String incidentId, String sessionId, int limit) {
        if (incidentId == null || incidentId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case config action query is invalid");
        }
        return jdbc.withLock(() -> jdbc.query(
                "SELECT * FROM agent_gateway_config_action WHERE incident_id = ? AND session_id = ? "
                        + "ORDER BY created_at DESC, action_id DESC LIMIT ?",
                JdbcGatewayConfigActionRepository::readRow,
                incidentId,
                sessionId,
                limit).stream()
                .sorted(Comparator.comparingLong(GatewayConfigAction::createdAtMillis)
                        .thenComparing(GatewayConfigAction::actionId))
                .toList());
    }

    List<KnowledgeDocumentVersion> caseRetrospectives(ResourceScope scope, String incidentId, int limit) {
        if (scope == null || incidentId == null || incidentId.isBlank() || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case retrospective query is invalid");
        }
        return jdbc.withLock(() -> jdbc.query(
                "SELECT k.payload_json FROM agent_knowledge_document k "
                        + "JOIN agent_incident_retrospective r ON r.document_id = k.document_id "
                        + "WHERE r.incident_id = ? AND k.organization_id = ? AND k.team_id = ? "
                        + "AND k.environment_id = ? "
                        + "ORDER BY k.created_at DESC, k.document_id, k.document_version DESC LIMIT ?",
                row -> AgentJdbcTemplate.fromJson(row.getString(1), KnowledgeDocumentVersion.class),
                incidentId,
                scope.organizationId(),
                scope.teamId(),
                scope.environmentId(),
                limit));
    }

    List<IncidentRetrospective> caseRetrospectiveDrafts(ResourceScope scope, String incidentId, int limit) {
        if (scope == null || incidentId == null || incidentId.isBlank() || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("case retrospective query is invalid");
        }
        return jdbc.withLock(() -> jdbc.query(
                "SELECT r.payload_json FROM agent_incident_retrospective r "
                        + "JOIN agent_knowledge_document k ON k.document_id = r.document_id "
                        + "WHERE r.incident_id = ? AND k.organization_id = ? AND k.team_id = ? "
                        + "AND k.environment_id = ? "
                        + "ORDER BY r.created_at DESC, r.document_id LIMIT ?",
                row -> AgentJdbcTemplate.fromJson(row.getString(1), IncidentRetrospective.class),
                incidentId,
                scope.organizationId(),
                scope.teamId(),
                scope.environmentId(),
                limit));
    }

    private static JdbcAgentStore.Audit readAuditRow(ResultSet row) throws SQLException {
        return new JdbcAgentStore.Audit(
                row.getLong("audit_id"),
                row.getString("event_kind"),
                row.getString("aggregate_id"),
                row.getString("actor"),
                row.getString("resource_namespace"),
                row.getString("payload_json"),
                row.getLong("created_at"));
    }
}
