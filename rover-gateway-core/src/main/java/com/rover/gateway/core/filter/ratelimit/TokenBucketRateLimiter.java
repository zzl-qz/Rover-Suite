package com.rover.gateway.core.filter.ratelimit;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 无锁 GCRA（Generic Cell Rate Algorithm）令牌桶限流器：
 * 数学等价于平滑令牌桶，单 {@link AtomicLong} CAS 完成判定与扣减，零 {@code synchronized} 阻塞。
 */
final class TokenBucketRateLimiter implements RateLimiter {

    /** 键表容量：只用于保护内存，不作为限流判据。 */
    static final int MAX_KEYS = 4096;
    private static final String GLOBAL_KEY = "__global__";
    private static final double NANOS_PER_SECOND = 1_000_000_000.0d;
    private static final long MAX_BOUNDED_NANOS = Long.MAX_VALUE / 4L;

    private final long burst;
    /** 每令牌补充间隔（纳秒）；0 表示 permitsPerSecond <= 0（仅允许消耗初始突发，不补充）。 */
    private final long emissionIntervalNanos;
    /** 允许的最大理论到达时间超前量：(burst - 1) * emissionIntervalNanos。 */
    private final long maxDelayNanos;
    private final GcraBucket globalBucket;
    private volatile boolean globalUsed;
    private final BoundedKeyTable<GcraBucket> buckets = new BoundedKeyTable<>(MAX_KEYS);

    TokenBucketRateLimiter(long permitsPerSecond, long burst) {
        this.burst = Math.max(0L, burst);
        if (permitsPerSecond > 0L) {
            double rawInterval = NANOS_PER_SECOND / permitsPerSecond;
            this.emissionIntervalNanos = rawInterval >= MAX_BOUNDED_NANOS
                    ? MAX_BOUNDED_NANOS
                    : Math.max(1L, Math.round(rawInterval));
            this.maxDelayNanos = this.burst <= 1L
                    ? 0L
                    : saturatingMultiply(this.burst - 1L, this.emissionIntervalNanos);
        } else {
            this.emissionIntervalNanos = 0L;
            this.maxDelayNanos = 0L;
        }
        this.globalBucket = newBucket();
    }

    @Override
    public boolean tryAcquire(String key) {
        if (burst <= 0L) {
            return false;
        }
        if (GLOBAL_KEY.equals(key)) {
            if (!globalUsed) {
                globalUsed = true;
            }
            return globalBucket.tryAcquire(System.nanoTime(), emissionIntervalNanos, maxDelayNanos);
        }
        // 与滑动窗口一致：表满淘汰空闲键，绝不因容量不足拒绝新键；表过半时复用本次时钟更新访问时间。
        BoundedKeyTable.Entry<GcraBucket> entry = buckets.resolveEntry(key, this::newBucket);
        long now = System.nanoTime();
        if (buckets.isAboveHalf()) {
            entry.touch(now);
        }
        return entry.value().tryAcquire(now, emissionIntervalNanos, maxDelayNanos);
    }

    private GcraBucket newBucket() {
        return emissionIntervalNanos > 0L
                ? GcraBucket.forRate(System.nanoTime())
                : GcraBucket.forFixedBurst(burst);
    }

    /** 当前跟踪的键数量，供测试与诊断使用。 */
    int trackedKeys() {
        return buckets.size() + (globalUsed ? 1 : 0);
    }

    private static long saturatingMultiply(long count, long unitNanos) {
        if (count <= 0L || unitNanos <= 0L) {
            return 0L;
        }
        if (count > MAX_BOUNDED_NANOS / unitNanos) {
            return MAX_BOUNDED_NANOS;
        }
        return count * unitNanos;
    }

    /** 单键无锁 GCRA 状态：常规速率模式存理论满桶时刻（TAT），零速率模式存剩余突发配额。 */
    private static final class GcraBucket {

        private final AtomicLong state;

        private GcraBucket(long initialState) {
            this.state = new AtomicLong(initialState);
        }

        private static GcraBucket forRate(long nowNanos) {
            return new GcraBucket(nowNanos);
        }

        private static GcraBucket forFixedBurst(long burst) {
            return new GcraBucket(burst);
        }

        private boolean tryAcquire(long now, long emissionIntervalNanos, long maxDelayNanos) {
            if (emissionIntervalNanos == 0L) {
                return tryAcquireFixedBurst();
            }
            while (true) {
                long currentTat = state.get();
                long delay = currentTat - now;
                if (delay > maxDelayNanos) {
                    return false;
                }
                long base = delay > 0L ? currentTat : now;
                long nextTat = base + emissionIntervalNanos;
                if (state.compareAndSet(currentTat, nextTat)) {
                    return true;
                }
            }
        }

        private boolean tryAcquireFixedBurst() {
            while (true) {
                long remaining = state.get();
                if (remaining <= 0L) {
                    return false;
                }
                if (state.compareAndSet(remaining, remaining - 1L)) {
                    return true;
                }
            }
        }
    }
}