package com.rover.gateway.core.filter.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJA：限流 key 表只增不删，累计 4096 个路径后所有新路径永久 429。
 *
 * <p>修复后：键表容量只保护内存，满时淘汰最久未访问的键；新键永远能拿到状态，
 * 是否放行只由限流算法本身决定。
 */
class RateLimiterKeyTableTest {

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("同一键在配额内放行，超出配额拒绝")
    void slidingWindowEnforcesLimitPerKey() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(3, 60);
        assertTrue(limiter.tryAcquire("/a"));
        assertTrue(limiter.tryAcquire("/a"));
        assertTrue(limiter.tryAcquire("/a"));
        assertFalse(limiter.tryAcquire("/a"), "第 4 次应超限");
    }

    @Test
    @DisplayName("不同键各有独立配额")
    void slidingWindowKeepsKeysIndependent() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(1, 60);
        assertTrue(limiter.tryAcquire("/a"));
        assertFalse(limiter.tryAcquire("/a"));
        assertTrue(limiter.tryAcquire("/b"), "另一个键应有自己的配额");
    }

    @Test
    @DisplayName("令牌桶在容量内放行，耗尽后拒绝")
    void tokenBucketEnforcesBurst() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(0, 2);
        assertTrue(limiter.tryAcquire("/a"));
        assertTrue(limiter.tryAcquire("/a"));
        assertFalse(limiter.tryAcquire("/a"), "令牌耗尽应拒绝");
    }

    // ---------- 边界：正好到容量上限 ----------

    @Test
    @DisplayName("键数正好等于 MAX_KEYS 时，新键仍能放行（回归本期 bug）")
    void slidingWindowAcceptsNewKeyAtCapacityBoundary() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(100, 60);
        for (int i = 0; i < SlidingWindowRateLimiter.MAX_KEYS; i++) {
            assertTrue(limiter.tryAcquire("/p" + i), "填充阶段不应拒绝 /p" + i);
        }
        // 修复前：这里返回 false，新路径被永久 429
        assertTrue(limiter.tryAcquire("/brand-new"),
                "键表满后，新路径仍应按自己的配额放行，而不是直接 429");
    }

    @Test
    @DisplayName("超出容量后键表收敛到上限附近，不会无界增长")
    void slidingWindowKeyTableStaysBounded() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(100, 60);
        int total = SlidingWindowRateLimiter.MAX_KEYS * 2;
        for (int i = 0; i < total; i++) {
            limiter.tryAcquire("/k" + i);
        }
        int tracked = limiter.trackedKeys();
        assertTrue(tracked <= SlidingWindowRateLimiter.MAX_KEYS,
                "键表应被淘汰收敛到上限内，实际 " + tracked);
        assertTrue(tracked > 0, "淘汰后仍应保留活跃键");
    }

    @Test
    @DisplayName("令牌桶同样在容量边界放行新键")
    void tokenBucketAcceptsNewKeyAtCapacityBoundary() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 10);
        for (int i = 0; i < TokenBucketRateLimiter.MAX_KEYS; i++) {
            assertTrue(limiter.tryAcquire("/p" + i), "填充阶段不应拒绝 /p" + i);
        }
        assertTrue(limiter.tryAcquire("/brand-new"),
                "令牌桶键表满后，新路径仍应按自己的令牌余额放行");
    }

    @Test
    @DisplayName("令牌桶键表也会收敛")
    void tokenBucketKeyTableStaysBounded() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 10);
        for (int i = 0; i < TokenBucketRateLimiter.MAX_KEYS * 2; i++) {
            limiter.tryAcquire("/k" + i);
        }
        assertTrue(limiter.trackedKeys() <= TokenBucketRateLimiter.MAX_KEYS);
    }

    // ---------- 淘汰语义：老键被淘汰后重新建状态，不会误判为超限 ----------

    @Test
    @DisplayName("被淘汰的键重新访问时应重新获得完整配额，而不是立即 429")
    void evictedKeyRegainsFullAllowance() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 60);
        assertTrue(limiter.tryAcquire("/victim"));
        assertTrue(limiter.tryAcquire("/victim"));

        // 用足够多的新键把这个键挤出去
        for (int i = 0; i < SlidingWindowRateLimiter.MAX_KEYS + 16; i++) {
            limiter.tryAcquire("/filler" + i);
        }

        // 无论是否被淘汰，都不能因为「表满」而拒绝
        assertTrue(limiter.tryAcquire("/victim"),
                "重新出现的键应重新计数，不能因键表状态而永久 429");
    }

    // ---------- 极端配置 ----------

    @Test
    @DisplayName("上限为 1 的键表在连续新键下仍不拒绝")
    void minimumCapacityNeverRejects() {
        BoundedKeyTable<String> table = new BoundedKeyTable<>(1);
        for (int i = 0; i < 100; i++) {
            final int index = i;
            assertEquals("v" + index, table.computeIfAbsent("k" + index, () -> "v" + index));
        }
        assertTrue(table.size() >= 1);
    }

    @Test
    @DisplayName("同一键重复 computeIfAbsent 只建一次状态")
    void sameKeyBuildsStateOnce() {
        BoundedKeyTable<int[]> table = new BoundedKeyTable<>(8);
        int[] first = table.computeIfAbsent("k", () -> new int[] { 1 });
        int[] second = table.computeIfAbsent("k", () -> new int[] { 2 });
        assertEquals(1, second[0], "同一键应复用已有状态");
        assertEquals(first, second);
        assertEquals(1, table.size());
    }

    @Test
    @DisplayName("无锁 GCRA 令牌桶高并发突发上限精确且单键快路径生效")
    void tokenBucketGcraExactBurstUnderConcurrency() throws Exception {
        int burst = 64;
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(0, burst);
        assertEquals(burst, runConcurrentAcquires(limiter, "__global__", 16, 200));
        assertEquals(burst, runConcurrentAcquires(limiter, "/api/orders", 16, 200));
        assertEquals(2, limiter.trackedKeys());
    }

    @Test
    @DisplayName("无锁 GCRA 令牌桶按速率平滑补充令牌")
    void tokenBucketGcraRefillsSmoothly() throws Exception {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(50, 2);
        assertTrue(limiter.tryAcquire("__global__"));
        assertTrue(limiter.tryAcquire("__global__"));
        assertFalse(limiter.tryAcquire("__global__"));
        Thread.sleep(60L);
        assertTrue(limiter.tryAcquire("__global__"), "等待 60ms 后应至少补充 1 个令牌");
    }

    @Test
    @DisplayName("无锁双槽 CAS 滑动窗口高并发上限精确")
    void slidingWindowExactLimitUnderConcurrency() throws Exception {
        int limit = 80;
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(limit, 60);
        assertEquals(limit, runConcurrentAcquires(limiter, "__global__", 16, 200));
        assertEquals(limit, runConcurrentAcquires(limiter, "/api/items", 16, 200));
        assertEquals(2, limiter.trackedKeys());
    }

    private static int runConcurrentAcquires(RateLimiter limiter, String key, int threads, int attemptsPerThread)
            throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < attemptsPerThread; i++) {
                            if (limiter.tryAcquire(key)) {
                                allowed.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            startGate.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        return allowed.get();
    }
}