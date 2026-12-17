package com.rover.gateway.core.logging;

import com.rover.common.util.Checks;
import io.netty.util.internal.PlatformDependent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import lombok.extern.slf4j.Slf4j;

/**
 * 异步无锁结构化访问日志写入引擎：
 * <ul>
 *   <li>热路径使用 Netty 内置有界无锁 MPSC 队列（{@link PlatformDependent#newFixedMpscQueue(int)}）零锁入队；</li>
 *   <li>队满时立即累加 {@link #droppedCount()} 并返回 {@code false}，绝不阻塞 EventLoop；</li>
 *   <li>单条后台 daemon 刷盘线程按 {@code batchSize} 或 {@code flushIntervalMs} 批量序列化并写入 {@link AccessLogSink}；</li>
 *   <li>{@link #close()} 排空队列内全部剩余记录并优雅关闭底层 Sink 与后台线程。</li>
 * </ul>
 */
@Slf4j
public final class AsyncAccessLogWriter implements AutoCloseable {

    private static final String THREAD_NAME_PREFIX = "rover-access-log-flusher-";
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long MIN_SYNC_WAIT_MILLIS = 5_000L;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    private final AccessLogSettings settings;
    private final AccessLogSink sink;
    private final Queue<AccessLogRecord> queue;
    private final long flushIntervalNanos;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final LongAdder writtenCount = new LongAdder();
    private final LongAdder droppedCount = new LongAdder();
    private final LongAdder failedCount = new LongAdder();
    private final AtomicLong requestedFlushGen = new AtomicLong(0L);
    private final AtomicLong completedFlushGen = new AtomicLong(0L);
    private final Object flushMonitor = new Object();
    private final Thread flusherThread;
    private volatile boolean parked;

    /** 使用配置内置输出目标构造并启动异步访问日志引擎。 */
    public AsyncAccessLogWriter(AccessLogSettings settings) {
        this(settings, AccessLogSink.create(
                Checks.isNotNull(settings, () -> new IllegalArgumentException("AccessLogSettings 不能为空"))));
    }

