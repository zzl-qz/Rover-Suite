package com.rover.gateway.core.sync;

import com.rover.common.util.Checks;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 轻量定时版本比对兜底同步总线（适用于共享 MySQL / SQLite 目录且未部署 Redis / PG NOTIFY 的场景）。
 *
 * <p>仅在探测到共享存储版本号变化时才构造事件并触发本地监听器，版本未变时零重载开销；
 * 本节点写操作通过 {@link #publish(ConfigSyncEvent)} 提前推进本地水位，避免下一次轮询误触发自环重载。
 */
@Slf4j
public final class PollingConfigSyncBus extends AbstractConfigSyncBus {

    private static final String REMOTE_POLL_ORIGIN_PREFIX = "polling-remote:";
    private static final long UNINITIALIZED_REVISION = -1L;

    private final LongSupplier revisionSupplier;
    private final String topic;
    private final AtomicLong lastObservedRevision = new AtomicLong(UNINITIALIZED_REVISION);
    private final AtomicLong pollCount = new AtomicLong();
    private final AtomicReference<ScheduledExecutorService> schedulerRef = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> taskRef = new AtomicReference<>();
    private volatile Thread workerThread;

    public PollingConfigSyncBus(LongSupplier revisionSupplier, ConfigSyncSettings settings) {
        this(revisionSupplier, ConfigSyncEvent.TOPIC_ROUTES, settings);
    }

    public PollingConfigSyncBus(LongSupplier revisionSupplier, String topic, ConfigSyncSettings settings) {
        super(settings);
        this.revisionSupplier = Checks.isNotNull(
                revisionSupplier, () -> new IllegalArgumentException("revisionSupplier 不能为空"));
        this.topic = Checks.isNotBlank(topic, () -> new IllegalArgumentException("topic 不能为空"));
    }

    @Override
    public void start() {
        Checks.isTrue(!closed.get(), () -> new IllegalStateException("PollingConfigSyncBus 已关闭，不能重复启动"));
        if (!running.compareAndSet(false, true)) {
            return;
        }
        long initial = safeReadRevision();
        if (initial >= 0L) {
            lastObservedRevision.accumulateAndGet(initial, Math::max);
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rover-polling-sync-" + nodeId());
            thread.setDaemon(true);
            workerThread = thread;
            return thread;
        });
        schedulerRef.set(scheduler);
        ScheduledFuture<?> future = scheduler.scheduleWithFixedDelay(
                this::pollOnceSafe,
                settings.pollIntervalMillis(),
                settings.pollIntervalMillis(),
                TimeUnit.MILLISECONDS);
        taskRef.set(future);
        log.info("轮询兜底配置同步总线已启动: nodeId={}, topic={}, intervalMs={}, initialRevision={}",
                nodeId(), topic, settings.pollIntervalMillis(), lastObservedRevision.get());
    }

    @Override
    public void publish(ConfigSyncEvent event) {
        Checks.isNotNull(event, () -> new IllegalArgumentException("ConfigSyncEvent 不能为空"));
        if (closed.get()) {
            return;
        }
        // 本地提交后提前推进本节点观测水位，确保下一次轮询命中相同版本时零重载开销。
        lastObservedRevision.accumulateAndGet(event.revision(), Math::max);
    }

    /**
     * 主动执行一次版本比对探测：版本号发生变化时触发远端变更事件并返回 {@code true}，未变化返回 {@code false}。
     */
    public boolean pollOnce() {
        if (closed.get()) {
            return false;
        }
        pollCount.incrementAndGet();
        long current = revisionSupplier.getAsLong();
        if (current < 0L) {
            return false;
        }
        long previous = lastObservedRevision.get();
        if (current == previous) {
            return false;
        }
        if (previous >= 0L && current < previous) {
            return false;
        }
        if (!lastObservedRevision.compareAndSet(previous, current)) {
            return false;
        }
        if (previous == UNINITIALIZED_REVISION && current == 0L) {
            return false;
        }
        ConfigSyncEvent event = ConfigSyncEvent.create(REMOTE_POLL_ORIGIN_PREFIX + settings.channel(), topic, current);
        dispatchIncoming(event);
        return true;
    }

    /** 已执行轮询探测次数。 */
    public long pollCount() {
        return pollCount.get();
    }

    /** 最近一次观测到的版本号（未初始化时为 -1）。 */
    public long lastObservedRevision() {
        return lastObservedRevision.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        ScheduledFuture<?> future = taskRef.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
        ScheduledExecutorService scheduler = schedulerRef.getAndSet(null);
        if (scheduler != null) {
            scheduler.shutdownNow();
            if (Thread.currentThread() != workerThread) {
                try {
                    scheduler.awaitTermination(2L, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        clearListeners();
    }

    private void pollOnceSafe() {
        if (!isRunning()) {
            return;
        }
        try {
            pollOnce();
        } catch (Throwable ex) {
            log.warn("轮询检测共享配置版本异常: nodeId={}, reason={}", nodeId(), ex.getMessage());
        }
    }

    private long safeReadRevision() {
        try {
            return revisionSupplier.getAsLong();
        } catch (Throwable ex) {
            log.warn("初始化读取共享配置版本失败: nodeId={}, reason={}", nodeId(), ex.getMessage());
            return UNINITIALIZED_REVISION;
        }
    }
}
