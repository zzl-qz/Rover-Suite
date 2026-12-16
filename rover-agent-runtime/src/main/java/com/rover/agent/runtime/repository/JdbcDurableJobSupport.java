package com.rover.agent.runtime.repository;

import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.TaskStatus;
import com.rover.agent.core.repository.AgentCheckpointRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 持久后台任务队列（agent_job）与 Admin 重启时的任务/变更中断恢复逻辑。
 */
final class JdbcDurableJobSupport {

    private static final Logger log = LoggerFactory.getLogger(JdbcDurableJobSupport.class);

    private static final String INTERRUPTED = "Admin 重启，调查已中断";
    /** 重启恢复用语：提交前就断了，网关一定没收到写请求。 */
    private static final String RESTART_NOT_SUBMITTED =
            "Admin 重启，这条变更在提交前中断：Gateway 未被改动，可以重新发起";
    /** 重启恢复用语：幂等号已落库，写请求可能已经生效，只能按「结果未知」处理。 */
    private static final String RESTART_UNKNOWN = "Admin 重启时这条变更还在执行中：写请求可能已经生效，"
            + "请用同一操作号确认结果，不要重新执行";
    /** 重启恢复用语：回滚没发出去，权重还是变更后的值。 */
    private static final String RESTART_ROLLBACK_NOT_SUBMITTED = "Admin 重启，回滚在提交前中断："
            + "当前权重仍是变更后的值，可以重试回滚";

    private final AgentJdbcTemplate jdbc;

