package com.rover.agent.runtime.repository;

import com.rover.agent.core.model.ConfigActionIntent;
import com.rover.agent.core.model.ConfigActionStatus;
import com.rover.agent.core.model.GatewayConfigAction;
import com.rover.agent.core.repository.ActionUpdateConflictException;
import com.rover.agent.core.repository.GatewayConfigActionRepository;
import com.rover.agent.core.util.AuditActor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Gateway 配置变更动作的独立 JDBC 仓储实现。
 * 配置变更意图与传统路由权重动作结构不同，单独落表并以乐观锁控制状态流转。
 */
final class JdbcGatewayConfigActionRepository implements GatewayConfigActionRepository {

    private final AgentJdbcTemplate jdbc;

    JdbcGatewayConfigActionRepository(AgentJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public GatewayConfigAction save(GatewayConfigAction action) {
        return jdbc.inTransaction(() -> {
            GatewayConfigAction current = find(action.actionId()).orElse(null);
            boolean versionConflict = current == null
                    ? action.version() != 0
                    : current.version() != action.version();
            if (versionConflict) {
                throw new ActionUpdateConflictException(action.actionId());
            }
            if (current != null) {
                action.requireSameIntent(current);
            }
            Object[] values = {
                    action.sessionId(),
                    AgentJdbcTemplate.blankToNull(action.incidentId()),
                    AgentJdbcTemplate.blankToNull(action.taskId()),
                    AgentJdbcTemplate.blankToNull(action.requestedBy()),
                    AgentJdbcTemplate.toJson(action.intent()),
                    action.intentHash(),
                    action.policyVersion(),
                    AgentJdbcTemplate.toJson(action.approvals()),
                    action.operationId(),
                    AgentJdbcTemplate.blankToNull(action.compensatesActionId()),
                    action.status().name(),
                    AgentJdbcTemplate.blankToNull(action.errorMessage()),
                    action.createdAtMillis(),
                    action.updatedAtMillis(),
                    action.expiresAtMillis()
            };
            if (current == null) {
                jdbc.run(
                        "INSERT INTO agent_gateway_config_action(session_id, incident_id, task_id, requested_by, "
                                + "intent_json, intent_hash, policy_version, approvals_json, operation_id, "
                                + "compensates_action_id, status, error_message, created_at, updated_at, "
                                + "expires_at, version, action_id) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
                        AgentJdbcTemplate.append(values, action.actionId()));
            } else {
                Object[] updateArgs = AgentJdbcTemplate.append(
                        AgentJdbcTemplate.append(values, action.actionId()),
                        action.version());
                int changed = jdbc.run(
                        "UPDATE agent_gateway_config_action SET session_id = ?, incident_id = ?, task_id = ?, "
                                + "requested_by = ?, intent_json = ?, intent_hash = ?, policy_version = ?, "
                                + "approvals_json = ?, operation_id = ?, compensates_action_id = ?, status = ?, "
                                + "error_message = ?, created_at = ?, updated_at = ?, expires_at = ?, "
                                + "version = version + 1 WHERE action_id = ? AND version = ?",
                        updateArgs);
                if (changed != 1) {
                    throw new ActionUpdateConflictException(action.actionId());
                }
            }
            String actor = AuditActor.current(action.approvals().isEmpty()
                    ? action.requestedBy()
                    : action.approvals().get(action.approvals().size() - 1).approver());
            jdbc.appendAudit(
                    "GATEWAY_CONFIG_ACTION_" + action.status().name(),
                    action.actionId(),
                    actor,
                    action.intent().targetNamespace(),
                    action);
            return action.withVersion(action.version() + 1);
        });
    }

    @Override
    public Optional<GatewayConfigAction> find(String id) {
        return jdbc.withLock(() -> jdbc.queryOne(
                "SELECT * FROM agent_gateway_config_action WHERE action_id = ?",
                JdbcGatewayConfigActionRepository::readRow,
                id));
    }

    @Override
    public Optional<GatewayConfigAction> findCompensation(String id) {
        return jdbc.withLock(() -> jdbc.queryOne(
                "SELECT * FROM agent_gateway_config_action WHERE compensates_action_id = ? "
                        + "ORDER BY created_at, action_id LIMIT 1",
                JdbcGatewayConfigActionRepository::readRow,
                id));
    }

    @Override
    public List<GatewayConfigAction> bySession(String sessionId) {
        return jdbc.withLock(() -> jdbc.query(
                "SELECT * FROM agent_gateway_config_action WHERE session_id = ? ORDER BY created_at DESC, action_id",
                JdbcGatewayConfigActionRepository::readRow,
                sessionId));
    }

    @Override
    public boolean hasNonTerminalForSession(String sessionId) {
        return jdbc.withLock(() -> jdbc.queryOne(
                "SELECT 1 FROM agent_gateway_config_action WHERE session_id = ? "
                        + "AND status NOT IN (?, ?, ?, ?, ?) LIMIT 1",
                row -> row.getInt(1),
                sessionId,
                ConfigActionStatus.APPLIED.name(),
                ConfigActionStatus.PRECONDITION_FAILED.name(),
                ConfigActionStatus.FAILED.name(),
                ConfigActionStatus.REJECTED.name(),
                ConfigActionStatus.EXPIRED.name()).isPresent());
    }

    @Override
    public List<GatewayConfigAction> byStatus(Set<ConfigActionStatus> statuses, int limit) {
        if (statuses == null || statuses.isEmpty() || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("config action status query is invalid");
        }
        return jdbc.withLock(() -> {
            String marks = String.join(",", Collections.nCopies(statuses.size(), "?"));
            Object[] args = new Object[statuses.size() + 1];
            int index = 0;
            for (ConfigActionStatus status : statuses) {
                args[index++] = status.name();
            }
            args[index] = limit;
            return jdbc.query(
                    "SELECT * FROM agent_gateway_config_action WHERE status IN (" + marks
                            + ") ORDER BY updated_at DESC, action_id LIMIT ?",
                    JdbcGatewayConfigActionRepository::readRow,
                    args);
        });
    }

    @Override
    public Optional<GatewayConfigAction> transition(String id, ConfigActionStatus expected,
                                                    UnaryOperator<GatewayConfigAction> mutation) {
        return jdbc.inTransaction(() -> {
            GatewayConfigAction current = find(id).orElse(null);
            if (current == null || current.status() != expected) {
                return Optional.empty();
            }
            GatewayConfigAction next = mutation.apply(current);
            if (!id.equals(next.actionId())) {
                throw new IllegalArgumentException("配置动作 ID 不可更改");
            }
            next.requireSameIntent(current);
            Object[] values = {
                    AgentJdbcTemplate.blankToNull(next.incidentId()),
                    AgentJdbcTemplate.blankToNull(next.taskId()),
                    AgentJdbcTemplate.blankToNull(next.requestedBy()),
                    AgentJdbcTemplate.toJson(next.intent()),
                    next.intentHash(),
                    next.policyVersion(),
                    AgentJdbcTemplate.toJson(next.approvals()),
                    next.operationId(),
                    AgentJdbcTemplate.blankToNull(next.compensatesActionId()),
                    next.status().name(),
                    AgentJdbcTemplate.blankToNull(next.errorMessage()),
                    next.updatedAtMillis(),
                    next.expiresAtMillis(),
                    id,
                    current.version(),
                    expected.name()
            };
            int changed = jdbc.run(
                    "UPDATE agent_gateway_config_action SET incident_id = ?, task_id = ?, requested_by = ?, "
                            + "intent_json = ?, intent_hash = ?, policy_version = ?, approvals_json = ?, "
                            + "operation_id = ?, compensates_action_id = ?, status = ?, error_message = ?, "
                            + "updated_at = ?, expires_at = ?, version = version + 1 "
                            + "WHERE action_id = ? AND version = ? AND status = ?",
                    values);
            if (changed != 1) {
                return Optional.empty();
            }
            GatewayConfigAction saved = next.withVersion(current.version() + 1);
            String actor = AuditActor.current(next.approvals().isEmpty()
                    ? next.requestedBy()
                    : next.approvals().get(next.approvals().size() - 1).approver());
            jdbc.appendAudit(
                    "GATEWAY_CONFIG_ACTION_" + next.status().name(),
                    id,
                    actor,
                    next.intent().targetNamespace(),
                    saved);
            return Optional.of(saved);
        });
    }

    static GatewayConfigAction readRow(ResultSet rows) throws SQLException {
        return new GatewayConfigAction(
                rows.getString("action_id"),
                rows.getString("session_id"),
                rows.getString("incident_id"),
                rows.getString("task_id"),
                rows.getString("requested_by"),
                AgentJdbcTemplate.fromJson(rows.getString("intent_json"), ConfigActionIntent.class),
                rows.getString("intent_hash"),
                rows.getString("policy_version"),
                AgentJdbcTemplate.fromJson(rows.getString("approvals_json"), AgentJdbcTemplate.CONFIG_APPROVALS),
                rows.getString("operation_id"),
                rows.getString("compensates_action_id"),
                ConfigActionStatus.valueOf(rows.getString("status")),
                rows.getString("error_message"),
                rows.getLong("created_at"),
                rows.getLong("updated_at"),
                rows.getLong("expires_at"),
                rows.getLong("version"));
    }
}
