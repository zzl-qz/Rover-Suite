package com.rover.gateway.core.server;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.locks.LockSupport;
import lombok.extern.slf4j.Slf4j;

/**
 * 请求还没收齐，客户端半截不送。到期直接关这根连接，让 abort 把上游也拆掉。
 * 跟 Keep-Alive 空闲回收不是一回事：那个只踢没占 BUSY 的闲管子。
 *
 * <p>采用连接级截止时间戳 + 单共享守护线程周期扫描，避免每请求向 EventLoop 定时堆
 * （PriorityQueue）插入与取消定时任务带来的对象分配与堆维护开销。
 */
@Slf4j
final class InboundRequestStall {

    private static final AttributeKey<Watch> STALL =
            AttributeKey.valueOf("rover.inbound.requestStall");

    /** 扫描周期（毫秒）：兼顾 1 秒短超时精度与极低空转开销。 */
    private static final long SWEEP_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);

    private static final Set<Watch> ACTIVE_WATCHES = ConcurrentHashMap.newKeySet();

    private InboundRequestStall() {
    }

    /** 懒启动单例守护扫描线程：仅在首次 arm 时启动，随 JVM 自动退出，避免线程泄露。 */
    private static final class SweeperHolder {
        private static final Thread THREAD = startSweeper();

        private static Thread startSweeper() {
            Thread thread = new Thread(InboundRequestStall::sweepLoop, "rover-inbound-stall-sweeper");
            thread.setDaemon(true);
            thread.start();
            return thread;
        }

        static void ensureStarted() {
            if (THREAD == null) {
                throw new IllegalStateException("Inbound request stall sweeper failed to start");
            }
        }
    }

    /** 获取或为活跃连接注册唯一监控槽位（每条 TCP 连接仅注册一次）。 */
    static Watch watchFor(Channel channel) {
        if (channel == null || !channel.isActive()) {
            return null;
        }
        Watch existing = channel.attr(STALL).get();
        if (existing != null) {
            return existing;
        }
        SweeperHolder.ensureStarted();
        Watch created = new Watch(channel);
        Watch previous = channel.attr(STALL).setIfAbsent(created);
        if (previous != null) {
            return previous;
        }
        ACTIVE_WATCHES.add(created);
        channel.closeFuture().addListener(future -> ACTIVE_WATCHES.remove(created));
        if (!channel.isActive()) {
            ACTIVE_WATCHES.remove(created);
        }
        return created;
    }

    /** 开启或刷新入站请求超时截止时刻；timeoutSeconds <= 0 时等同取消。 */
    static void arm(Channel channel, int timeoutSeconds) {
        if (timeoutSeconds <= 0 || channel == null || !channel.isActive()) {
            cancel(channel);
            return;
        }
        Watch watch = watchFor(channel);
        if (watch != null) {
            watch.arm(timeoutSeconds);
        }
    }

    /** 取消当前连接的请求超时监控（热路径仅一次无锁写）。 */
    static void cancel(Channel channel) {
        if (channel == null) {
            return;
        }
        Watch watch = channel.attr(STALL).get();
        if (watch != null) {
            watch.cancel();
        }
    }

    /** 连接关闭时主动摘除槽位，避免等待下一次周期扫描。 */
    static void unregister(Channel channel) {
        if (channel == null) {
            return;
        }
        Watch watch = channel.attr(STALL).getAndSet(null);
        if (watch != null) {
            watch.cancel();
            ACTIVE_WATCHES.remove(watch);
        }
    }

    /** 仅用于单测观察当前受监控连接数。 */
    static int activeWatchCount() {
        return ACTIVE_WATCHES.size();
    }

    private static void sweepLoop() {
        while (true) {
            LockSupport.parkNanos(SWEEP_INTERVAL_NANOS);
            if (Thread.interrupted()) {
                continue;
            }
            if (ACTIVE_WATCHES.isEmpty()) {
                continue;
            }
            try {
                sweepOnce(System.nanoTime());
            } catch (Throwable err) {
                log.warn("Inbound request stall sweep failed", err);
            }
        }
    }

    static void sweepOnce(long nowNanos) {
        for (Watch watch : ACTIVE_WATCHES) {
            Channel channel = watch.channel;
            if (!channel.isActive()) {
                ACTIVE_WATCHES.remove(watch);
                continue;
            }
            long deadline = watch.deadlineNanos;
            if (deadline == 0L || nowNanos - deadline < 0L) {
                continue;
            }
            if (watch.lastTriggeredDeadline == deadline) {
                continue;
            }
            watch.lastTriggeredDeadline = deadline;
            try {
                channel.eventLoop().execute(() -> closeIfStillExpired(watch, deadline));
            } catch (RuntimeException rejected) {
                // EventLoop 正在停机时直接摘除，避免重复派发。
                ACTIVE_WATCHES.remove(watch);
            }
        }
    }

    private static void closeIfStillExpired(Watch watch, long expectedDeadline) {
        if (watch.compareAndCancel(expectedDeadline) && watch.channel.isActive()) {
            log.warn("Inbound request stalled, closing connection");
            watch.channel.close();
        }
    }

    static final class Watch {
        private static final AtomicLongFieldUpdater<Watch> DEADLINE_UPDATER =
                AtomicLongFieldUpdater.newUpdater(Watch.class, "deadlineNanos");

        final Channel channel;
        /** 0L 表示未开启；非 0 表示纳秒级截止时刻，通过差值判断避免 long 溢出问题。 */
        volatile long deadlineNanos;
        /** 仅由扫描线程读写：记录已触发过关连接任务的截止时刻，防止重复派发。 */
        long lastTriggeredDeadline;

        Watch(Channel channel) {
            this.channel = channel;
        }

        void arm(int timeoutSeconds) {
            if (timeoutSeconds <= 0) {
                cancel();
                return;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            if (deadline == 0L) {
                deadline = 1L;
            }
            DEADLINE_UPDATER.lazySet(this, deadline);
        }

        void cancel() {
            DEADLINE_UPDATER.lazySet(this, 0L);
        }

        boolean compareAndCancel(long expectedDeadline) {
            return DEADLINE_UPDATER.compareAndSet(this, expectedDeadline, 0L);
        }
    }
}
