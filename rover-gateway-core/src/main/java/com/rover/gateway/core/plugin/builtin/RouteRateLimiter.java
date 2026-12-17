package com.rover.gateway.core.plugin.builtin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 路由插件专用的无锁本地限流实现：与全局限流器保持相同的有界键表（{@code MAX_KEYS = 4096}）、
 * 无锁 GCRA 令牌桶（支持浮点速率 {@code double permitsPerSecond}）及无锁双槽 CAS 加权滑动窗口算法。
 *
 * <p>单键（{@code key="route"} → {@code "__route__"}）直接命中 {@code final} 单桶引用，跳过 {@link ConcurrentHashMap} 查找。
 */
interface RouteRateLimiter {

    int MAX_KEYS = 4096;
    String ROUTE_KEY = "__route__";

    boolean tryAcquire(String key);

    /** 无锁 GCRA 令牌桶限流器：按纳秒平滑补充令牌，零 {@code synchronized}，永不阻塞 EventLoop。 */
    final class TokenBucket implements RouteRateLimiter {

        private static final double NANOS_PER_SECOND = 1_000_000_000.0d;
        private static final long MAX_BOUNDED_NANOS = Long.MAX_VALUE / 4L;

        private final long burst;
        private final long emissionIntervalNanos;
        private final long maxDelayNanos;
        private final GcraBucket routeBucket;
        private final Map<String, GcraBucket> buckets = new ConcurrentHashMap<>();

        TokenBucket(double permitsPerSecond, int burst) {
            this.burst = Math.max(0L, burst);
            if (permitsPerSecond > 0.0d) {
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
            this.routeBucket = newBucket();
        }

        @Override
        public boolean tryAcquire(String key) {
            if (burst <= 0L) {
                return false;
            }
            if (ROUTE_KEY.equals(key)) {
                return routeBucket.tryAcquire(emissionIntervalNanos, maxDelayNanos);
            }
            GcraBucket existing = buckets.get(key);
            if (existing != null) {
                return existing.tryAcquire(emissionIntervalNanos, maxDelayNanos);
            }
            if (buckets.size() >= MAX_KEYS) {
                return false;
            }
            return buckets.computeIfAbsent(key, ignored -> newBucket())
                    .tryAcquire(emissionIntervalNanos, maxDelayNanos);
        }

        private GcraBucket newBucket() {
            return emissionIntervalNanos > 0L
                    ? new GcraBucket(System.nanoTime())
                    : new GcraBucket(burst);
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

        private static final class GcraBucket {

            private final AtomicLong state;

            private GcraBucket(long initialState) {
                this.state = new AtomicLong(initialState);
            }

            private boolean tryAcquire(long emissionIntervalNanos, long maxDelayNanos) {
                if (emissionIntervalNanos == 0L) {
                    return tryAcquireFixedBurst();
                }
                long now = System.nanoTime();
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

    /** 无锁双槽 CAS 加权滑动窗口限流器：以当前窗口与上一窗口的线性权重平滑边界突发。 */
    final class SlidingWindow implements RouteRateLimiter {

        private static final long NANOS_PER_SECOND = 1_000_000_000L;
        private static final int COUNT_BITS = 32;
        private static final long COUNT_MASK = 0xFFFF_FFFFL;
        private static final long INITIAL_WINDOW_OFFSET = 2L;

        private final long limit;
        private final long windowNanos;
        private final SlidingCounter routeCounter;
        private final Map<String, SlidingCounter> counters = new ConcurrentHashMap<>();

        SlidingWindow(int limit, int windowSeconds) {
            this.limit = limit;
            this.windowNanos = windowSeconds * NANOS_PER_SECOND;
            this.routeCounter = new SlidingCounter(this.windowNanos);
        }

        @Override
        public boolean tryAcquire(String key) {
            if (limit <= 0L) {
                return false;
            }
            if (ROUTE_KEY.equals(key)) {
                return routeCounter.tryAcquire(limit, windowNanos);
            }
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

            private final long originNanos;
            private final AtomicLong evenSlot = new AtomicLong();
            private final AtomicLong oddSlot = new AtomicLong();

            private SlidingCounter(long windowNanos) {
                long now = System.nanoTime();
                this.originNanos = now - Math.floorMod(now, windowNanos);
            }

            private boolean tryAcquire(long limit, long windowNanos) {
                while (true) {
                    long now = System.nanoTime();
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
                }
            }
        }
    }
}