    JdbcDurableJobSupport(AgentJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void enqueueJob(String taskId, String kind, Object payload, long notBeforeMillis) {
        jdbc.withLock(() -> {
            if (notBeforeMillis < 0) {
                throw new IllegalArgumentException("唤醒时间不能为负数");
            }
            jdbc.run(
                    "INSERT INTO agent_job(task_id, job_kind, payload_json, attempt, state, budget_json, not_before) "
                            + "VALUES (?, ?, ?, 0, 'PENDING', NULL, ?)",
                    taskId,
                    kind,
                    AgentJdbcTemplate.toJson(payload),
                    notBeforeMillis);
            return null;
        });
    }

    List<JdbcAgentStore.Job> pendingJobs() {
        return jdbc.withLock(() -> jdbc.query(
                "SELECT * FROM agent_job WHERE state = 'PENDING' AND not_before <= ? ORDER BY task_id LIMIT 200",
                JdbcDurableJobSupport::readJob,
                System.currentTimeMillis()));
    }

    Optional<JdbcAgentStore.Job> claimJob(String taskId, long expectedAttempt) {
        return jdbc.inTransaction(() -> {
            int updated = jdbc.run(
                    "UPDATE agent_job SET state = 'RUNNING', attempt = attempt + 1 "
                            + "WHERE task_id = ? AND state = 'PENDING' AND attempt = ? AND not_before <= ?",
                    taskId,
                    expectedAttempt,
                    System.currentTimeMillis());
            if (updated == 0) {
                return Optional.empty();
            }
            return jdbc.queryOne(
                    "SELECT * FROM agent_job WHERE task_id = ?",
                    JdbcDurableJobSupport::readJob,
                    taskId);
        });
    }

    void finishJob(String taskId, long attempt) {
        jdbc.withLock(() -> {
            jdbc.run(
                    "UPDATE agent_job SET state = 'DONE' WHERE task_id = ? AND attempt = ? AND state = 'RUNNING'",
                    taskId,
                    attempt);
            return null;
        });
    }

    /** Cancel a job that has not yet reached the task registry and persist its cancellation atomically. */
    boolean cancelUnregisteredJob(String taskId, Runnable cancellation) {
        return jdbc.inTransaction(() -> {
            int updated = jdbc.run(
                    "UPDATE agent_job SET state = 'DONE' WHERE task_id = ? AND state IN ('PENDING', 'RUNNING')",
                    taskId);
            if (updated != 1) {
                return false;
            }
            cancellation.run();
            return true;
        });
    }

    void saveBudget(String taskId, long attempt, Object state) {
        jdbc.withLock(() -> {
            int updated = jdbc.run(
                    "UPDATE agent_job SET budget_json = ? WHERE task_id = ? AND attempt = ? AND state = 'RUNNING'",
                    AgentJdbcTemplate.toJson(state),
                    taskId,
                    attempt);
            if (updated != 1) {
                throw new IllegalStateException("任务 attempt 已失效，停止迟到执行");
            }
            return null;
        });
    }

    boolean currentAttempt(String taskId, long attempt) {
        return jdbc.withLock(() -> jdbc.queryOne(
                "SELECT attempt FROM agent_job WHERE task_id = ? AND attempt = ? AND state = 'RUNNING'",
                row -> row.getLong(1),
                taskId,
                attempt).isPresent());
    }

    void withCurrentAttempt(String taskId, long attempt, Runnable write) {
        jdbc.inTransaction(() -> {
            if (!currentAttempt(taskId, attempt)) {
                throw new IllegalStateException("任务 attempt 已过期");
            }
            write.run();
            return null;
        });
    }

    void recoverOnStartup(AgentSessionRepository sessions, AgentCheckpointRepository checkpoints,
                          JdbcActionRepositories.Actions actions) {
        recoverJobs();
        recoverActionCommands();
        recoverInterruptedTasks(checkpoints);
        recoverInterruptedActions(sessions, actions);
    }

    private void recoverJobs() {
        // 仅在同一个 Admin 的重启路径调用；不支持并发启动第二个 Agent Admin。
        jdbc.run("UPDATE agent_job SET state = 'DONE' WHERE state IN ('PENDING', 'RUNNING') AND task_id IN "
                + "(SELECT task_id FROM agent_task WHERE status NOT IN ('PENDING', 'RUNNING'))");
        jdbc.run("UPDATE agent_job SET state = 'PENDING' WHERE state = 'RUNNING'");
    }

    private void recoverActionCommands() {
        jdbc.run("UPDATE agent_action_command SET state = 'PENDING' WHERE state = 'RUNNING'");
    }

    /**
     * 重启时将 PENDING/RUNNING 任务标记为 INTERRUPTED，保留步骤、证据和恢复点。
     * 等待澄清的任务不受影响。
     */
    private void recoverInterruptedTasks(AgentCheckpointRepository checkpoints) {
        jdbc.withLock(() -> {
            List<JdbcTaskRepositories.TaskRow> leftovers = jdbc.query(
                    "SELECT * FROM agent_task WHERE status IN (?, ?) AND NOT EXISTS "
                            + "(SELECT 1 FROM agent_job WHERE agent_job.task_id = agent_task.task_id "
                            + "AND state = 'PENDING') ORDER BY created_at",
                    JdbcTaskRepositories::readTaskRow,
                    TaskStatus.PENDING.name(),
                    TaskStatus.RUNNING.name());
            for (JdbcTaskRepositories.TaskRow row : leftovers) {
                String reason = checkpoints.latest(row.taskId())
                        .map(mark -> INTERRUPTED + "；最近的安全恢复点：" + mark.describe())
                        .orElse(INTERRUPTED + "；没有留下安全恢复点，已采集的步骤仍可查看");
                long now = System.currentTimeMillis();
                jdbc.run(
                        "UPDATE agent_task SET status = ?, error_message = ?, completed_at = ?, updated_at = ?, "
                                + "version = version + 1 WHERE task_id = ?",
                        TaskStatus.INTERRUPTED.name(),
                        reason,
                        now,
                        now,
                        row.taskId());
                log.warn("任务 {} 在重启前仍在执行，已标记为中断（{}）", row.taskId(), reason);
            }
            return null;
        });
    }

    /**
     * 恢复中断变更：无幂等号判定未提交，有幂等号则标记结果未知。
     * 尚未提交补偿的回滚退回 SUCCESS，允许再次回滚。
     */
    private void recoverInterruptedActions(AgentSessionRepository sessions,
                                           JdbcActionRepositories.Actions actions) {
        jdbc.inTransaction(() -> {
            List<AgentAction> interrupted = jdbc.query(
                    "SELECT * FROM agent_action WHERE status IN (?, ?, ?, ?)",
                    actions::readActionRow,
                    ActionStatus.EXECUTING.name(),
                    ActionStatus.VERIFYING.name(),
                    ActionStatus.ROLLING_BACK.name(),
                    ActionStatus.RECONCILING.name());
            long now = System.currentTimeMillis();
            int unsent = jdbc.run(
                    "UPDATE agent_action SET status = ?, error_message = ?, updated_at = ?, "
                            + "version = version + 1 WHERE status = ? AND apply_operation_id IS NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM agent_action_command c "
                            + "WHERE c.action_id = agent_action.action_id AND c.state IN ('PENDING', 'RUNNING'))",
                    ActionStatus.FAILED.name(),
                    RESTART_NOT_SUBMITTED,
                    now,
                    ActionStatus.EXECUTING.name());
            int unknown = jdbc.run(
                    "UPDATE agent_action SET status = ?, error_message = ?, updated_at = ?, "
                            + "version = version + 1 WHERE status IN (?, ?) AND apply_operation_id IS NOT NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM agent_action_command c "
                            + "WHERE c.action_id = agent_action.action_id AND c.state IN ('PENDING', 'RUNNING'))",
                    ActionStatus.UNCERTAIN.name(),
                    RESTART_UNKNOWN,
                    now,
                    ActionStatus.EXECUTING.name(),
                    ActionStatus.VERIFYING.name());
            int rollbackUnsent = jdbc.run(
                    "UPDATE agent_action SET status = ?, error_message = ?, updated_at = ?, "
                            + "version = version + 1 WHERE status = ? AND rollback_operation_id IS NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM agent_action_command c "
                            + "WHERE c.action_id = agent_action.action_id AND c.state IN ('PENDING', 'RUNNING'))",
                    ActionStatus.SUCCESS.name(),
                    RESTART_ROLLBACK_NOT_SUBMITTED,
                    now,
                    ActionStatus.ROLLING_BACK.name());
            int rollbackUnknown = jdbc.run(
                    "UPDATE agent_action SET status = ?, error_message = ?, updated_at = ?, "
                            + "version = version + 1 WHERE status = ? AND rollback_operation_id IS NOT NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM agent_action_command c "
                            + "WHERE c.action_id = agent_action.action_id AND c.state IN ('PENDING', 'RUNNING'))",
                    ActionStatus.UNCERTAIN.name(),
                    RESTART_UNKNOWN,
                    now,
                    ActionStatus.ROLLING_BACK.name());
            jdbc.run(
                    "UPDATE agent_action SET status = ?, error_message = ?, updated_at = ?, version = version + 1 "
                            + "WHERE status = ? AND NOT EXISTS (SELECT 1 FROM agent_action_command c "
                            + "WHERE c.action_id = agent_action.action_id AND c.state IN ('PENDING', 'RUNNING'))",
                    ActionStatus.UNCERTAIN.name(),
                    RESTART_UNKNOWN,
                    now,
                    ActionStatus.RECONCILING.name());
            int totalRecovered = unsent + unknown + rollbackUnsent + rollbackUnknown;
            if (totalRecovered > 0) {
                log.warn("重启前有 {} 条变更停在执行中：{} 条未提交（判为失败）、{} 条结果未知（待确认）",
                        totalRecovered,
                        unsent + rollbackUnsent,
                        unknown + rollbackUnknown);
            }
            for (AgentAction before : interrupted) {
                AgentAction recovered = actions.find(before.actionId()).orElseThrow();
                if (recovered.version() != before.version()) {
                    String namespace = sessions.find(recovered.sessionId())
                            .map(Session::targetNamespace)
                            .orElse("");
                    jdbc.appendAudit(
                            "ACTION_RESTART_RECOVERED",
                            recovered.actionId(),
                            "system:startup",
                            namespace,
                            recovered);
                }
            }
            return null;
        });
    }

    private static JdbcAgentStore.Job readJob(ResultSet row) throws SQLException {
        return new JdbcAgentStore.Job(
                row.getString("task_id"),
                row.getString("job_kind"),
                row.getString("payload_json"),
                row.getLong("attempt"),
                row.getString("state"),
                row.getString("budget_json"),
                row.getLong("not_before"));
    }
}
