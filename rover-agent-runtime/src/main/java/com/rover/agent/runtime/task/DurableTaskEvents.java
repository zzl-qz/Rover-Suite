package com.rover.agent.runtime.task;

import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.event.TaskEventSubscriber;
import com.rover.agent.core.event.TaskEventSubscription;
import com.rover.agent.core.event.TaskEventType;
import com.rover.agent.core.event.TaskSnapshot;
import com.rover.agent.core.model.TaskStatus;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.repository.AgentTaskRepository;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 持久 outbox 的按游标消费；连接断开不改变业务状态，重连可以至少一次重放。 */
public final class DurableTaskEvents {

    private DurableTaskEvents() {
    }

    public static TaskEventSubscription subscribe(AgentTaskRepository records, TaskView task, long after,
                                                  TaskEventSubscriber subscriber) {
        AtomicBoolean open = new AtomicBoolean(true);
        Thread worker = new Thread(() -> {
            long cursor = Math.max(0, after);
            try {
                TaskSnapshot snapshot = records.streamSnapshot(task.taskId())
                        .orElse(new TaskSnapshot(task, "", 0, ""));
                if (after < 0 || after > snapshot.coveredEventId()) {
                    subscriber.onEvent(new TaskEvent(snapshot.coveredEventId(), task.taskId(),
                            TaskEventType.SNAPSHOT, System.currentTimeMillis(), snapshot));
                    cursor = snapshot.coveredEventId();
                }
                while (open.get()) {
                    List<TaskEvent> batch = records.eventsAfter(task.taskId(), cursor, 128);
                    for (TaskEvent event : batch) {
                        if (!open.get()) {
                            return;
                        }
                        subscriber.onEvent(event);
                        cursor = event.eventId();
                        if (event.type().terminal() || event.type() == TaskEventType.CLARIFICATION_REQUIRED) {
                            return;
                        }
                    }
                    if (batch.isEmpty()) {
                        TaskView latest = records.find(task.taskId()).orElse(null);
                        if (latest == null) {
                            return;
                        }
                        if (!latest.status().active()) {
                            String analysis = latest.result() == null ? "" : latest.result().aiAnalysis();
                            TaskSnapshot finalSnapshot = new TaskSnapshot(latest, analysis, cursor, "");
                            subscriber.onEvent(new TaskEvent(cursor, task.taskId(),
                                    TaskEventType.SNAPSHOT, System.currentTimeMillis(), finalSnapshot));
                            subscriber.onEvent(new TaskEvent(cursor, task.taskId(),
                                    terminalEventType(latest.status()), System.currentTimeMillis(), latest));
                            return;
                        }
                        Thread.sleep(200);
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                open.set(false);
            }
        }, "rover-durable-events-" + task.taskId());
        worker.setDaemon(true);
        worker.start();
        return () -> {
            open.set(false);
            worker.interrupt();
        };
    }

    private static TaskEventType terminalEventType(TaskStatus status) {
        return switch (status) {
            case COMPLETED -> TaskEventType.TASK_COMPLETED;
            case WAITING_INPUT -> TaskEventType.CLARIFICATION_REQUIRED;
            case CANCELLED -> TaskEventType.TASK_CANCELLED;
            default -> TaskEventType.TASK_FAILED;
        };
    }
}
