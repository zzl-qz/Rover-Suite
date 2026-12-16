package com.rover.agent.runtime.repository;

import com.rover.agent.core.model.ActionCertification;
import com.rover.agent.core.model.ActionShadowRun;
import com.rover.agent.core.model.AlertDelivery;
import com.rover.agent.core.model.AlertEventState;
import com.rover.agent.core.model.AlertLifecycle;
import com.rover.agent.core.model.AutoExecutionPolicy;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.repository.ActionCertificationRepository;
import com.rover.agent.core.repository.AlertLifecycleRepository;
import com.rover.agent.core.repository.AutoExecutionPolicyRepository;
import com.rover.agent.core.repository.AutonomousActionBudgetRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 自治执行治理（预算与振荡保护、影子认证、自动策略、告警生命周期）的 JDBC 仓储实现。
 */
final class JdbcGovernanceRepositories {

    private JdbcGovernanceRepositories() { }

    static final class AutonomousBudget implements AutonomousActionBudgetRepository {

        private static final double BUDGET_EPSILON = 1e-9;
        private final AgentJdbcTemplate jdbc;

        AutonomousBudget(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public Reservation reserve(String key, String actionId, String reservationId, double impact, double maximum,
                                   long window, long cooldown, int direction, boolean budgeted, long now) {
            return jdbc.inTransaction(() -> {
                BudgetRow current = jdbc.queryOne(
                        "SELECT * FROM agent_action_budget WHERE resource_key = ?",
                        JdbcGovernanceRepositories::readBudgetRow,
                        key).orElse(null);
                if (current == null) {
                    jdbc.run(
                            "INSERT INTO agent_action_budget(resource_key, locked_action, budget_window, "
                                    + "cooldown_until, reserved_percent, reserved_cooldown, reserved_direction, "
                                    + "reserved_budgeted) VALUES (?, NULL, ?, 0, 0, 0, 0, FALSE)",
                            key,
                            window);
                    current = new BudgetRow(null, null, 0, window, 0, 0, 0, false);
                }
                if (actionId.equals(current.lockedAction()) && reservationId.equals(current.lockedReservation())) {
                    return Reservation.ALREADY_RESERVED;
                }
                if (current.lockedAction() != null) {
                    return Reservation.RESOURCE_BUSY;
                }
                if (budgeted && now < current.cooldownUntil()) {
                    return Reservation.COOLDOWN_ACTIVE;
                }
                if (budgeted) {
                    long cutoff = now - window;
                    jdbc.run(
                            "DELETE FROM agent_action_budget_event WHERE resource_key = ? AND applied_at <= ?",
                            key,
                            cutoff);
                    double used = jdbc.queryOne(
                            "SELECT COALESCE(SUM(impact_percent), 0) FROM agent_action_budget_event "
                                    + "WHERE resource_key = ? AND applied_at > ?",
                            row -> row.getDouble(1),
                            key,
                            cutoff).orElse(0.0);
                    List<Integer> recent = jdbc.query(
                            "SELECT direction FROM agent_action_budget_event "
                                    + "WHERE resource_key = ? AND applied_at > ? ORDER BY event_order DESC LIMIT 2",
                            row -> row.getInt(1),
                            key,
                            cutoff);
                    if (recent.size() >= 2 && recent.get(0) != direction && recent.get(1) == direction) {
                        return Reservation.OSCILLATION_DETECTED;
                    }
                    if (used + impact > maximum + BUDGET_EPSILON) {
                        return Reservation.BUDGET_EXCEEDED;
                    }
                }
                jdbc.run(
                        "UPDATE agent_action_budget SET locked_action = ?, locked_reservation = ?, "
                                + "budget_window = ?, reserved_percent = ?, reserved_cooldown = ?, "
                                + "reserved_direction = ?, reserved_budgeted = ? WHERE resource_key = ?",
                        actionId,
                        reservationId,
                        window,
                        impact,
                        cooldown,
                        direction,
                        budgeted,
                        key);
                return Reservation.RESERVED;
            });
        }

        @Override
        public void complete(String reservationId, Outcome outcome, int direction, long now) {
            jdbc.inTransaction(() -> {
                BudgetRow row = jdbc.queryOne(
                        "SELECT * FROM agent_action_budget WHERE locked_reservation = ?",
                        JdbcGovernanceRepositories::readBudgetRow,
                        reservationId).orElse(null);
                if (row == null || outcome == Outcome.UNKNOWN) {
                    return null;
                }
                if (outcome == Outcome.APPLIED && direction != row.reservedDirection()) {
                    throw new IllegalStateException("autonomous budget direction binding changed");
                }
                long cooldownUntil = row.cooldownUntil();
                if (outcome == Outcome.APPLIED && row.reservedBudgeted()) {
                    long nextOrder = jdbc.queryOne(
                            "SELECT COALESCE(MAX(event_order), 0) + 1 FROM agent_action_budget_event",
                            result -> result.getLong(1)).orElse(1L);
                    String hashedReservation = eventId(reservationId);
                    jdbc.queryOne(
                            "SELECT resource_key FROM agent_action_budget WHERE locked_action = ?",
                            result -> result.getString(1),
                            row.lockedAction())
                            .ifPresent(key -> jdbc.run(
                                    "INSERT INTO agent_action_budget_event(resource_key, action_id, reservation_id, "
                                            + "event_order, applied_at, impact_percent, direction) "
                                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                                    key,
                                    hashedReservation,
                                    hashedReservation,
                                    nextOrder,
                                    now,
                                    row.reservedPercent(),
                                    direction));
                    cooldownUntil = Math.addExact(now, row.reservedCooldown());
                }
                jdbc.run(
                        "UPDATE agent_action_budget SET locked_action = NULL, locked_reservation = NULL, "
                                + "cooldown_until = ?, reserved_percent = 0, reserved_cooldown = 0, "
                                + "reserved_direction = 0, reserved_budgeted = FALSE WHERE locked_reservation = ?",
                        cooldownUntil,
                        reservationId);
                return null;
            });
        }
    }

