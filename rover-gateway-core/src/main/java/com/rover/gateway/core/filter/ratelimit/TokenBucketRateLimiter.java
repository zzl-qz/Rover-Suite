package com.rover.gateway.core.filter.ratelimit;

/** 平滑补充令牌，允许在桶容量内短时突发。 */
final class TokenBucketRateLimiter implements RateLimiter {

    /** 键表容量：只用于保护内存，不作为限流判据。 */
    static final int MAX_KEYS = 4096;

    private final long permitsPerSecond;
    private final double capacity;
    private final BoundedKeyTable<Bucket> buckets = new BoundedKeyTable<>(MAX_KEYS);

    TokenBucketRateLimiter(long permitsPerSecond, long burst) {
        this.permitsPerSecond = permitsPerSecond;
        this.capacity = burst;
    }

    @Override
    public boolean tryAcquire(String key) {
        // 与滑动窗口一致：表满淘汰空闲键，绝不因容量不足拒绝新键。
        return buckets.computeIfAbsent(key, this::newBucket)
                .tryAcquire(permitsPerSecond, capacity);
    }

    private Bucket newBucket() {
        return new Bucket(capacity);
    }

    /** 当前跟踪的键数量，供测试与诊断使用。 */
    int trackedKeys() {
        return buckets.size();
    }

    /** 单个键的令牌余额，只服务令牌桶算法，无独立复用价值。 */
    private static final class Bucket {

        private double tokens;
        private long lastNanos = System.nanoTime();

        private Bucket(double capacity) {
            this.tokens = capacity;
        }

        private synchronized boolean tryAcquire(long permitsPerSecond, double capacity) {
            long now = System.nanoTime();
            long elapsed = Math.max(0, now - lastNanos);
            tokens = Math.min(capacity,
                    tokens + (elapsed / 1_000_000_000.0) * permitsPerSecond);
            lastNanos = now;
            if (tokens < 1.0) {
                return false;
            }
            tokens -= 1.0;
            return true;
        }
    }
}