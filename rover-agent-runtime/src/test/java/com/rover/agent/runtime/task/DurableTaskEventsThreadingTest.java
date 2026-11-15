package com.rover.agent.runtime.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.event.TaskEventSubscription;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TaskStatus;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.repository.AgentTaskRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCMW：持久事件流每个订阅起一个线程，每 200ms 在全局单连接锁内跑多条 SQL。
 *
 * <p>修复后：所有订阅共享一个调度线程，线程数不随订阅数增长。
 */
class DurableTaskEventsThreadingTest {

    @Test
    @DisplayName("多个订阅的后台轮询共享同一个调度线程")
    void subscriptionsShareOneSchedulerThread() throws Exception {
        // 用一个会持续产生事件的仓库，让每条订阅每轮都有东西可投递，
        // 从而能观察到轮询发生在哪条线程上。首轮在调用线程同步执行（设计如此：
        // 订阅方要立刻拿到快照），所以只统计非调用线程上的投递。
        String caller = Thread.currentThread().getName();
        Set<String> pollingThreads = ConcurrentHashMap.newKeySet();
        List<TaskEventSubscription> subscriptions = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                String taskId = "task-" + i;
                subscriptions.add(DurableTaskEvents.subscribe(
                        tickingRepository(taskId), view(taskId, TaskStatus.RUNNING), 0,
                        event -> {
                            String name = Thread.currentThread().getName();
                            if (!name.equals(caller)) {
                                pollingThreads.add(name);
                            }
                        }));
            }
            long deadline = System.currentTimeMillis() + 3000;
            while (pollingThreads.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            subscriptions.forEach(TaskEventSubscription::cancel);
        }
        assertTrue(!pollingThreads.isEmpty(), "应观察到后台轮询");
        assertEquals(1, pollingThreads.size(),
                "8 个订阅的后台轮询应共用同一个调度线程，实际 " + pollingThreads);
        assertEquals("rover-durable-events", pollingThreads.iterator().next());
    }

    @Test
    @DisplayName("关闭订阅后不再继续推送")
    void closeStopsDelivery() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        TaskEventSubscription subscription = DurableTaskEvents.subscribe(
                idleRepository("t1"), view("t1", TaskStatus.RUNNING), -1, event -> delivered.incrementAndGet());
        long deadline = System.currentTimeMillis() + 2000;
        while (delivered.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(delivered.get() >= 1, "应先收到快照");
        subscription.cancel();
        int afterClose = delivered.get();
        Thread.sleep(700);
        assertEquals(afterClose, delivered.get(), "关闭后不应再有推送");
    }

    @Test
    @DisplayName("轮询间隔与批量大小是显式常量")
    void pollConstantsAreExplicit() {
        assertEquals(250L, DurableTaskEvents.POLL_MILLIS);
        assertTrue(DurableTaskEvents.POLL_MILLIS >= 100, "间隔过小会放大单连接查询压力");
        assertEquals(128, DurableTaskEvents.BATCH_SIZE);
    }

    @Test
    @DisplayName("已终结的任务推送终态后自动结束订阅")
    void completedTaskEndsSubscription() throws Exception {
        CountDownLatch terminal = new CountDownLatch(1);
        List<String> seen = new ArrayList<>();
        TaskEventSubscription subscription = DurableTaskEvents.subscribe(
                finishedRepository("t1"), view("t1", TaskStatus.COMPLETED), -1,
                event -> {
                    synchronized (seen) {
                        seen.add(event.type().name());
                    }
                    if (event.type().terminal()) {
                        terminal.countDown();
                    }
                });
        try {
            assertTrue(terminal.await(3, TimeUnit.SECONDS), "终态事件应在超时前推送，实际 " + seen);
        } finally {
            subscription.cancel();
        }
    }

    @Test
    @DisplayName("订阅起点为负时先补一条快照")
    void negativeCursorEmitsSnapshotFirst() throws Exception {
        List<String> types = new ArrayList<>();
        CountDownLatch snapshot = new CountDownLatch(1);
        TaskEventSubscription subscription = DurableTaskEvents.subscribe(
                idleRepository("t1"), view("t1", TaskStatus.RUNNING), -1,
                event -> {
                    synchronized (types) {
                        types.add(event.type().name());
                    }
                    if (event.type() == com.rover.agent.core.event.TaskEventType.SNAPSHOT) {
                        snapshot.countDown();
                    }
                });
        try {
            assertTrue(snapshot.await(2, TimeUnit.SECONDS), "应先收到 SNAPSHOT");
        } finally {
            subscription.cancel();
        }
        synchronized (types) {
            assertEquals("SNAPSHOT", types.get(0));
        }
    }

    // ---------------- 测试替身 ----------------

    private static TaskView view(String taskId, TaskStatus status) {
        return new TaskView(taskId, "s1", null, status, null, "",
                ResourceTarget.unknown(), "为什么 orders 5xx", 1L, 1L, List.of(), null, null, null);
    }

    private static AgentTaskRepository idleRepository(String taskId) {
        return new StubRepository(taskId, TaskStatus.RUNNING);
    }

    /** 每轮都返回一条新事件的仓库，让订阅持续被驱动。 */
    private static AgentTaskRepository tickingRepository(String taskId) {
        return new AgentTaskRepository() {
            private final java.util.concurrent.atomic.AtomicLong nextId =
                    new java.util.concurrent.atomic.AtomicLong(1);

            @Override public Optional<com.rover.agent.core.event.TaskSnapshot> streamSnapshot(String id) {
                return Optional.of(new com.rover.agent.core.event.TaskSnapshot(
                        view(taskId, TaskStatus.RUNNING), "", 0L, ""));
            }

            @Override public List<TaskEvent> eventsAfter(String id, long cursor, int limit) {
                long id0 = nextId.getAndIncrement();
                return List.of(new TaskEvent(id0, taskId,
                        com.rover.agent.core.event.TaskEventType.SNAPSHOT,
                        System.currentTimeMillis(),
                        new com.rover.agent.core.event.TaskSnapshot(view(taskId, TaskStatus.RUNNING), "", id0, "")));
            }

            @Override public Optional<TaskView> find(String id) {
                return Optional.of(view(taskId, TaskStatus.RUNNING));
            }

            @Override public void save(TaskView task) { }
            @Override public Optional<TaskView> findActiveBySessionId(String s) { return Optional.empty(); }
            @Override public List<TaskView> listAll() { return List.of(); }
            @Override public List<TaskView> findBySessionId(String s) { return List.of(); }
            @Override public List<TaskView> findByIncidentId(String s) { return List.of(); }
            @Override public List<TaskView> recentBySession(String s, int limit) { return List.of(); }
            @Override public void remove(String t) { }
            @Override public int removeBySession(String s) { return 0; }
            @Override public int removeByIncident(String s) { return 0; }
        };
    }

    private static AgentTaskRepository finishedRepository(String taskId) {
        return new StubRepository(taskId, TaskStatus.COMPLETED);
    }

    private record StubRepository(String taskId, TaskStatus status) implements AgentTaskRepository {

        @Override public Optional<com.rover.agent.core.event.TaskSnapshot> streamSnapshot(String id) {
            return Optional.of(new com.rover.agent.core.event.TaskSnapshot(view(taskId, status), "", 0L, ""));
        }

        @Override public List<TaskEvent> eventsAfter(String id, long cursor, int limit) {
            return List.of();
        }

        @Override public Optional<TaskView> find(String id) {
            return Optional.of(view(taskId, status));
        }

        @Override public void save(TaskView task) { }
        @Override public Optional<TaskView> findActiveBySessionId(String sessionId) { return Optional.empty(); }
        @Override public List<TaskView> listAll() { return List.of(); }
        @Override public List<TaskView> findBySessionId(String sessionId) { return List.of(); }
        @Override public List<TaskView> findByIncidentId(String incidentId) { return List.of(); }
        @Override public List<TaskView> recentBySession(String sessionId, int limit) { return List.of(); }
        @Override public void remove(String taskId) { }
        @Override public int removeBySession(String sessionId) { return 0; }
        @Override public int removeByIncident(String incidentId) { return 0; }
    }
}