    static final class Certifications implements ActionCertificationRepository {

        private final AgentJdbcTemplate jdbc;

        Certifications(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public ActionShadowRun saveShadow(ActionShadowRun run) {
            return jdbc.inTransaction(() -> {
                long nextOrder = jdbc.queryOne(
                        "SELECT COALESCE(MAX(run_order), 0) + 1 FROM agent_action_shadow_run",
                        row -> row.getLong(1)).orElse(1L);
                String scopeKey = scopeKey(run.subject().scope());
                jdbc.run(
                        "INSERT INTO agent_action_shadow_run(run_id, subject_hash, scope_key, observed_at, "
                                + "run_order, payload_json) VALUES (?, ?, ?, ?, ?, ?)",
                        run.runId(),
                        run.subject().fingerprint(),
                        scopeKey,
                        run.observedAtMillis(),
                        nextOrder,
                        AgentJdbcTemplate.toJson(run));
                jdbc.appendAudit("ACTION_SHADOW_ASSESSED", run.actionId(), run.assessedBy(), scopeKey, run);
                return run;
            });
        }

        @Override
        public List<ActionShadowRun> recentShadowRuns(String fingerprint, int limit) {
            validateLimit(limit);
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT payload_json FROM agent_action_shadow_run WHERE subject_hash = ? "
                            + "ORDER BY run_order DESC LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionShadowRun.class),
                    fingerprint,
                    limit));
        }

