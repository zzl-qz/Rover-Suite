package com.rover.agent.runtime.repository;

import com.rover.agent.core.model.ActionApproval;
import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.ActionType;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.WeightRequestUnit;
import com.rover.agent.core.repository.ActionCommandRepository;
import com.rover.agent.core.repository.ActionEffectVerificationRepository;
import com.rover.agent.core.repository.ActionUpdateConflictException;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.util.AuditActor;
import com.rover.agent.core.util.Texts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 路由变更动作、持久执行命令队列与业务效果验证的 JDBC 仓储实现。
 */
final class JdbcActionRepositories {

    private JdbcActionRepositories() { }

    /** 变更记录的 JDBC 存储，通过条件 UPDATE 的影响行数实现状态 CAS。 */
    static final class Actions implements AgentActionRepository {

        private final AgentJdbcTemplate jdbc;
        private final AgentSessionRepository sessions;

        Actions(AgentJdbcTemplate jdbc, AgentSessionRepository sessions) {
            this.jdbc = jdbc;
            this.sessions = sessions;
        }

        @Override
        public AgentAction save(AgentAction action) {
            if (writeAction(action, null) == 0) {
                throw new ActionUpdateConflictException(action.actionId());
            }
            return action.withVersion(Math.addExact(action.version(), 1L));
        }

