package com.rover.gateway.core.plugin.builtin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 路由插件专用的本地限流实现：与全局限流器保持相同的有界键表（{@code MAX_KEYS = 4096}）、
 * 令牌桶（支持浮点速率 {@code double permitsPerSecond}）及加权滑动窗口算法。
 */
interface RouteRateLimiter {

    int MAX_KEYS = 4096;

    boolean tryAcquire(String key);

    /** 令牌桶限流器：按纳秒平滑补充令牌，允许在突发容量内短时放行。 */
    final class TokenBucket implements RouteRateLimiter {

        private final double permitsPerSecond;
        private final double capacity;
        private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

        TokenBucket(double permitsPerSecond, int burst) {
            this.permitsPerSecond = permitsPerSecond;
            this.capacity = burst;
        }

        @Override
        public boolean tryAcquire(String key) {
            Bucket existing = buckets.get(key);
            if (existing != null) {
                return existing.tryAcquire(permitsPerSecond, capacity);
            }
            if (buckets.size() >= MAX_KEYS) {
                return false;
            }
            return buckets.computeIfAbsent(key, ignored -> new Bucket(capacity))
                    .tryAcquire(permitsPerSecond, capacity);
        }

        private static final class Bucket {

            private double tokens;
            private long lastNanos = System.nanoTime();

            private Bucket(double capacity) {
                this.tokens = capacity;
            }

            private synchronized boolean tryAcquire(double permitsPerSecond, double capacity) {
                long now = System.nanoTime();
                long elapsed = Math.max(0L, now - lastNanos);
                tokens = Math.min(capacity, tokens + (elapsed / 1_000_000_000.0d) * permitsPerSecond);
                lastNanos = now;
                if (tokens < 1.0d) {
                    return false;
                }
                tokens -= 1.0d;
                return true;
            }
        }
    }

    /** 加权滑动窗口限流器：以当前窗口与上一窗口的线性权重平滑边界突发。 */
    final class SlidingWindow implements RouteRateLimiter {

        private final long limit;
        private final long windowNanos;
        private final Map<String, SlidingCounter> counters = new ConcurrentHashMap<>();

        SlidingWindow(int limit, int windowSeconds) {
            this.limit = limit;
            this.windowNanos = windowSeconds * 1_000_000_000L;
        }

        @Override
        public boolean tryAcquire(String key) {
            SlidingCounter existing = counters.get(key);
            if (existing != null) {
                return existing.tryAcquire(limit, windowNanos);
            }
            if (counters.size() >= MAX_KEYS) {
                return false;
            }
            return counters.computeIfAbsent(key, ignored -> new SlidingCounter(windowNanos))
                    .tryAcquire(limit, windowNanos);
        }

        private static final class SlidingCounter {

            private long windowStart;
            private long currentCount;
            private long previousCount;

            private SlidingCounter(long windowNanos) {
                long now = System.nanoTime();
                this.windowStart = now - Math.floorMod(now, windowNanos);
            }

            private synchronized boolean tryAcquire(long limit, long windowNanos) {
                long now = System.nanoTime();
                long currentWindow = now - Math.floorMod(now, windowNanos);
                if (currentWindow != windowStart) {
                    long windowsElapsed = Math.max(1L, (currentWindow - windowStart) / windowNanos);
                    previousCount = windowsElapsed == 1L ? currentCount : 0L;
                    currentCount = 0L;
                    windowStart = currentWindow;
                }
                double previousWeight = 1.0d - ((double) (now - windowStart) / windowNanos);
                double estimated = previousCount * Math.max(0.0d, previousWeight) + currentCount;
                if (estimated >= limit) {
                    return false;
                }
                currentCount++;
                return true;
            }
        }
    }
}