        @Override
        public List<ActionShadowRun> recentShadowRuns(ResourceScope scope, int limit) {
            validateLimit(limit);
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT payload_json FROM agent_action_shadow_run WHERE scope_key = ? "
                            + "ORDER BY run_order DESC LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionShadowRun.class),
                    scopeKey(scope),
                    limit));
        }

        @Override
        public Optional<ActionCertification> current(String fingerprint) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_action_certification WHERE subject_hash = ? "
                            + "ORDER BY certification_version DESC LIMIT 1",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionCertification.class),
                    fingerprint));
        }

        @Override
        public Optional<ActionCertification> atVersion(String fingerprint, long version) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_action_certification "
                            + "WHERE subject_hash = ? AND certification_version = ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionCertification.class),
                    fingerprint,
                    version));
        }

        @Override
        public List<ActionCertification> current(ResourceScope scope) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT c.payload_json FROM agent_action_certification c "
                            + "JOIN (SELECT subject_hash, MAX(certification_version) AS v "
                            + "FROM agent_action_certification GROUP BY subject_hash) latest "
                            + "ON c.subject_hash = latest.subject_hash AND c.certification_version = latest.v "
                            + "WHERE c.scope_key = ? ORDER BY c.subject_hash",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), ActionCertification.class),
                    scopeKey(scope)));
        }

        @Override
        public ActionCertification save(ActionCertification certification, long expectedVersion) {
            return jdbc.inTransaction(() -> {
                long current = jdbc.queryOne(
                        "SELECT MAX(certification_version) FROM agent_action_certification WHERE subject_hash = ?",
                        row -> row.getLong(1),
                        certification.subject().fingerprint()).orElse(0L);
                if (current != expectedVersion || certification.version() != expectedVersion + 1) {
                    throw new IllegalStateException("certification version conflict");
                }
                String scopeKey = scopeKey(certification.subject().scope());
                jdbc.run(
                        "INSERT INTO agent_action_certification(subject_hash, certification_version, scope_key, "
                                + "updated_at, payload_json) VALUES (?, ?, ?, ?, ?)",
                        certification.subject().fingerprint(),
                        certification.version(),
                        scopeKey,
                        certification.updatedAtMillis(),
                        AgentJdbcTemplate.toJson(certification));
                jdbc.appendAudit(
                        "ACTION_CERTIFICATION_VERSIONED",
                        certification.subject().fingerprint(),
                        certification.updatedBy(),
                        scopeKey,
                        certification);
                return certification;
            });
        }
    }

    static final class AutoPolicies implements AutoExecutionPolicyRepository {

        private final AgentJdbcTemplate jdbc;

        AutoPolicies(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public List<AutoExecutionPolicy> list(String namespace) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT p.payload_json FROM agent_auto_policy p "
                            + "JOIN (SELECT policy_id, MAX(policy_version) AS v "
                            + "FROM agent_auto_policy WHERE target_namespace = ? GROUP BY policy_id) latest "
                            + "ON p.policy_id = latest.policy_id AND p.policy_version = latest.v "
                            + "ORDER BY p.policy_id",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), AutoExecutionPolicy.class),
                    namespace));
        }

        @Override
        public Optional<AutoExecutionPolicy> find(String policyId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_auto_policy WHERE policy_id = ? "
                            + "ORDER BY policy_version DESC LIMIT 1",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), AutoExecutionPolicy.class),
                    policyId));
        }

        @Override
        public Optional<AutoExecutionPolicy> find(String policyId, String namespace) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_auto_policy WHERE policy_id = ? AND target_namespace = ? "
                            + "ORDER BY policy_version DESC LIMIT 1",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), AutoExecutionPolicy.class),
                    policyId,
                    namespace));
        }

        @Override
        public List<AutoExecutionPolicy> history(String policyId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT payload_json FROM agent_auto_policy WHERE policy_id = ? ORDER BY policy_version",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), AutoExecutionPolicy.class),
                    policyId));
        }

        @Override
        public AutoExecutionPolicy save(AutoExecutionPolicy policy, long expectedVersion) {
            return jdbc.inTransaction(() -> {
                AutoExecutionPolicy current = find(policy.policyId()).orElse(null);
                long actual = current == null ? 0 : current.version();
                if (actual != expectedVersion
                        || policy.version() != expectedVersion + 1
                        || (current != null && !current.targetNamespace().equals(policy.targetNamespace()))) {
                    throw new IllegalStateException("preauthorization policy version conflict");
                }
                jdbc.run(
                        "INSERT INTO agent_auto_policy(policy_id, policy_version, target_namespace, enabled, "
                                + "payload_json, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                        policy.policyId(),
                        policy.version(),
                        policy.targetNamespace(),
                        policy.enabled(),
                        AgentJdbcTemplate.toJson(policy),
                        policy.updatedAtMillis());
                jdbc.appendAudit(
                        "AUTO_POLICY_VERSIONED",
                        policy.policyId(),
                        policy.updatedBy(),
                        policy.targetNamespace(),
                        policy);
                return policy;
            });
        }
    }

    static final class AlertLifecycles implements AlertLifecycleRepository {

        private final AgentJdbcTemplate jdbc;

        AlertLifecycles(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public <T> T transaction(Function<Transaction, T> work) {
            return jdbc.inTransaction(() -> work.apply(new AlertTransaction(jdbc)));
        }
    }

    private static final class AlertTransaction implements AlertLifecycleRepository.Transaction {

        private final AgentJdbcTemplate jdbc;

        private AlertTransaction(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public Optional<AlertDelivery> delivery(String sourceId, String deliveryId) {
            return jdbc.queryOne(
                    "SELECT * FROM agent_alert_delivery WHERE source_id = ? AND delivery_id = ?",
                    row -> new AlertDelivery(
                            row.getString("source_id"),
                            row.getString("delivery_id"),
                            row.getString("alert_key"),
                            AlertEventState.valueOf(row.getString("event_state")),
                            row.getString("payload_fingerprint"),
                            row.getLong("generation"),
                            row.getString("session_id"),
                            row.getString("incident_id"),
                            row.getString("task_id"),
                            row.getLong("accepted_at")),
                    sourceId,
                    deliveryId);
        }

        @Override
        public Optional<AlertLifecycle> lifecycle(String sourceId, String alertKey) {
            return jdbc.queryOne(
                    "SELECT * FROM agent_alert_lifecycle WHERE source_id = ? AND alert_key = ?",
                    row -> new AlertLifecycle(
                            row.getString("source_id"),
                            row.getString("alert_key"),
                            row.getBoolean("active"),
                            row.getString("path"),
                            row.getLong("generation"),
                            row.getString("session_id"),
                            row.getString("incident_id"),
                            row.getString("task_id"),
                            AlertEventState.valueOf(row.getString("last_state")),
                            row.getString("last_fingerprint"),
                            row.getLong("updated_at")),
                    sourceId,
                    alertKey);
        }

        @Override
        public boolean saveDelivery(AlertDelivery delivery) {
            boolean exists = jdbc.queryOne(
                    "SELECT delivery_id FROM agent_alert_delivery WHERE source_id = ? AND delivery_id = ?",
                    row -> row.getString(1),
                    delivery.sourceId(),
                    delivery.deliveryId()).isPresent();
            if (exists) {
                return false;
            }
            jdbc.run(
                    "INSERT INTO agent_alert_delivery(source_id, delivery_id, alert_key, event_state, "
                            + "payload_fingerprint, generation, session_id, incident_id, task_id, accepted_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    delivery.sourceId(),
                    delivery.deliveryId(),
                    delivery.alertKey(),
                    delivery.state().name(),
                    delivery.payloadFingerprint(),
                    delivery.generation(),
                    delivery.sessionId(),
                    delivery.incidentId(),
                    delivery.taskId(),
                    delivery.acceptedAtMillis());
            return true;
        }

        @Override
        public void saveLifecycle(AlertLifecycle item) {
            Object[] values = {
                    item.active(),
                    item.path(),
                    item.generation(),
                    item.sessionId(),
                    item.incidentId(),
                    item.taskId(),
                    item.lastState().name(),
                    item.lastPayloadFingerprint(),
                    item.updatedAtMillis(),
                    item.sourceId(),
                    item.alertKey()
            };
            jdbc.upsert(
                    "UPDATE agent_alert_lifecycle SET active = ?, path = ?, generation = ?, session_id = ?, "
                            + "incident_id = ?, task_id = ?, last_state = ?, last_fingerprint = ?, updated_at = ? "
                            + "WHERE source_id = ? AND alert_key = ?",
                    "INSERT INTO agent_alert_lifecycle(active, path, generation, session_id, incident_id, task_id, "
                            + "last_state, last_fingerprint, updated_at, source_id, alert_key) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    values,
                    values);
        }

        @Override
        public void pruneDeliveriesBefore(long cutoff) {
            jdbc.run("DELETE FROM agent_alert_delivery WHERE accepted_at < ?", cutoff);
        }
    }

    private static BudgetRow readBudgetRow(ResultSet row) throws SQLException {
        return new BudgetRow(
                row.getString("locked_action"),
                row.getString("locked_reservation"),
                row.getLong("cooldown_until"),
                row.getLong("budget_window"),
                row.getDouble("reserved_percent"),
                row.getLong("reserved_cooldown"),
                row.getInt("reserved_direction"),
                row.getBoolean("reserved_budgeted"));
    }

    private static String scopeKey(ResourceScope scope) {
        return scope.organizationId().length() + ":" + scope.organizationId()
                + scope.teamId().length() + ":" + scope.teamId()
                + scope.environmentId().length() + ":" + scope.environmentId();
    }

    private static void validateLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be 1..100");
        }
    }

    private static String eventId(String actionId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(actionId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible);
        }
    }

    private record BudgetRow(
            String lockedAction,
            String lockedReservation,
            long cooldownUntil,
            long budgetWindow,
            double reservedPercent,
            long reservedCooldown,
            int reservedDirection,
            boolean reservedBudgeted) { }
}
