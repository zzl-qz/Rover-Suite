package com.rover.gateway.core.filter.ratelimit;

/** 以当前窗口和上一窗口的加权计数平滑窗口边界。 */
final class SlidingWindowRateLimiter implements RateLimiter {

    /** 键表容量：只用于保护内存，不作为限流判据。 */
    static final int MAX_KEYS = 4096;

    private final long limit;
    private final long windowNanos;
    private final BoundedKeyTable<SlidingCounter> counters = new BoundedKeyTable<>(MAX_KEYS);

    SlidingWindowRateLimiter(long limit, int windowSeconds) {
        this.limit = limit;
        this.windowNanos = windowSeconds * 1_000_000_000L;
    }

    @Override
    public boolean tryAcquire(String key) {
        // 键表满时淘汰空闲键，而不是把新键判成超限：
        // 否则 RESTful 路径很快填满 4096 个键，之后所有新路径永久 429。
        return counters.computeIfAbsent(key, SlidingCounter::new)
                .tryAcquire(limit, windowNanos);
    }

    /** 当前跟踪的键数量，供测试与诊断使用。 */
    int trackedKeys() {
        return counters.size();
    }

    /** 单个键的窗口计数，只服务当前算法，无独立复用价值。 */
    private static final class SlidingCounter {

        private long windowStart = System.nanoTime();
        private long currentCount;
        private long previousCount;

        private synchronized boolean tryAcquire(long limit, long windowNanos) {
            long now = System.nanoTime();
            long currentWindow = now - Math.floorMod(now, windowNanos);
            if (currentWindow != windowStart) {
                long windowsElapsed = Math.max(1, (currentWindow - windowStart) / windowNanos);
                previousCount = windowsElapsed == 1 ? currentCount : 0;
                currentCount = 0;
                windowStart = currentWindow;
            }

            double previousWeight = 1.0
                    - ((double) (now - windowStart) / windowNanos);
            double estimated = previousCount * Math.max(0.0, previousWeight) + currentCount;
            if (estimated >= limit) {
                return false;
            }
            currentCount++;
            return true;
        }
    }
}