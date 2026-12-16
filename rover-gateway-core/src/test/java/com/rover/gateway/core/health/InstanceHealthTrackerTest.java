package com.rover.gateway.core.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.model.ServiceInstance;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 验证 HealthCheckSettings 默认值与下限约束、InstanceHealthTracker 状态机阈值翻转及高并发线程安全。 */
class InstanceHealthTrackerTest {

    @Test
    void settingsDefaultsAndMinimumBounds() {
        HealthCheckSettings defaults = HealthCheckSettings.defaults();
        assertFalse(defaults.enabled(), "主动健康检查默认应关闭");
        assertEquals(HealthCheckSettings.Type.TCP, defaults.type());
        assertEquals("/health", defaults.httpPath());
        assertEquals(5_000L, defaults.intervalMillis());
        assertEquals(1_500, defaults.timeoutMillis());
        assertEquals(3, defaults.unhealthyThreshold());
        assertEquals(2, defaults.healthyThreshold());
        assertTrue(defaults.isExpectedStatus(200));
        assertTrue(defaults.isExpectedStatus(299));
        assertFalse(defaults.isExpectedStatus(199));
        assertFalse(defaults.isExpectedStatus(300));
        assertFalse(defaults.isExpectedStatus(503));

        HealthCheckSettings clamped = HealthCheckSettings.builder()
                .enabled(true)
                .type(HealthCheckSettings.Type.HTTP)
                .httpPath("ready")
                .intervalMillis(10L)
                .timeoutMillis(5)
                .expectedStatuses(Set.of(200, 204))
                .build();
        assertEquals("/ready", clamped.httpPath());
        assertEquals(100L, clamped.intervalMillis(), "intervalMillis 应钳制到最小值 100ms");
        assertEquals(50, clamped.timeoutMillis(), "timeoutMillis 应钳制到最小值 50ms");
        assertTrue(clamped.isExpectedStatus(204));
        assertFalse(clamped.isExpectedStatus(201));
    }

    @Test
    void transitionsStrictlyFollowUnhealthyAndHealthyThresholds() {
        AtomicLong now = new AtomicLong(1_000L);
        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .unhealthyThreshold(3)
                .healthyThreshold(2)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings, now::get);

        String target = "127.0.0.1:18080";
        // 未探测实例默认健康（fail-open），且 filterHealthy 零分配直接返回原列表
        assertTrue(tracker.isHealthy(target));
        assertFalse(tracker.hasUnhealthy());
        List<ServiceInstance> list = List.of(instance("127.0.0.1", 18080));
        assertSame(list, tracker.filterHealthy(list));

        // 2 次失败后插入 1 次成功，连续失败计数应清零，不翻转
        tracker.recordFailure(target);
        tracker.recordFailure(target);
        assertTrue(tracker.isHealthy(target), "未达 unhealthyThreshold=3 前应保持 HEALTHY");
        tracker.recordSuccess(target);
        assertEquals(0, tracker.snapshot().get(target).consecutiveFailures());
        assertTrue(tracker.isHealthy(target));

        // 连续 3 次失败后精确翻转为 UNHEALTHY
        now.set(2_000L);
        tracker.recordFailure(target);
        tracker.recordFailure(target);
        assertTrue(tracker.isHealthy(target));
        assertEquals(0, tracker.unhealthyCount());

        now.set(3_000L);
        tracker.recordFailure(target);
        assertFalse(tracker.isHealthy(target), "第 3 次连续失败必须标记为 UNHEALTHY");
        assertEquals(1, tracker.unhealthyCount());
        assertTrue(tracker.hasUnhealthy());
        assertEquals(InstanceHealthState.Status.UNHEALTHY, tracker.snapshot().get(target).status());
        assertEquals(3_000L, tracker.snapshot().get(target).lastProbeTimeMillis());

        // 恢复期间仅成功 1 次后又失败，连续成功计数应清零，保持 UNHEALTHY
        tracker.recordSuccess(target);
        assertFalse(tracker.isHealthy(target), "仅 1 次成功不应提前恢复");
        tracker.recordFailure(target);
        assertFalse(tracker.isHealthy(target));
        assertEquals(0, tracker.snapshot().get(target).consecutiveSuccesses());

        // 连续 2 次成功后精确恢复为 HEALTHY
        now.set(4_000L);
        tracker.recordSuccess(target);
        assertFalse(tracker.isHealthy(target));
        assertEquals(1, tracker.unhealthyCount());

        now.set(5_000L);
        tracker.recordSuccess(target);
        assertTrue(tracker.isHealthy(target), "连续 2 次成功后应恢复为 HEALTHY");
        assertEquals(0, tracker.unhealthyCount());
        assertFalse(tracker.hasUnhealthy());
        assertEquals(InstanceHealthState.Status.HEALTHY, tracker.snapshot().get(target).status());
        assertEquals(5_000L, tracker.snapshot().get(target).lastProbeTimeMillis());
    }

    @Test
    void concurrentUpdatesKeepUnhealthyCountConsistent() throws Exception {
        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .unhealthyThreshold(3)
                .healthyThreshold(2)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings);

        int threads = 8;
        int instances = 12;
        int iterations = 1_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final int workerId = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < iterations; i++) {
                        String hostPort = "10.0.0." + ((workerId + i) % instances) + ":8080";
                        if ((i + workerId) % 3 == 0) {
                            tracker.recordSuccess(hostPort);
                        } else {
                            tracker.recordFailure(hostPort);
                        }
                        tracker.isHealthy(hostPort);
                        if (i % 200 == 0) {
                            tracker.snapshot();
                        }
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        Map<String, InstanceHealthState.Snapshot> snap = tracker.snapshot();
        long actualUnhealthy = snap.values().stream().filter(s -> !s.isHealthy()).count();
        assertEquals(actualUnhealthy, tracker.unhealthyCount(),
                "并发读写结束后 unhealthyCount 必须与快照中的实际 UNHEALTHY 数量完全一致");
    }

    @Test
    void singleHotKeyRapidFlipFlopNeverDriftsUnhealthyCount() throws Exception {
        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .unhealthyThreshold(1)
                .healthyThreshold(1)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings);

        int threads = 8;
        int iterations = 5_000;
        String hotKey = "10.0.0.1:8080";
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final boolean failWorker = (t % 2 == 0);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < iterations; i++) {
                        if (failWorker) {
                            tracker.recordFailure(hotKey);
                        } else {
                            tracker.recordSuccess(hotKey);
                        }
                        assertTrue(tracker.unhealthyCount() >= 0, "unhealthyCount 读值不得为负");
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        // 全部并发结束后，恢复为 HEALTHY，验证计数精准归零无漂移
        tracker.recordSuccess(hotKey);
        assertTrue(tracker.isHealthy(hotKey));
        assertEquals(0, tracker.unhealthyCount());
        assertFalse(tracker.hasUnhealthy());
    }

    private static ServiceInstance instance(String host, int port) {
        ServiceInstance inst = new ServiceInstance();
        inst.setServiceName("demo");
        inst.setHost(host);
        inst.setPort(port);
        return inst;
    }
}
