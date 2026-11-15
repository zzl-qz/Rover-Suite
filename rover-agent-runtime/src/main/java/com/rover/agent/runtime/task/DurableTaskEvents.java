package com.rover.agent.runtime.task;

import com.rover.agent.core.event.*;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.repository.AgentTaskRepository;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 持久 outbox 的按游标消费；连接断开不改变业务状态，重连可以至少一次重放。
 *
 * <p>所有订阅共享一个调度线程，而不是每个订阅起一条线程：原来 N 个打开的任务页
 * 就是 N 条线程 × 5 次/秒，全部压在 H2 单连接上，线程数随订阅数线性增长。
 * 现在改为共享调度 + 固定间隔轮询，游标存在每条订阅自己身上。
 */
public final class DurableTaskEvents {

    /** 轮询间隔：执行中与空转共用，保证终态能被及时发现。 */
    static final long POLL_MILLIS = 250L;
    /** 每次轮询取的事件条数。 */
    static final int BATCH_SIZE = 128;

    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rover-durable-events");
        thread.setDaemon(true);
        return thread;
    });

    private DurableTaskEvents() { }

    public static TaskEventSubscription subscribe(AgentTaskRepository records, TaskView task, long after,
                                                  TaskEventSubscriber subscriber) {
        AtomicBoolean open = new AtomicBoolean(true);
        // after < 0 表示「先补快照」；其余值就是从该事件号之后继续读。
        AtomicLong cursor = new AtomicLong(after);

        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (!open.get()) {
                return;
            }
            boolean done;
            try {
                done = pump(records, task, subscriber, open, cursor);
            } catch (RuntimeException error) {
                open.set(false);
                return;
            }
            if (!done && open.get()) {
                SCHEDULER.schedule(step[0], POLL_MILLIS, TimeUnit.MILLISECONDS);
            }
        };
        step[0].run();
        return () -> open.set(false);
    }

    /** 推进一次；返回 true 表示该订阅可以结束。 */
    private static boolean pump(AgentTaskRepository records, TaskView task,
                                TaskEventSubscriber subscriber, AtomicBoolean open, AtomicLong cursor) {
        if (cursor.get() < 0) {
            var snapshot = records.streamSnapshot(task.taskId())
                    .orElse(new TaskSnapshot(task, "", 0, ""));
            subscriber.onEvent(new TaskEvent(snapshot.coveredEventId(), task.taskId(),
                    TaskEventType.SNAPSHOT, System.currentTimeMillis(), snapshot));
            cursor.set(snapshot.coveredEventId());
        }
        var batch = records.eventsAfter(task.taskId(), cursor.get(), BATCH_SIZE);
        for (TaskEvent event : batch) {
            if (!open.get()) {
                return true;
            }
            subscriber.onEvent(event);
            cursor.set(event.eventId());
            if (event.type().terminal() || event.type() == TaskEventType.CLARIFICATION_REQUIRED) {
                return true;
            }
        }
        if (!batch.isEmpty()) {
            return false;
        }
        var latest = records.find(task.taskId()).orElse(null);
        if (latest == null) {
            return true;
        }
        if (latest.status().active()) {
            return false;
        }
        // 终态且 outbox 已读空：补一条快照与终态事件再结束。
        long at = cursor.get();
        subscriber.onEvent(new TaskEvent(at, task.taskId(), TaskEventType.SNAPSHOT, System.currentTimeMillis(),
                new TaskSnapshot(latest, latest.result() == null ? "" : latest.result().aiAnalysis(), at, "")));
        TaskEventType type = latest.status() == com.rover.agent.core.model.TaskStatus.COMPLETED ? TaskEventType.TASK_COMPLETED
                : latest.status() == com.rover.agent.core.model.TaskStatus.WAITING_INPUT ? TaskEventType.CLARIFICATION_REQUIRED
                : latest.status() == com.rover.agent.core.model.TaskStatus.CANCELLED ? TaskEventType.TASK_CANCELLED
                : TaskEventType.TASK_FAILED;
        subscriber.onEvent(new TaskEvent(at, task.taskId(), type, System.currentTimeMillis(), latest));
        return true;
    }
}