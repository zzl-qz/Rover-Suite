package com.rover.agent.runtime.task;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.agent.runtime.metrics.AgentMetrics;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJF：{@code markRunning()} 在 try 之外，抛异常会把任务预算泄漏到线程池线程。
 *
 * <p>修复后：预算要么完整挂上，要么在抛出前回滚，绝不留在 ThreadLocal 上。
 */
class InvestigationTaskBudgetLeakTest {

    private static final String SESSION = "s1";
    private static final String QUESTION = "为什么 orders 5xx";

    @AfterEach
    void clearThreadLocal() {
        AgentRunBudget current = AgentRunBudget.current();
        if (current != null) {
            current.leave();
        }
    }

    private static InvestigationTask taskWith(AgentRunLimits limits) {
        return taskWith(limits, null);
    }

    private static InvestigationTask taskWith(AgentRunLimits limits,
                                              java.util.concurrent.ScheduledExecutorService deadlines) {
        // 恢复点不是本用例的关注点：给一个空实现，避免 NPE 干扰。
        com.rover.agent.core.repository.AgentCheckpointRepository noCheckpoints =
                new com.rover.agent.core.repository.AgentCheckpointRepository() {
                    @Override public void save(com.rover.agent.core.model.TaskView task,
                                               com.rover.agent.core.model.AgentCheckpoint checkpoint) { }
                    @Override public java.util.Optional<com.rover.agent.core.model.AgentCheckpoint> latest(String taskId) {
                        return java.util.Optional.empty();
                    }
                    @Override public java.util.List<com.rover.agent.core.model.AgentCheckpoint> byTask(String taskId) {
                        return java.util.List.of();
                    }
                    @Override public int removeByTask(String taskId) { return 0; }
                };
        return new InvestigationTask("t1", SESSION, QUESTION, view -> { }, new TaskEventBus(),
                AgentMetrics.NOOP, noCheckpoints, limits, deadlines);
    }

    /**
     * 构造一条「预算已停止」的任务。
     *
     * <p>{@code markRunning} 里唯一会抛异常的点是 {@code budget.remaining()} 内部的
     * {@code check()}，它在 {@code stopReason} 非空时直接抛 {@code LimitExceeded}。
     * 用 {@code stop()} 稳定复现这个状态（超时依赖时钟，不够确定）。
     */
    private static InvestigationTask stoppedTask(java.util.concurrent.ScheduledExecutorService pool) {
        InvestigationTask task = taskWith(AgentRunLimits.defaults(), pool);
        task.start();
        task.budget().stop("测试用：任务预算已停止");
        return task;
    }

    @Test
    @DisplayName("正常路径：markRunning 之后预算挂在线程上，clearRunning 之后必须清空")
    void normalPathLeavesNothingBehind() {
        InvestigationTask task = taskWith(AgentRunLimits.defaults());
        task.start();
        task.markRunning();
        assertNotNull(AgentRunBudget.current(), "运行期间线程应持有预算");
        task.clearRunning();
        assertNull(AgentRunBudget.current(), "退场后线程不得再持有预算");
    }

    @Test
    @DisplayName("任务已超时：markRunning 抛异常，且不得残留 ThreadLocal 预算")
    void expiredTaskRollsBackThreadLocal() {
        var pool = newDeadlinePool();
        try {
            InvestigationTask task = stoppedTask(pool);
            RuntimeException error = assertThrows(RuntimeException.class, task::markRunning);
            assertNotNull(error.getMessage());
            assertNull(AgentRunBudget.current(),
                    "抛异常后线程上不能残留上一条任务的预算，否则下一条任务会成批秒失败");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("抛异常后线程引用也要清掉，避免持有线程")
    void expiredTaskClearsRunnerReference() {
        var pool = newDeadlinePool();
        try {
            InvestigationTask task = stoppedTask(pool);
            assertThrows(RuntimeException.class, task::markRunning);
            // clearRunning 应可安全重复调用（幂等），不因 markRunning 失败而抛第二次
            task.clearRunning();
            assertNull(AgentRunBudget.current());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("同一线程连续两次失败都不污染后续任务")
    void repeatedFailuresDoNotAccumulate() {
        for (int attempt = 0; attempt < 3; attempt++) {
            var pool = newDeadlinePool();
            try {
                InvestigationTask task = stoppedTask(pool);
                assertThrows(RuntimeException.class, task::markRunning);
                assertNull(AgentRunBudget.current(), "第 " + (attempt + 1) + " 次失败后仍应干净");
            } finally {
                pool.shutdownNow();
            }
        }
        // 失败若干次之后，一条正常任务依然能拿到自己的预算
        InvestigationTask healthy = taskWith(AgentRunLimits.defaults());
        healthy.start();
        healthy.markRunning();
        assertNotNull(AgentRunBudget.current());
        assertTrue(AgentRunBudget.current() == healthy.budget(), "拿到的必须是这条任务自己的预算");
        healthy.clearRunning();
    }

    private static java.util.concurrent.ScheduledExecutorService newDeadlinePool() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "budget-leak-test-deadline");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Test
    @DisplayName("不同任务拿到的预算互不串台")
    void budgetsAreNotSharedAcrossTasks() {
        InvestigationTask first = taskWith(AgentRunLimits.defaults());
        first.start();
        first.markRunning();
        AtomicReference<AgentRunBudget> held = new AtomicReference<>(AgentRunBudget.current());
        first.clearRunning();

        InvestigationTask second = taskWith(AgentRunLimits.defaults());
        second.start();
        second.markRunning();
        AgentRunBudget current = AgentRunBudget.current();
        assertNotNull(current);
        assertTrue(current != held.get(), "第二条任务不能复用第一条的预算对象");
        second.clearRunning();
        assertNull(AgentRunBudget.current());
    }

    @Test
    @DisplayName("模型调用审计仍记录在用预算上（回归：不因修复破坏预算语义）")
    void budgetStillRecordsCallsAfterRecovery() {
        InvestigationTask task = taskWith(new AgentRunLimits(20, 4096, 100_000, Duration.ofSeconds(60), 3));
        task.start();
        task.markRunning();
        var budget = AgentRunBudget.current();
        assertNotNull(budget);
        budget.beginModelCall(10L, 64);
        assertEqualsInt(1, budget.snapshot().modelCalls());
        task.clearRunning();
    }

    private static void assertEqualsInt(int expected, int actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }

    /** 目标识别等轻量场景仍能通过 current() 取到预算（保持原有约定）。 */
    @Test
    @DisplayName("markRunning 之前 current() 为空")
    void budgetIsAbsentBeforeMarkRunning() {
        InvestigationTask task = taskWith(AgentRunLimits.defaults());
        task.start();
        assertNull(AgentRunBudget.current(), "尚未进入执行段时线程上不应有预算");
        task.clearRunning();
    }
}