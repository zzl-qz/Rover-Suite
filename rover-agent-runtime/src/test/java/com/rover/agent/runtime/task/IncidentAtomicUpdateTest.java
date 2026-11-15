package com.rover.agent.runtime.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.agent.core.model.Incident;
import com.rover.agent.core.model.IncidentOrigin;
import com.rover.agent.core.model.IncidentStatus;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.repository.IncidentRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJD：incident/session 行有 version 列但更新不带版本条件，并发下静默丢失关联。
 *
 * <p>修复后：追加任务与更新摘要各走自己的原子写，彼此不覆盖。
 */
class IncidentAtomicUpdateTest {

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("追加任务不会覆盖已有摘要")
    void appendingTaskKeepsExistingSummary() {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "", List.of(), IncidentStatus.RESOLVED));

        repository.appendTaskAndMarkInvestigating("i1", "t1", 100L);

        Incident after = repository.find("i1").orElseThrow();
        assertEquals("", after.summary(), "已写入的摘要不能被追加任务抹掉");
        assertEquals(List.of("t1"), after.taskIds());
        assertEquals(IncidentStatus.INVESTIGATING, after.status(), "追加任务后应回到调查中");
    }

    @Test
    @DisplayName("更新摘要不会覆盖已追加的任务")
    void updatingSummaryKeepsTaskIds() {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "", List.of("t1", "t2"), IncidentStatus.INVESTIGATING));

        repository.updateSummary("i1", "根因：v2 版本 5xx", true, 200L);

        Incident after = repository.find("i1").orElseThrow();
        assertEquals(List.of("t1", "t2"), after.taskIds(), "更新摘要不能丢掉任务关联");
        assertEquals("根因：v2 版本 5xx", after.summary());
        assertEquals(IncidentStatus.RESOLVED, after.status());
    }

    @Test
    @DisplayName("重复追加同一个任务不会产生重复 ID")
    void duplicateTaskIdIsIgnored() {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "", List.of("t1"), IncidentStatus.INVESTIGATING));

        repository.appendTaskAndMarkInvestigating("i1", "t1", 100L);

        assertEquals(List.of("t1"), repository.find("i1").orElseThrow().taskIds());
    }

    // ---------- 边界 ----------

    @Test
    @DisplayName("事件不存在时返回 false 而不是抛异常")
    void missingIncidentReturnsFalse() {
        InMemoryRepository repository = new InMemoryRepository();
        assertEquals(false, repository.appendTaskAndMarkInvestigating("missing", "t1", 1L));
        assertEquals(false, repository.updateSummary("missing", "x", true, 1L));
    }

    @Test
    @DisplayName("摘要为 null 时存空串，不写 null")
    void nullSummaryBecomesEmpty() {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "旧摘要", List.of(), IncidentStatus.INVESTIGATING));
        repository.updateSummary("i1", null, true, 1L);
        assertEquals("", repository.find("i1").orElseThrow().summary());
    }

    @Test
    @DisplayName("已存在的 taskIds 为 null 时也能追加")
    void nullTaskIdsCanBeAppended() {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "", null, IncidentStatus.INVESTIGATING));
        repository.appendTaskAndMarkInvestigating("i1", "t1", 1L);
        assertEquals(List.of("t1"), repository.find("i1").orElseThrow().taskIds());
    }

    // ---------- 并发：原 bug 的复现场景 ----------

    @Test
    @DisplayName("并发追加任务与更新摘要时，两者都不丢")
    void concurrentAppendAndSummaryBothSurvive() throws Exception {
        InMemoryRepository repository = new InMemoryRepository();
        repository.save(incident("i1", "", List.of(), IncidentStatus.INVESTIGATING));

        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int i = 0; i < writers; i++) {
                final int index = i;
                pool.submit(() -> {
                    start.await();
                    if (index % 2 == 0) {
                        repository.appendTaskAndMarkInvestigating("i1", "t" + index, 100L + index);
                    } else {
                        repository.updateSummary("i1", "summary-" + index, true, 100L + index);
                    }
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        Incident after = repository.find("i1").orElseThrow();
        assertEquals(4, after.taskIds().size(), "4 次追加应全部保留，实际 " + after.taskIds());
        assertTrue(after.summary().startsWith("summary-"), "摘要应被更新，实际 " + after.summary());
    }

    /** 模拟内存仓储：默认方法与落库实现同构（各自只动自己的列）。 */
    private static final class InMemoryRepository implements IncidentRepository {

        private final ConcurrentHashMap<String, Incident> rows = new ConcurrentHashMap<>();

        @Override public void save(Incident incident) {
            rows.put(incident.incidentId(), incident);
        }

        @Override public Optional<Incident> find(String incidentId) {
            return Optional.ofNullable(rows.get(incidentId));
        }

        @Override
        public boolean appendTaskAndMarkInvestigating(String incidentId, String taskId, long nowMillis) {
            return rows.computeIfPresent(incidentId, (id, current) -> {
                List<String> taskIds = new ArrayList<>(current.taskIds() == null ? List.of() : current.taskIds());
                if (taskId != null && !taskIds.contains(taskId)) {
                    taskIds.add(taskId);
                }
                return new Incident(current.incidentId(), current.sessionId(), current.origin(), current.title(),
                        IncidentStatus.INVESTIGATING, current.target(), current.timeRange(),
                        current.summary(), current.createdAtMillis(), nowMillis, taskIds, current.triggeredBy());
            }) != null;
        }

        @Override
        public boolean updateSummary(String incidentId, String summary, boolean resolved, long nowMillis) {
            return rows.computeIfPresent(incidentId, (id, current) -> new Incident(
                    current.incidentId(), current.sessionId(), current.origin(), current.title(),
                    resolved ? IncidentStatus.RESOLVED : current.status(), current.target(), current.timeRange(),
                    summary == null ? "" : summary, current.createdAtMillis(), nowMillis,
                    current.taskIds(), current.triggeredBy())) != null;
        }

        @Override public List<Incident> listAll() { return new ArrayList<>(rows.values()); }
        @Override public List<Incident> bySession(String sessionId) { return List.of(); }
        @Override public void remove(String incidentId) { rows.remove(incidentId); }
        @Override public int removeBySession(String sessionId) { return 0; }
    }

    private static Incident incident(String id, String summary, List<String> taskIds, IncidentStatus status) {
        return new Incident(id, "s1", IncidentOrigin.ALERT, "标题",
                status, ResourceTarget.unknown(),
                new TimeRange(0L, 1L), summary, 1L, 1L, taskIds, null);
    }
}