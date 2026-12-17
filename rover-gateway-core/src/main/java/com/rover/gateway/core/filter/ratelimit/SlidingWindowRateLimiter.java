package com.rover.gateway.core.filter.ratelimit;

import java.util.concurrent.atomic.AtomicLong;

/** 无锁双槽 CAS 加权滑动窗口限流器：以当前窗口和上一窗口的加权计数平滑窗口边界。 */
final class SlidingWindowRateLimiter implements RateLimiter {

    /** 键表容量：只用于保护内存，不作为限流判据。 */
    static final int MAX_KEYS = 4096;
    private static final String GLOBAL_KEY = "__global__";
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final int COUNT_BITS = 32;
    private static final long COUNT_MASK = 0xFFFF_FFFFL;
    private static final long INITIAL_WINDOW_OFFSET = 2L;

    private final long limit;
    private final long windowNanos;
    private final SlidingCounter globalCounter;
    private volatile boolean globalUsed;
    private final BoundedKeyTable<SlidingCounter> counters = new BoundedKeyTable<>(MAX_KEYS);

    SlidingWindowRateLimiter(long limit, int windowSeconds) {
        this.limit = limit;
        this.windowNanos = windowSeconds * NANOS_PER_SECOND;
        this.globalCounter = new SlidingCounter(this.windowNanos);
    }

    @Override
    public boolean tryAcquire(String key) {
        if (limit <= 0L) {
            return false;
        }
        if (GLOBAL_KEY.equals(key)) {
            if (!globalUsed) {
                globalUsed = true;
            }
            return globalCounter.tryAcquire(System.nanoTime(), limit, windowNanos);
        }
        // 键表满时淘汰空闲键，而不是把新键判成超限：
        // 否则 RESTful 路径很快填满 4096 个键，之后所有新路径永久 429。
        BoundedKeyTable.Entry<SlidingCounter> entry = counters.resolveEntry(
                key, () -> new SlidingCounter(windowNanos));
        long now = System.nanoTime();
        if (counters.isAboveHalf()) {
            entry.touch(now);
        }
        return entry.value().tryAcquire(now, limit, windowNanos);
    }

    /** 当前跟踪的键数量，供测试与诊断使用。 */
    int trackedKeys() {
        return counters.size() + (globalUsed ? 1 : 0);
    }

    /**
     * 单个键的无锁双槽（奇/偶窗口）计数器：
     * 每个槽位以单 {@link AtomicLong} 打包 {@code (windowIndex << 32) | count}，彻底消除 {@code synchronized}。
     */
    private static final class SlidingCounter {

        private final long originNanos;
        private final AtomicLong evenSlot = new AtomicLong();
        private final AtomicLong oddSlot = new AtomicLong();

        private SlidingCounter(long windowNanos) {
            long now = System.nanoTime();
            this.originNanos = now - Math.floorMod(now, windowNanos);
        }

        private boolean tryAcquire(long initialNow, long limit, long windowNanos) {
            long now = initialNow;
            while (true) {
                long elapsed = now - originNanos;
                if (elapsed < 0L) {
                    elapsed = 0L;
                }
                long windowIndex = (elapsed / windowNanos) + INITIAL_WINDOW_OFFSET;
                long offsetNanos = elapsed % windowNanos;
                AtomicLong currentSlot = (windowIndex & 1L) == 0L ? evenSlot : oddSlot;
                AtomicLong previousSlot = (windowIndex & 1L) == 0L ? oddSlot : evenSlot;

                long prevPacked = previousSlot.get();
                long prevWin = prevPacked >>> COUNT_BITS;
                long prevCount = prevWin == windowIndex - 1L ? (prevPacked & COUNT_MASK) : 0L;
                double previousWeight = (double) (windowNanos - offsetNanos) / windowNanos;
                double weightedPrev = prevCount * previousWeight;

                boolean staleWindow = false;
                while (true) {
                    long curPacked = currentSlot.get();
                    long curWin = curPacked >>> COUNT_BITS;
                    if (curWin > windowIndex) {
                        staleWindow = true;
                        break;
                    }
                    long curCount = curWin == windowIndex ? (curPacked & COUNT_MASK) : 0L;
                    if (weightedPrev + curCount >= limit) {
                        return false;
                    }
                    long nextCount = curCount < COUNT_MASK ? curCount + 1L : COUNT_MASK;
                    long nextPacked = (windowIndex << COUNT_BITS) | nextCount;
                    if (currentSlot.compareAndSet(curPacked, nextPacked)) {
                        return true;
                    }
                }
                if (!staleWindow) {
                    return false;
                }
                now = System.nanoTime();
            }
        }
    }
}