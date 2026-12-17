package com.rover.gateway.core.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 验证 GatewayRuntime 分片并发闸门在极限并发与跨线程获取/释放场景下的精确上限与归零收敛。 */
class GatewayRuntimePermitGateTest {

    @Test
    void enforcesExactUpperBoundForSmallAndLargeLimitsUnderHighConcurrency() throws Exception {
        for (int maxPermits : new int[] { 1, 8, 16, 64 }) {
            GatewayRuntime.StripedPermitGate gate = new GatewayRuntime.StripedPermitGate(maxPermits);
            int threads = 16;
            int iterations = 3_000;
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger active = new AtomicInteger();
            AtomicInteger maxObserved = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                for (int t = 0; t < threads; t++) {
                    pool.submit(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < iterations; i++) {
                                if (gate.tryAcquire()) {
                                    int current = active.incrementAndGet();
                                    maxObserved.accumulateAndGet(current, Math::max);
                                    Thread.yield();
                                    active.decrementAndGet();
                                    gate.release();
                                }
                            }
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                start.countDown();
            } finally {
                pool.shutdown();
            }
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
            assertTrue(maxObserved.get() <= maxPermits,
                    "并发峰值 " + maxObserved.get() + " 不得超过上限 " + maxPermits);
            assertEquals(0, gate.used(), "全部释放后 inflightUsed 必须归零");

            // 满额占满后必须精确拒绝第 maxPermits + 1 个请求
            for (int i = 0; i < maxPermits; i++) {
                assertTrue(gate.tryAcquire(), "第 " + (i + 1) + " 个许可应成功");
            }
            assertEquals(maxPermits, gate.used());
            assertFalse(gate.tryAcquire(), "达到上限后必须拒绝");
            for (int i = 0; i < maxPermits; i++) {
                gate.release();
            }
            assertEquals(0, gate.used());
        }
    }

    @Test
    void crossThreadAcquireAndReleaseRebalancesAndNeverExceedsLimit() throws Exception {
        int maxPermits = 32;
        GatewayRuntime.StripedPermitGate gate = new GatewayRuntime.StripedPermitGate(maxPermits);
        int producers = 4;
        int consumers = 4;
        int totalPerProducer = 2_000;
        BlockingQueue<Integer> handoff = new LinkedBlockingQueue<>();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxObserved = new AtomicInteger();
        AtomicInteger produced = new AtomicInteger();
        AtomicBoolean doneProducing = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(producers + consumers);
        try {
            CountDownLatch producersDone = new CountDownLatch(producers);
            for (int p = 0; p < producers; p++) {
                pool.submit(() -> {
                    try {
                        int count = 0;
                        while (count < totalPerProducer) {
                            if (gate.tryAcquire()) {
                                int current = active.incrementAndGet();
                                maxObserved.accumulateAndGet(current, Math::max);
                                produced.incrementAndGet();
                                handoff.offer(1);
                                count++;
                            } else {
                                Thread.yield();
                            }
                        }
                    } finally {
                        producersDone.countDown();
                    }
                });
            }
            for (int c = 0; c < consumers; c++) {
                pool.submit(() -> {
                    try {
                        while (!doneProducing.get() || !handoff.isEmpty()) {
                            Integer item = handoff.poll(5, TimeUnit.MILLISECONDS);
                            if (item != null) {
                                active.decrementAndGet();
                                gate.release();
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(producersDone.await(15, TimeUnit.SECONDS));
            doneProducing.set(true);
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        assertEquals(producers * totalPerProducer, produced.get());
        assertTrue(maxObserved.get() <= maxPermits,
                "跨线程场景峰值 " + maxObserved.get() + " 不得超过上限 " + maxPermits);
        assertEquals(0, gate.used());
    }
}