        @Override
        public Optional<AgentAction> find(String actionId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_action WHERE action_id = ?",
                    this::readActionRow,
                    actionId));
        }

        @Override
        public List<AgentAction> bySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_action WHERE session_id = ? ORDER BY created_at DESC, action_id",
                    this::readActionRow,
                    sessionId));
        }

        @Override
        public List<AgentAction> byStatus(Set<ActionStatus> statuses, int limit) {
            if (statuses == null || statuses.isEmpty() || limit < 1 || limit > 1000) {
                throw new IllegalArgumentException("action status query is invalid");
            }
            return jdbc.withLock(() -> {
                String marks = String.join(",", Collections.nCopies(statuses.size(), "?"));
                Object[] values = new Object[statuses.size() + 1];
                int index = 0;
                for (ActionStatus status : statuses) {
                    values[index++] = status.name();
                }
                values[index] = limit;
                return jdbc.query(
                        "SELECT * FROM agent_action WHERE status IN (" + marks
                                + ") ORDER BY updated_at DESC, action_id LIMIT ?",
                        this::readActionRow,
                        values);
            });
        }

        @Override
        public List<RemediationPlan> planVersions(String planId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT plan_json FROM agent_remediation_plan WHERE plan_id = ? ORDER BY plan_version",
                    rows -> AgentJdbcTemplate.fromJson(rows.getString("plan_json"), RemediationPlan.class),
                    planId));
        }

        @Override
        public List<ActionApproval> approvals(String actionId, ActionApproval.Stage stage, int planVersion,
                                              String planHash, String policyVersion) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_action_approval WHERE action_id = ? AND approval_stage = ? "
                            + "AND plan_version = ? AND plan_hash = ? AND policy_version = ? "
                            + "ORDER BY approved_at, approver",
                    row -> new ActionApproval(
                            row.getString("action_id"),
                            ActionApproval.Stage.valueOf(row.getString("approval_stage")),
                            row.getInt("plan_version"),
                            row.getString("plan_hash"),
                            row.getString("policy_version"),
                            row.getString("approver"),
                            row.getLong("approved_at")),
                    actionId,
                    stage.name(),
                    planVersion,
                    planHash,
                    policyVersion));
        }

        @Override
        public boolean recordApproval(ActionApproval approval) {
            return jdbc.inTransaction(() -> {
                AgentAction current = find(approval.actionId())
                        .orElseThrow(() -> new ActionUpdateConflictException(approval.actionId()));
                ActionStatus expected = approval.stage() == ActionApproval.Stage.APPLY
                        ? ActionStatus.PENDING_APPROVAL
                        : ActionStatus.SUCCESS;
                int planVersion = current.plan() == null
                        ? ActionApproval.LEGACY_PLAN_VERSION
                        : current.plan().planVersion();
                String planHash = current.plan() == null
                        ? ActionApproval.LEGACY_PLAN_HASH
                        : current.plan().planHash();
                if (current.status() != expected
                        || approval.planVersion() != planVersion
                        || !approval.planHash().equals(planHash)) {
                    throw new ActionUpdateConflictException(approval.actionId());
                }
                boolean inserted = jdbc.insertIgnoringUniqueViolation(
                        "INSERT INTO agent_action_approval(action_id, approval_stage, plan_version, plan_hash, "
                                + "policy_version, approver, approved_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        "保存审批回执失败",
                        approval.actionId(),
                        approval.stage().name(),
                        approval.planVersion(),
                        approval.planHash(),
                        approval.policyVersion(),
                        approval.approver(),
                        approval.approvedAtMillis());
                if (!inserted) {
                    return false;
                }
                String namespace = sessions.find(current.sessionId()).map(Session::targetNamespace).orElse("");
                jdbc.appendAudit(
                        "ACTION_APPROVAL_RECORDED",
                        approval.actionId(),
                        approval.approver(),
                        namespace,
                        approval);
                return true;
            });
        }

        @Override
        public Optional<AgentAction> transition(String actionId, ActionStatus expected,
                                                UnaryOperator<AgentAction> mutation) {
            return jdbc.withLock(() -> {
                AgentAction current = jdbc.queryOne(
                        "SELECT * FROM agent_action WHERE action_id = ?",
                        this::readActionRow,
                        actionId).orElse(null);
                if (current == null || current.status() != expected) {
                    return Optional.empty();
                }
                AgentAction moved = mutation.apply(current);
                if (!actionId.equals(moved.actionId())) {
                    throw new IllegalArgumentException("状态迁移不能改变变更 ID");
                }
                moved = moved.withVersion(current.version());
                if (writeAction(moved, expected) == 0) {
                    return Optional.empty();
                }
                return Optional.of(moved.withVersion(Math.addExact(current.version(), 1L)));
            });
        }

        @Override
        public int removeBySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_action WHERE session_id = ?", sessionId));
        }

        AgentAction readActionRow(ResultSet rows) throws SQLException {
            String actionId = rows.getString("action_id");
            return new AgentAction(
                    actionId,
                    rows.getString("session_id"),
                    rows.getString("incident_id"),
                    rows.getString("task_id"),
                    ActionType.valueOf(rows.getString("action_type")),
                    ActionStatus.valueOf(rows.getString("status")),
                    Texts.raw(rows.getString("route_id")),
                    Texts.raw(rows.getString("business_prefix")),
                    Texts.raw(rows.getString("service_name")),
                    Texts.raw(rows.getString("target_group")),
                    rows.getInt("before_weight"),
                    rows.getInt("desired_weight"),
                    rows.getInt("requested_value"),
                    unitOrNull(rows, "requested_unit"),
                    rows.getDouble("before_traffic_percent"),
                    rows.getDouble("desired_traffic_percent"),
                    rows.getInt("expected_revision"),
                    rows.getString("apply_operation_id"),
                    AgentJdbcTemplate.intOrNull(rows, "applied_revision"),
                    rows.getString("rollback_operation_id"),
                    rows.getString("requested_by"),
                    rows.getString("approved_by"),
                    rows.getLong("approved_at"),
                    AgentJdbcTemplate.orEmpty(
                            AgentJdbcTemplate.fromJson(rows.getString("preview_json"), AgentJdbcTemplate.STRINGS)),
                    Texts.raw(rows.getString("impact")),
                    rows.getString("error_message"),
                    rows.getLong("created_at"),
                    rows.getLong("updated_at"),
                    rows.getLong("version"))
                    .withResourceRef(
                            AgentJdbcTemplate.fromJson(rows.getString("resource_ref_json"), ResourceRef.class))
                    .withPlan(planForAction(actionId).orElse(null));
        }

        /**
         * 按行版本写入；更新失败不能退化为插入，避免复活已删除记录。
         *
         * @param expectedStatus 非空时作为更新的状态条件（CAS）；返回受影响行数，0 表示状态已被别人改过
         */
        private int writeAction(AgentAction action, ActionStatus expectedStatus) {
            return jdbc.inTransaction(() -> {
                AgentAction current = find(action.actionId()).orElse(null);
                boolean versionMismatch = current == null
                        ? action.version() != 0
                        : action.version() == 0 || action.version() != current.version();
                if (versionMismatch) {
                    return 0;
                }
                if (expectedStatus != null && (current == null || current.status() != expectedStatus)) {
                    return 0;
                }
                if (current != null) {
                    action.requireSameIntent(current);
                    if (current.status() == ActionStatus.SUPERSEDED && action.status() != current.status()) {
                        throw new ActionUpdateConflictException(action.actionId());
                    }
                    if (action.plan() != null
                            && action.status() == ActionStatus.EXECUTING
                            && latestPlan(action.plan().planId()).planVersion() != action.plan().planVersion()) {
                        throw new ActionUpdateConflictException(action.actionId());
                    }
                } else {
                    // 删除工作区只删除运行记录；不得重用历史动作 ID 继承旧计划或审批权限。
                    if (planForAction(action.actionId()).isPresent()) {
                        throw new ActionUpdateConflictException(action.actionId());
                    }
                    AgentAction parent = validateNewPlan(action);
                    if (parent != null) {
                        AgentAction superseded = parent.superseded(action.createdAtMillis());
                        if (writeActionRow(superseded, ActionStatus.PENDING_APPROVAL) != 1) {
                            throw new ActionUpdateConflictException(parent.actionId());
                        }
                        auditAction(superseded);
                    }
                }
                int changed = writeActionRow(action, expectedStatus);
                if (changed != 0) {
                    if (current == null && action.plan() != null) {
                        RemediationPlan plan = action.plan();
                        jdbc.run(
                                "INSERT INTO agent_remediation_plan(plan_id, plan_version, action_id, session_id, "
                                        + "plan_hash, plan_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                                plan.planId(),
                                plan.planVersion(),
                                action.actionId(),
                                action.sessionId(),
                                plan.planHash(),
                                AgentJdbcTemplate.toJson(plan),
                                plan.createdAtMillis());
                        String namespace = sessions.find(action.sessionId()).map(Session::targetNamespace).orElse("");
                        jdbc.appendAudit(
                                "REMEDIATION_PLAN_CREATED",
                                plan.planId(),
                                AuditActor.current(action.requestedBy()),
                                namespace,
                                plan);
                    }
                    auditAction(action);
                }
                return changed;
            });
        }

        private void auditAction(AgentAction action) {
            String actor = AuditActor.current(
                    action.approvedBy() == null ? action.requestedBy() : action.approvedBy());
            String namespace = sessions.find(action.sessionId()).map(Session::targetNamespace).orElse("");
            jdbc.appendAudit(
                    "ACTION_" + action.status().name(),
                    action.actionId(),
                    actor,
                    namespace,
                    action.withVersion(Math.addExact(action.version(), 1L)));
        }

        private Optional<RemediationPlan> planForAction(String actionId) {
            return jdbc.queryOne(
                    "SELECT plan_json FROM agent_remediation_plan WHERE action_id = ?",
                    rows -> AgentJdbcTemplate.fromJson(rows.getString("plan_json"), RemediationPlan.class),
                    actionId);
        }

        private RemediationPlan latestPlan(String planId) {
            List<RemediationPlan> versions = planVersions(planId);
            return versions.isEmpty() ? null : versions.get(versions.size() - 1);
        }

        private AgentAction validateNewPlan(AgentAction action) {
            RemediationPlan plan = action.plan();
            if (plan == null) {
                return null;
            }
            plan.requireMatches(action);
            if (action.status() != ActionStatus.PENDING_APPROVAL
                    || action.applyOperationId() != null
                    || action.rollbackOperationId() != null
                    || action.approvedAtMillis() != 0) {
                throw new IllegalArgumentException("新计划必须从待批准状态开始");
            }
            RemediationPlan previous = latestPlan(plan.planId());
            if (previous == null) {
                if (plan.planVersion() != 1) {
                    throw new ActionUpdateConflictException(action.actionId());
                }
                return null;
            }
            if (plan.planVersion() != previous.planVersion() + 1) {
                throw new ActionUpdateConflictException(action.actionId());
            }
            String parentId = jdbc.queryOne(
                    "SELECT action_id FROM agent_remediation_plan WHERE plan_id = ? AND plan_version = ?",
                    rows -> rows.getString("action_id"),
                    plan.planId(),
                    previous.planVersion()).orElseThrow();
            AgentAction parent = find(parentId).orElse(null);
            if (parent == null
                    || parent.status() != ActionStatus.PENDING_APPROVAL
                    || !Objects.equals(parent.sessionId(), action.sessionId())
                    || !Objects.equals(parent.resourceRef(), action.resourceRef())
                    || !Objects.equals(parent.routeId(), action.routeId())
                    || !Objects.equals(parent.businessPrefix(), action.businessPrefix())
                    || !Objects.equals(parent.serviceName(), action.serviceName())
                    || !Objects.equals(parent.group(), action.group())
                    || parent.type() != action.type()) {
                throw new ActionUpdateConflictException(action.actionId());
            }
            return parent;
        }

        private int writeActionRow(AgentAction action, ActionStatus expectedStatus) {
            return jdbc.withLock(() -> {
                Object[] values = {
                        action.sessionId(),
                        action.incidentId(),
                        action.taskId(),
                        action.type().name(),
                        action.status().name(),
                        action.routeId(),
                        AgentJdbcTemplate.blankToNull(action.businessPrefix()),
                        AgentJdbcTemplate.blankToNull(action.serviceName()),
                        AgentJdbcTemplate.blankToNull(action.group()),
                        action.beforeWeight(),
                        action.desiredWeight(),
                        action.requestedValue(),
                        unitName(action.requestedUnit()),
                        action.beforeTrafficPercent(),
                        action.desiredTrafficPercent(),
                        action.expectedRevision(),
                        action.applyOperationId(),
                        action.appliedRevision(),
                        action.rollbackOperationId(),
                        action.requestedBy(),
                        action.approvedBy(),
                        action.approvedAtMillis(),
                        AgentJdbcTemplate.toJson(action.preview()),
                        action.impact(),
                        action.errorMessage(),
                        action.createdAtMillis(),
                        action.updatedAtMillis(),
                        AgentJdbcTemplate.toJson(action.resourceRef())
                };
                String update = "UPDATE agent_action SET session_id = ?, incident_id = ?, task_id = ?, "
                        + "action_type = ?, status = ?, route_id = ?, business_prefix = ?, service_name = ?, "
                        + "target_group = ?, before_weight = ?, desired_weight = ?, requested_value = ?, "
                        + "requested_unit = ?, before_traffic_percent = ?, desired_traffic_percent = ?, "
                        + "expected_revision = ?, apply_operation_id = ?, applied_revision = ?, "
                        + "rollback_operation_id = ?, requested_by = ?, approved_by = ?, approved_at = ?, "
                        + "preview_json = ?, impact = ?, error_message = ?, created_at = ?, updated_at = ?, "
                        + "resource_ref_json = ?, version = version + 1 WHERE action_id = ? AND version = ?";
                Object[] updateValues = AgentJdbcTemplate.append(
                        AgentJdbcTemplate.append(values, action.actionId()),
                        action.version());
                if (expectedStatus != null) {
                    return jdbc.run(
                            update + " AND status = ?",
                            AgentJdbcTemplate.append(updateValues, expectedStatus.name()));
                }
                if (action.version() > 0) {
                    return jdbc.run(update, updateValues);
                }
                boolean exists = jdbc.queryOne(
                        "SELECT * FROM agent_action WHERE action_id = ?",
                        this::readActionRow,
                        action.actionId()).isPresent();
                if (exists) {
                    return 0;
                }
                jdbc.run(
                        "INSERT INTO agent_action (session_id, incident_id, task_id, action_type, status, route_id, "
                                + "business_prefix, service_name, target_group, before_weight, desired_weight, "
                                + "requested_value, requested_unit, before_traffic_percent, desired_traffic_percent, "
                                + "expected_revision, apply_operation_id, applied_revision, rollback_operation_id, "
                                + "requested_by, approved_by, approved_at, preview_json, impact, error_message, "
                                + "created_at, updated_at, resource_ref_json, version, action_id) "
                                + "VALUES (" + "?, ".repeat(values.length) + "1, ?)",
                        AgentJdbcTemplate.append(values, action.actionId()));
                return 1;
            });
        }
    }

    static final class ActionCommands implements ActionCommandRepository {

        private final AgentJdbcTemplate jdbc;

        ActionCommands(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public void enqueue(ActionExecutionCommand command) {
            jdbc.inTransaction(() -> {
                Job existing = jdbc.queryOne(
                        "SELECT * FROM agent_action_command WHERE command_id = ?",
                        JdbcActionRepositories::readActionCommandJob,
                        command.commandId()).orElse(null);
                if (existing != null) {
                    if ("DONE".equals(existing.state())) {
                        jdbc.run(
                                "UPDATE agent_action_command SET state = 'PENDING', actor = ?, "
                                        + "created_at = ?, not_before = 0, last_error = NULL "
                                        + "WHERE command_id = ? AND state = 'DONE'",
                                command.actor(),
                                command.createdAtMillis(),
                                command.commandId());
                        jdbc.appendAudit(
                                "ACTION_COMMAND_REQUEUED",
                                command.actionId(),
                                command.actor(),
                                command.targetNamespace(),
                                command);
                    }
                    return null;
                }
                jdbc.run(
                        "INSERT INTO agent_action_command(command_id, action_id, action_type, phase, scope_json, "
                                + "control_target_id, target_namespace, plan_version, plan_hash, policy_version, "
                                + "operation_id, actor, attempt, state, not_before, created_at, last_error) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'PENDING', 0, ?, NULL)",
                        command.commandId(),
                        command.actionId(),
                        command.actionType().name(),
                        command.phase().name(),
                        AgentJdbcTemplate.toJson(command.scope()),
                        command.controlTargetId(),
                        command.targetNamespace(),
                        command.planVersion(),
                        command.planHash(),
                        command.policyVersion(),
                        command.operationId(),
                        command.actor(),
                        command.createdAtMillis());
                jdbc.appendAudit(
                        "ACTION_COMMAND_QUEUED",
                        command.actionId(),
                        command.actor(),
                        command.targetNamespace(),
                        command);
                return null;
            });
        }

        @Override
        public List<Job> pending(long nowMillis, int limit) {
            if (limit < 1 || limit > 1000) {
                throw new IllegalArgumentException("command batch limit is invalid");
            }
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_action_command WHERE state = 'PENDING' AND not_before <= ? "
                            + "ORDER BY created_at, command_id LIMIT ?",
                    JdbcActionRepositories::readActionCommandJob,
                    nowMillis,
                    limit));
        }

        @Override
        public Optional<Job> claim(String commandId, long expectedAttempt) {
            return jdbc.withLock(() -> {
                int changed = jdbc.run(
                        "UPDATE agent_action_command SET state = 'RUNNING', attempt = attempt + 1 "
                                + "WHERE command_id = ? AND state = 'PENDING' AND attempt = ? AND not_before <= ?",
                        commandId,
                        expectedAttempt,
                        System.currentTimeMillis());
                if (changed != 1) {
                    return Optional.empty();
                }
                return jdbc.queryOne(
                        "SELECT * FROM agent_action_command WHERE command_id = ?",
                        JdbcActionRepositories::readActionCommandJob,
                        commandId);
            });
        }

        @Override
        public void finish(String commandId, long attempt) {
            jdbc.withLock(() -> {
                int updated = jdbc.run(
                        "UPDATE agent_action_command SET state = 'DONE', last_error = NULL "
                                + "WHERE command_id = ? AND state = 'RUNNING' AND attempt = ?",
                        commandId,
                        attempt);
                if (updated != 1) {
                    throw new IllegalStateException("action command attempt is stale");
                }
                return null;
            });
        }

        @Override
        public void retry(String commandId, long attempt, long notBeforeMillis, String reason) {
            jdbc.withLock(() -> {
                int updated = jdbc.run(
                        "UPDATE agent_action_command SET state = 'PENDING', not_before = ?, last_error = ? "
                                + "WHERE command_id = ? AND state = 'RUNNING' AND attempt = ?",
                        notBeforeMillis,
                        reason,
                        commandId,
                        attempt);
                if (updated != 1) {
                    throw new IllegalStateException("action command attempt is stale");
                }
                return null;
            });
        }
    }

    static final class EffectVerifications implements ActionEffectVerificationRepository {

        private final AgentJdbcTemplate jdbc;

        EffectVerifications(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public Optional<ActionEffectVerification> find(String actionId, ActionEffectVerification.Phase phase) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json, version FROM agent_action_verification WHERE action_id = ? AND phase = ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionEffectVerification.class)
                            .withVersion(row.getLong(2)),
                    actionId,
                    phase.name()));
        }

        @Override
        public ActionEffectVerification save(ActionEffectVerification item) {
            return jdbc.inTransaction(() -> {
                int changed;
                if (item.version() == 0) {
                    changed = jdbc.run(
                            "INSERT INTO agent_action_verification(action_id, phase, plan_version, plan_hash, "
                                    + "state, outcome, baseline_at, applied_at, next_window_at, deadline_at, "
                                    + "windows_seen, recovered_windows, payload_json, version) "
                                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                            item.actionId(),
                            item.phase().name(),
                            item.planVersion(),
                            item.planHash(),
                            item.state().name(),
                            item.outcome().name(),
                            item.baselineAtMillis(),
                            item.appliedAtMillis(),
                            item.nextWindowAtMillis(),
                            item.deadlineAtMillis(),
                            item.windowsSeen(),
                            item.consecutiveRecoveredWindows(),
                            AgentJdbcTemplate.toJson(item));
                } else {
                    changed = jdbc.run(
                            "UPDATE agent_action_verification SET plan_version = ?, plan_hash = ?, state = ?, "
                                    + "outcome = ?, baseline_at = ?, applied_at = ?, next_window_at = ?, "
                                    + "deadline_at = ?, windows_seen = ?, recovered_windows = ?, payload_json = ?, "
                                    + "version = version + 1 WHERE action_id = ? AND phase = ? AND version = ?",
                            item.planVersion(),
                            item.planHash(),
                            item.state().name(),
                            item.outcome().name(),
                            item.baselineAtMillis(),
                            item.appliedAtMillis(),
                            item.nextWindowAtMillis(),
                            item.deadlineAtMillis(),
                            item.windowsSeen(),
                            item.consecutiveRecoveredWindows(),
                            AgentJdbcTemplate.toJson(item),
                            item.actionId(),
                            item.phase().name(),
                            item.version());
                }
                if (changed != 1) {
                    throw new IllegalStateException("business verification version is stale or duplicate");
                }
                return item.withVersion(item.version() + 1);
            });
        }

        @Override
        public List<ActionEffectVerification> due(long nowMillis, int limit) {
            if (limit < 1 || limit > 1000) {
                throw new IllegalArgumentException("verification batch limit is invalid");
            }
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT payload_json, version FROM agent_action_verification WHERE state = 'PREPARED' "
                            + "OR (state = 'OBSERVING' AND next_window_at <= ?) "
                            + "ORDER BY CASE WHEN state = 'PREPARED' THEN baseline_at ELSE next_window_at END, "
                            + "action_id LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionEffectVerification.class)
                            .withVersion(row.getLong(2)),
                    nowMillis,
                    limit));
        }
    }

    private static ActionCommandRepository.Job readActionCommandJob(ResultSet row) throws SQLException {
        ActionExecutionCommand command = new ActionExecutionCommand(
                row.getString("command_id"),
                row.getString("action_id"),
                ActionType.valueOf(row.getString("action_type")),
                ActionExecutionCommand.Phase.valueOf(row.getString("phase")),
                AgentJdbcTemplate.fromJson(row.getString("scope_json"), ResourceScope.class),
                row.getString("control_target_id"),
                row.getString("target_namespace"),
                row.getInt("plan_version"),
                row.getString("plan_hash"),
                row.getString("policy_version"),
                row.getString("operation_id"),
                row.getString("actor"),
                row.getLong("created_at"));
        return new ActionCommandRepository.Job(
                command,
                row.getLong("attempt"),
                row.getString("state"),
                row.getLong("not_before"));
    }

    /** 单位列：历史数据没有单位时存 NULL，读回来也是 null，不要退化成某个默认值。 */
    private static String unitName(WeightRequestUnit unit) {
        return unit == null ? null : unit.name();
    }

    private static WeightRequestUnit unitOrNull(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        return value == null || value.isBlank() ? null : WeightRequestUnit.parse(value);
    }
}