    /** 使用自定义 {@link AccessLogSink} 构造并启动异步访问日志引擎（便于测试与扩展）。 */
    public AsyncAccessLogWriter(AccessLogSettings settings, AccessLogSink sink) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("AccessLogSettings 不能为空"));
        this.sink = Checks.isNotNull(sink, () -> new IllegalArgumentException("AccessLogSink 不能为空"));
        this.queue = PlatformDependent.newFixedMpscQueue(this.settings.maxQueueSize());
        this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(this.settings.flushIntervalMs());
        Thread thread = new Thread(this::runFlusherLoop, THREAD_NAME_PREFIX + THREAD_SEQ.incrementAndGet());
        thread.setDaemon(true);
        this.flusherThread = thread;
        thread.start();
    }

    /**
     * 无锁非阻塞投递一条结构化访问日志。
     * 队满或引擎已关闭时立即丢弃并返回 {@code false}，绝不阻塞调用线程。
     */
    public boolean offer(AccessLogRecord record) {
        if (record == null || closed.get()) {
            return false;
        }
        if (!queue.offer(record)) {
            droppedCount.increment();
            return false;
        }
        if (parked) {
            LockSupport.unpark(flusherThread);
        }
        return true;
    }

    /** 触发一次立即刷盘，并等待此前已入队的记录完成写出（带超时保护）。 */
    public void flush() {
        if (closed.get() || !flusherThread.isAlive()) {
            return;
        }
        long target = requestedFlushGen.incrementAndGet();
        LockSupport.unpark(flusherThread);
        awaitFlushGeneration(target, syncWaitMillis());
    }

    /** 停止接收新日志，排空队列中全部剩余记录，并关闭底层 Sink 与后台线程。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LockSupport.unpark(flusherThread);
        try {
            flusherThread.join(syncWaitMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public AccessLogSettings settings() {
        return settings;
    }

    /** 已成功刷盘的日志记录总数。 */
    public long writtenCount() {
        return writtenCount.sum();
    }

    /** 因队列满主动丢弃的日志记录总数。 */
    public long droppedCount() {
        return droppedCount.sum();
    }

    /** 刷盘失败的日志记录总数。 */
    public long failedCount() {
        return failedCount.sum();
    }

    /** 当前队列积压长度（近似值）。 */
    public int queueSize() {
        return queue.size();
    }

    /** 后台刷盘线程是否存活。 */
    public boolean isWorkerAlive() {
        return flusherThread.isAlive();
    }

    private void runFlusherLoop() {
        int batchLimit = settings.batchSize();
        List<AccessLogRecord> batch = new ArrayList<>(batchLimit);
        long batchStartNanos = 0L;
        try {
            while (true) {
                long seenFlushGen = requestedFlushGen.get();
                drainInto(batch, batchLimit);
                long now = System.nanoTime();
                if (batch.isEmpty()) {
                    if (seenFlushGen > completedFlushGen.get()) {
                        flushSinkQuietly();
                        completeFlush(seenFlushGen);
                    }
                    if (closed.get() && queue.isEmpty()) {
                        break;
                    }
                    parkUntilWork(flushIntervalNanos);
                    continue;
                }
                if (batchStartNanos == 0L) {
                    batchStartNanos = now;
                }
                boolean batchFull = batch.size() >= batchLimit;
                boolean intervalElapsed = (now - batchStartNanos) >= flushIntervalNanos;
                boolean flushRequested = seenFlushGen > completedFlushGen.get();
                boolean closing = closed.get();
                if (batchFull || intervalElapsed || flushRequested || closing) {
                    writeBatchSafely(batch);
                    batch.clear();
                    batchStartNanos = 0L;
                    if (flushRequested && queue.isEmpty()) {
                        flushSinkQuietly();
                        completeFlush(seenFlushGen);
                    }
                    continue;
                }
                long waitNanos = Math.max(1L, flushIntervalNanos - (now - batchStartNanos));
                parkUntilWork(waitNanos);
            }
            // 关闭前彻底排空最后一轮可能并发落入队列的尾记录。
            drainRemainingOnClose(batch, batchLimit);
        } finally {
            closeSinkQuietly();
            completeFlush(requestedFlushGen.get());
        }
    }

    private void drainInto(List<AccessLogRecord> batch, int batchLimit) {
        while (batch.size() < batchLimit) {
            AccessLogRecord next = queue.poll();
            if (next == null) {
                break;
            }
            batch.add(next);
        }
    }

    private void drainRemainingOnClose(List<AccessLogRecord> batch, int batchLimit) {
        while (true) {
            drainInto(batch, batchLimit);
            if (batch.isEmpty()) {
                break;
            }
            writeBatchSafely(batch);
            batch.clear();
        }
        flushSinkQuietly();
    }

    private void writeBatchSafely(List<AccessLogRecord> batch) {
        if (batch.isEmpty()) {
            return;
        }
        try {
            sink.writeBatch(batch);
            writtenCount.add(batch.size());
        } catch (Exception err) {
            failedCount.add(batch.size());
            log.warn("异步访问日志刷盘失败: sink={}, batchSize={}", settings.sinkType(), batch.size(), err);
        }
    }

    private void flushSinkQuietly() {
        try {
            sink.flush();
        } catch (IOException | RuntimeException err) {
            log.debug("刷新访问日志输出目标失败: sink={}", settings.sinkType(), err);
        }
    }

    private void closeSinkQuietly() {
        try {
            sink.close();
        } catch (IOException | RuntimeException err) {
            log.warn("关闭访问日志输出目标失败: sink={}", settings.sinkType(), err);
        }
    }

    private void parkUntilWork(long waitNanos) {
        parked = true;
        if (queue.isEmpty() && !closed.get() && requestedFlushGen.get() == completedFlushGen.get()) {
            LockSupport.parkNanos(waitNanos);
        }
        parked = false;
    }

    private void completeFlush(long generation) {
        synchronized (flushMonitor) {
            if (generation > completedFlushGen.get()) {
                completedFlushGen.set(generation);
            }
            flushMonitor.notifyAll();
        }
    }

    private void awaitFlushGeneration(long target, long waitMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        synchronized (flushMonitor) {
            while (completedFlushGen.get() < target && flusherThread.isAlive()) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long millis = remainingNanos / NANOS_PER_MILLI;
                int nanos = (int) (remainingNanos % NANOS_PER_MILLI);
                try {
                    flushMonitor.wait(millis, nanos);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private long syncWaitMillis() {
        return Math.max(MIN_SYNC_WAIT_MILLIS, settings.httpTimeoutMs() * 2L);
    }
}
