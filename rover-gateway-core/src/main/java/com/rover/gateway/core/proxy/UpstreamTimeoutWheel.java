package com.rover.gateway.core.proxy;

import io.netty.channel.EventLoop;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 共享 O(1) 超时时间轮：统一管理出站请求超时、SSE 空闲超时与连接池排队超时。
 *
 * <p>到期回调在时间轮守护线程触发后自动切回目标 {@link EventLoop} 执行，避免跨线程操作 Channel。</p>
 */
final class UpstreamTimeoutWheel {

    static final long DEFAULT_TICK_MILLIS = 50L;
    static final int DEFAULT_TICKS_PER_WHEEL = 512;

    private final HashedWheelTimer timer;

    UpstreamTimeoutWheel() {
        this("rover-upstream-timeout", DEFAULT_TICK_MILLIS, DEFAULT_TICKS_PER_WHEEL);
    }

    UpstreamTimeoutWheel(String threadName, long tickMillis, int ticksPerWheel) {
        this.timer = new HashedWheelTimer(
                new DefaultThreadFactory(threadName, true),
                tickMillis,
                TimeUnit.MILLISECONDS,
                ticksPerWheel,
                false);
    }

    /**
     * 注册超时任务；触发前先按 {@code isDone} 短路，未完成时再切回 {@code loop} 执行 {@code onTimeout}。
     */
    Timeout scheduleOnEventLoop(
            EventLoop loop,
            long delay,
            TimeUnit unit,
            BooleanSupplier isDone,
            Runnable onTimeout) {
        return timer.newTimeout(ignored -> {
            if (isDone.getAsBoolean()) {
                return;
            }
            if (loop.inEventLoop()) {
                onTimeout.run();
                return;
            }
            try {
                loop.execute(onTimeout);
            } catch (RejectedExecutionException alreadyTerminated) {
                if (!isDone.getAsBoolean()) {
                    onTimeout.run();
                }
            }
        }, Math.max(0L, delay), unit);
    }

    void stop() {
        timer.stop();
    }
}
