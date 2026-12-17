package com.rover.gateway.core.sync;

import com.rover.common.util.Checks;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * 配置同步总线公共基类：集中处理监听器管理、本节点 {@code originNodeId} 自环去重、
 * 近期 {@code eventId} 幂等去重以及回调异常隔离。
 */
@Slf4j
abstract class AbstractConfigSyncBus implements ConfigSyncBus {

    private static final int MAX_RECENT_EVENT_IDS = 256;

    protected final ConfigSyncSettings settings;
    protected final AtomicBoolean running = new AtomicBoolean(false);
    protected final AtomicBoolean closed = new AtomicBoolean(false);

    private final CopyOnWriteArrayList<Consumer<ConfigSyncEvent>> listeners = new CopyOnWriteArrayList<>();
    private final Object dedupLock = new Object();
    private final Deque<String> recentEventQueue = new ArrayDeque<>(MAX_RECENT_EVENT_IDS);
    private final Set<String> recentEventIds = new HashSet<>(MAX_RECENT_EVENT_IDS);

    private final AtomicLong ignoredSelfEvents = new AtomicLong();
    private final AtomicLong ignoredDuplicateEvents = new AtomicLong();
    private final AtomicLong deliveredEvents = new AtomicLong();

    protected AbstractConfigSyncBus(ConfigSyncSettings settings) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("ConfigSyncSettings 不能为空"));
    }

    @Override
    public final String nodeId() {
        return settings.nodeId();
    }

    @Override
    public final ConfigSyncSettings settings() {
        return settings;
    }

    @Override
    public final boolean isRunning() {
        return running.get() && !closed.get();
    }

    @Override
    public final AutoCloseable subscribe(Consumer<ConfigSyncEvent> listener) {
        Checks.isNotNull(listener, () -> new IllegalArgumentException("ConfigSyncEvent 监听器不能为空"));
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /** 本节点忽略的自身回环事件累计次数（用于诊断与测试断言）。 */
    public final long ignoredSelfEventCount() {
        return ignoredSelfEvents.get();
    }

    /** 按 eventId 忽略的重复事件累计次数。 */
    public final long ignoredDuplicateEventCount() {
        return ignoredDuplicateEvents.get();
    }

    /** 实际分发给本地监听器的远端事件累计次数。 */
    public final long deliveredEventCount() {
        return deliveredEvents.get();
    }

    /**
     * 处理来自总线的一条原始事件：过滤本节点自环与重复事件后，逐一通知本地监听器。
     */
    protected final void dispatchIncoming(ConfigSyncEvent event) {
        if (event == null || closed.get()) {
            return;
        }
        if (event.isFrom(nodeId())) {
            ignoredSelfEvents.incrementAndGet();
            log.debug("忽略本节点自身配置同步事件: nodeId={}, eventId={}, topic={}, revision={}",
                    nodeId(), event.eventId(), event.topic(), event.revision());
            return;
        }
        if (!recordIfNew(event.eventId())) {
            ignoredDuplicateEvents.incrementAndGet();
            return;
        }
        deliveredEvents.incrementAndGet();
        for (Consumer<ConfigSyncEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (Throwable ex) {
                log.warn("配置同步监听器处理事件异常: eventId={}, topic={}, revision={}, error={}",
                        event.eventId(), event.topic(), event.revision(), ex.getMessage(), ex);
            }
        }
    }

    protected final void dispatchRawJson(String rawPayload) {
        if (rawPayload == null || rawPayload.isBlank()) {
            return;
        }
        try {
            dispatchIncoming(ConfigSyncEvent.fromJson(rawPayload));
        } catch (RuntimeException ex) {
            log.warn("忽略非法配置同步事件载荷: error={}", ex.getMessage());
        }
    }

    protected final void clearListeners() {
        listeners.clear();
    }

    private boolean recordIfNew(String eventId) {
        synchronized (dedupLock) {
            if (!recentEventIds.add(eventId)) {
                return false;
            }
            recentEventQueue.addLast(eventId);
            while (recentEventQueue.size() > MAX_RECENT_EVENT_IDS) {
                String evicted = recentEventQueue.pollFirst();
                if (evicted != null) {
                    recentEventIds.remove(evicted);
                }
            }
            return true;
        }
    }
}
