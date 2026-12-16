package com.rover.admin.security;

import com.rover.admin.security.AgentSecurityService.WriteResumeState;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 生产写停开关与双人审批恢复状态存储：负责 {@code admin_agent_control}
 * 和 {@code admin_agent_write_resume} 的原子读写与代次校验。
 */
final class WriteStopControl {

    private static final long APPROVAL_WINDOW_MILLIS = Duration.ofMinutes(15).toMillis();
    private static final int REQUIRED_APPROVALS = 2;
    private static final String POLICY_VERSION = "write-resume-v1";

    private final SecurityJdbcSupport jdbc;

    WriteStopControl(SecurityJdbcSupport jdbc) {
        this.jdbc = jdbc;
    }

    boolean isWritesStopped() {
        String sql = "SELECT stopped FROM admin_agent_control WHERE resource_namespace=?";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
            statement.setString(1, jdbc.resourceNamespace());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取写停开关失败，禁止写入", ex);
        }
    }

    void markWritesStopped(String auditKind, String actor, String errorMessage) {
        jdbc.transaction(() -> {
            try {
                ensureControlRow();
                String sql = "UPDATE admin_agent_control "
                        + "SET stopped=TRUE, stop_generation=stop_generation+1 "
                        + "WHERE resource_namespace=?";
                try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
                    statement.setString(1, jdbc.resourceNamespace());
                    statement.executeUpdate();
                }
                jdbc.audit(auditKind, jdbc.resourceNamespace(), actor, Map.of("stopped", true));
                return null;
            } catch (SQLException ex) {
                throw new IllegalStateException(errorMessage, ex);
            }
        });
    }

    WriteResumeState readCurrentState(Predicate<String> activeSystemManager) {
        String sql = "SELECT stopped, stop_generation FROM admin_agent_control WHERE resource_namespace=?";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
            statement.setString(1, jdbc.resourceNamespace());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return new WriteResumeState(false, 0, 0, REQUIRED_APPROVALS, List.of(), 0);
                }
                return readStateForGeneration(rows.getLong(2), jdbc.nowMillis(), activeSystemManager);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取恢复审批状态失败，保持当前写入策略", ex);
        }
    }

    WriteResumeState approveResume(String actor, Predicate<String> activeSystemManager) {
        return jdbc.transaction(() -> {
            long generation = requireStoppedGeneration();
            long now = jdbc.nowMillis();
            recordApproval(generation, actor, now);
            WriteResumeState state = readStateForGeneration(generation, now, activeSystemManager);
            if (hasEnoughDistinctApprovals(state)) {
                completeResume(generation, actor, state.approvers());
                return new WriteResumeState(
                        false,
                        generation,
                        state.approvals(),
                        state.requiredApprovals(),
                        state.approvers(),
                        state.expiresAtMillis());
            }
            return state;
        });
    }

    private void ensureControlRow() throws SQLException {
        String checkSql = "SELECT 1 FROM admin_agent_control WHERE resource_namespace=?";
        try (PreparedStatement query = jdbc.connection().prepareStatement(checkSql)) {
            query.setString(1, jdbc.resourceNamespace());
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) {
                    return;
                }
            }
        }
        String insertSql = "INSERT INTO admin_agent_control(resource_namespace, stopped, stop_generation) "
                + "VALUES(?, TRUE, 0)";
        try (PreparedStatement insert = jdbc.connection().prepareStatement(insertSql)) {
            insert.setString(1, jdbc.resourceNamespace());
            insert.executeUpdate();
        }
    }

    private long requireStoppedGeneration() {
        String sql = "SELECT stop_generation FROM admin_agent_control "
                + "WHERE resource_namespace=? AND stopped=TRUE";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
            statement.setString(1, jdbc.resourceNamespace());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("当前没有停写状态，无需恢复审批");
                }
                return rows.getLong(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取停写代次失败，保持停写", ex);
        }
    }

    private void recordApproval(long generation, String actor, long now) {
        String namespace = jdbc.resourceNamespace();
        try {
            int updated;
            String updateSql = "UPDATE admin_agent_write_resume SET policy_version=?, approved_at=? "
                    + "WHERE resource_namespace=? AND stop_generation=? AND approver=?";
            try (PreparedStatement update = jdbc.connection().prepareStatement(updateSql)) {
                update.setString(1, POLICY_VERSION);
                update.setLong(2, now);
                update.setString(3, namespace);
                update.setLong(4, generation);
                update.setString(5, actor);
                updated = update.executeUpdate();
            }
            if (updated == 0) {
                String insertSql = "INSERT INTO admin_agent_write_resume("
                        + "resource_namespace, stop_generation, approver, policy_version, approved_at"
                        + ") VALUES(?, ?, ?, ?, ?)";
                try (PreparedStatement insert = jdbc.connection().prepareStatement(insertSql)) {
                    insert.setString(1, namespace);
                    insert.setLong(2, generation);
                    insert.setString(3, actor);
                    insert.setString(4, POLICY_VERSION);
                    insert.setLong(5, now);
                    insert.executeUpdate();
                }
            }
            jdbc.audit("WRITE_RESUME_APPROVED", namespace, actor, Map.of("generation", generation));
        } catch (SQLException ex) {
            throw new IllegalStateException("恢复审批保存失败，继续保持停写", ex);
        }
    }

    private void completeResume(long generation, String actor, List<String> approvers) {
        String sql = "UPDATE admin_agent_control SET stopped=FALSE "
                + "WHERE resource_namespace=? AND stopped=TRUE AND stop_generation=?";
        try (PreparedStatement update = jdbc.connection().prepareStatement(sql)) {
            update.setString(1, jdbc.resourceNamespace());
            update.setLong(2, generation);
            if (update.executeUpdate() != 1) {
                throw new IllegalStateException("停写状态已变化，恢复被拒绝");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("恢复写入失败，继续保持停写", ex);
        }
        jdbc.audit(
                "WRITE_RESUME_COMPLETED",
                jdbc.resourceNamespace(),
                actor,
                Map.of("generation", generation, "approvers", approvers));
    }

    private WriteResumeState readStateForGeneration(
            long generation,
            long now,
            Predicate<String> activeSystemManager) {
        long cutoff = now - APPROVAL_WINDOW_MILLIS;
        List<String> approvers = new ArrayList<>();
        long expiresAt = Long.MAX_VALUE;
        String approvalSql = "SELECT approver, approved_at FROM admin_agent_write_resume "
                + "WHERE resource_namespace=? AND stop_generation=? AND policy_version=? AND approved_at>=? "
                + "ORDER BY approved_at";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(approvalSql)) {
            statement.setString(1, jdbc.resourceNamespace());
            statement.setLong(2, generation);
            statement.setString(3, POLICY_VERSION);
            statement.setLong(4, cutoff);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String approver = rows.getString(1);
                    if (!activeSystemManager.test(approver)) {
                        continue;
                    }
                    approvers.add(approver);
                    expiresAt = Math.min(expiresAt, rows.getLong(2) + APPROVAL_WINDOW_MILLIS);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取恢复审批失败，保持停写", ex);
        }

        boolean stopped = readStoppedFlag(generation);
        return new WriteResumeState(
                stopped,
                generation,
                approvers.size(),
                REQUIRED_APPROVALS,
                approvers,
                expiresAt == Long.MAX_VALUE ? 0 : expiresAt);
    }

    private boolean readStoppedFlag(long generation) {
        String sql = "SELECT stopped FROM admin_agent_control "
                + "WHERE resource_namespace=? AND stop_generation=?";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
            statement.setString(1, jdbc.resourceNamespace());
            statement.setLong(2, generation);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取停写状态失败", ex);
        }
    }

    private static boolean hasEnoughDistinctApprovals(WriteResumeState state) {
        return state.approvals() >= REQUIRED_APPROVALS
                && new HashSet<>(state.approvers()).size() >= REQUIRED_APPROVALS;
    }
}
