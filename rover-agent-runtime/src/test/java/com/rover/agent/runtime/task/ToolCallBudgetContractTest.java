package com.rover.agent.runtime.task;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJG：本地部署下工具调用次数上限完全不生效。
 *
 * <p>修复点：{@code AgentRuntimeConfiguration} 里 {@code reserveTool()} 被移到
 * {@code if (!policy.managed()) return;} 之前，预算计数不再依赖 RBAC 是否启用。
 *
 * <p>这里验证计数契约本身：无论谁调用，累计到 30 次就必须拒绝，而且计数是持久的
 * （存在预算状态里，重启由 restore 读回，不复位）。
 */
class ToolCallBudgetContractTest {

    private static final int LIMIT = 30;

    private static AgentRunBudget budget() {
        return new AgentRunBudget(new AgentRunLimits(20, 4096, 100_000, Duration.ofSeconds(60), 3));
    }

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("预算内连续 30 次调用都放行")
    void allowsCallsUpToLimit() {
        AgentRunBudget budget = budget();
        for (int call = 1; call <= LIMIT; call++) {
            assertDoesNotThrow(budget::reserveTool, "第 " + call + " 次调用应放行");
        }
        assertEquals(LIMIT, budget.snapshot().toolCalls());
    }

    // ---------- 边界 ----------

    @Test
    @DisplayName("第 31 次调用必须被拒绝")
    void rejectsCallBeyondLimit() {
        AgentRunBudget budget = budget();
        for (int call = 0; call < LIMIT; call++) {
            budget.reserveTool();
        }
        AgentRunBudget.LimitExceeded error = assertThrows(AgentRunBudget.LimitExceeded.class, budget::reserveTool);
        assertEquals("任务累计只读工具调用已达上限（30 次），不会因重启重置", error.getMessage());
        // 超限后计数不再增长
        assertEquals(LIMIT, budget.snapshot().toolCalls());
    }

    @Test
    @DisplayName("反复超限调用抛出的是同一语义，不会把上限越推越高")
    void repeatedRejectionsAreStable() {
        AgentRunBudget budget = budget();
        for (int call = 0; call < LIMIT; call++) {
            budget.reserveTool();
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            assertThrows(AgentRunBudget.LimitExceeded.class, budget::reserveTool);
            assertEquals(LIMIT, budget.snapshot().toolCalls());
        }
    }

    // ---------- 持久化：重启不重置 ----------

    @Test
    @DisplayName("恢复后计数沿用，不会因重启重新获得额度")
    void restoredBudgetKeepsToolCallCount() {
        AgentRunBudget original = budget();
        for (int call = 0; call < 25; call++) {
            original.reserveTool();
        }
        AgentRunBudget.State saved = original.snapshot();
        assertEquals(25, saved.toolCalls());

        AgentRunBudget restored = budget();
        restored.restore(saved);
        assertEquals(25, restored.snapshot().toolCalls(), "恢复后应沿用已用次数");

        // 只剩 5 次额度
        for (int call = 0; call < 5; call++) {
            assertDoesNotThrow(restored::reserveTool);
        }
        assertThrows(AgentRunBudget.LimitExceeded.class, restored::reserveTool,
                "恢复后不能因为重启而重新获得完整额度");
    }

    @Test
    @DisplayName("已用满的任务恢复后立即超限")
    void restoredFullBudgetIsImmediatelyExhausted() {
        AgentRunBudget original = budget();
        for (int call = 0; call < LIMIT; call++) {
            original.reserveTool();
        }
        AgentRunBudget restored = budget();
        restored.restore(original.snapshot());
        assertThrows(AgentRunBudget.LimitExceeded.class, restored::reserveTool);
    }

    // ---------- 异常路径 ----------

    @Test
    @DisplayName("预算已停止时即使没到次数上限也拒绝")
    void stoppedBudgetRejectsEvenUnderLimit() {
        AgentRunBudget budget = budget();
        budget.reserveTool();
        budget.stop("任务已被用户取消");
        assertThrows(AgentRunBudget.LimitExceeded.class, budget::reserveTool,
                "已停止的任务不应还能继续取数");
    }

    @Test
    @DisplayName("停止原因会带在异常里，便于定位")
    void stopReasonIsSurfaced() {
        AgentRunBudget budget = budget();
        budget.stop("测试停止原因");
        AgentRunBudget.LimitExceeded error = assertThrows(AgentRunBudget.LimitExceeded.class, budget::reserveTool);
        assertEquals("测试停止原因", error.getMessage());
    }

    @Test
    @DisplayName("每次计数都会写回状态快照（本地模式也要落库）")
    void everyReservationPersistsSnapshot() {
        AgentRunBudget budget = budget();
        java.util.concurrent.atomic.AtomicInteger persisted = new java.util.concurrent.atomic.AtomicInteger();
        budget.persistTo(state -> persisted.incrementAndGet());
        budget.reserveTool();
        int afterFirst = persisted.get();
        budget.reserveTool();
        int afterSecond = persisted.get();
        // 首次 reserveTool 会触发 budget.start()，额外写一次初始状态；
        // 之后每次计数恰好对应一次持久化。
        assertTrue(afterFirst >= 1, "首次调用就应持久化，实际 " + afterFirst);
        assertEquals(afterFirst + 1, afterSecond, "之后每次 reserveTool 恰好写一次快照");
    }
}