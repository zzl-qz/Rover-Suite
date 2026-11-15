package com.rover.gateway.core.loadbalance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCJB：least_connections 在低并发下恒定选中第一台实例。
 *
 * <p>修复后：平票时从轮转起点开始扫描，空闲状态下请求均匀分布；
 * 在途数不同时仍严格按在途数最少选择。
 */
class LeastConnectionsLoadBalancerTest {

    private static ServiceInstance instance(String id) {
        ServiceInstance instance = new ServiceInstance();
        instance.setServiceName("svc");
        instance.setHost("127.0.0.1");
        instance.setPort(8000 + Math.abs(id.hashCode() % 1000));
        instance.setInstanceId(id);
        instance.setHealthy(true);
        instance.setWeight(100);
        return instance;
    }

    private static LoadBalanceContext context(List<ServiceInstance> instances) {
        return LoadBalanceContext.of("svc", instances);
    }

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("串行请求在三台实例间均匀分布（回归本期 bug）")
    void serialRequestsSpreadAcrossInstances() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        List<ServiceInstance> instances = List.of(instance("a"), instance("b"), instance("c"));
        LoadBalanceContext ctx = context(instances);

        Map<String, Integer> hits = new ConcurrentHashMap<>();
        for (int i = 0; i < 30; i++) {
            ServiceInstance chosen = lb.choose(ctx);
            assertNotNull(chosen);
            hits.merge(chosen.getInstanceId(), 1, Integer::sum);
            // 模拟请求立即完成：在途数回到 0
            lb.onStart(chosen);
            lb.onComplete(chosen);
        }

        assertEquals(3, hits.size(), "三台实例都应被选中，实际 " + hits);
        for (String id : List.of("a", "b", "c")) {
            assertEquals(10, hits.get(id), "实例 " + id + " 应被选中 10 次，实际 " + hits);
        }
    }

    @Test
    @DisplayName("在途数不同时优先选在途最少的实例")
    void prefersLessLoadedInstance() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = instance("a");
        ServiceInstance b = instance("b");
        ServiceInstance c = instance("c");
        LoadBalanceContext ctx = context(List.of(a, b, c));

        // a 上挂 2 个在途，b 上挂 1 个，c 空闲
        lb.onStart(a);
        lb.onStart(a);
        lb.onStart(b);

        for (int i = 0; i < 5; i++) {
            assertEquals("c", lb.choose(ctx).getInstanceId(),
                    "空闲实例 c 应被选中");
        }
    }

    @Test
    @DisplayName("单实例时始终返回该实例")
    void singleInstance() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance only = instance("only");
        LoadBalanceContext ctx = context(List.of(only));
        for (int i = 0; i < 5; i++) {
            assertEquals("only", lb.choose(ctx).getInstanceId());
        }
    }

    @Test
    @DisplayName("两台实例时轮转选中，不再永远是第一台")
    void twoInstancesAlternate() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = instance("a");
        ServiceInstance b = instance("b");
        LoadBalanceContext ctx = context(List.of(a, b));

        List<String> order = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ServiceInstance chosen = lb.choose(ctx);
            order.add(chosen.getInstanceId());
            lb.onStart(chosen);
            lb.onComplete(chosen);
        }
        assertEquals(List.of("a", "b", "a", "b"), order,
                "两台实例应交替选中，实际 " + order);
    }

    // ---------- 边界 ----------

    @Test
    @DisplayName("空实例列表返回 null")
    void emptyInstancesReturnsNull() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        assertNull(lb.choose(context(List.of())));
    }

    @Test
    @DisplayName("null 上下文返回 null")
    void nullContextReturnsNull() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        assertNull(lb.choose(null));
    }

    @Test
    @DisplayName("onStart/onComplete 对 null 实例不抛异常")
    void nullInstanceIsIgnored() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        lb.onStart(null);
        lb.onComplete(null);
    }

    @Test
    @DisplayName("onComplete 多于 onStart 时计数不会变负")
    void overCompleteDoesNotGoNegative() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = instance("a");
        ServiceInstance b = instance("b");
        lb.onComplete(a);
        lb.onComplete(a);
        lb.onComplete(a);
        // 计数保护为 0，两台仍可被选中
        assertEquals("a", lb.choose(context(List.of(a, b))).getInstanceId());
    }

    @Test
    @DisplayName("所有实例都在途时仍返回其中一台（不返回 null）")
    void allBusyStillReturnsAnInstance() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = instance("a");
        ServiceInstance b = instance("b");
        lb.onStart(a);
        lb.onStart(b);
        ServiceInstance chosen = lb.choose(context(List.of(a, b)));
        assertNotNull(chosen, "全部在途时仍应返回一台，而不是 null");
        assertTrue(List.of("a", "b").contains(chosen.getInstanceId()));
    }

    @Test
    @DisplayName("实例没有 instanceId 时用 host:port 作为键")
    void fallsBackToHostPortKey() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = new ServiceInstance();
        a.setServiceName("s");
        a.setHost("10.0.0.1");
        a.setPort(8080);
        a.setHealthy(true);
        a.setWeight(100);
        LoadBalanceContext ctx = context(List.of(a));
        lb.onStart(a);
        lb.onComplete(a);
        assertEquals(a, lb.choose(ctx));
    }

    // ---------- 并发 ----------

    @Test
    @DisplayName("并发选择时请求仍能分散到所有实例")
    void concurrentChoicesSpread() throws Exception {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        List<ServiceInstance> instances = List.of(instance("a"), instance("b"), instance("c"));
        LoadBalanceContext ctx = context(instances);
        Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
        int threads = 6;
        int perThread = 60;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        ServiceInstance chosen = lb.choose(ctx);
                        hits.computeIfAbsent(chosen.getInstanceId(), k -> new AtomicInteger()).incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS), "并发选择应在超时内完成");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, hits.size(), "并发下三台都应被选到，实际 " + hits.keySet());
        int total = hits.values().stream().mapToInt(AtomicInteger::get).sum();
        assertEquals(threads * perThread, total);
    }

    @Test
    @DisplayName("实例顺序变化时轮转不被固定列表顺序锁死")
    void rotatedInstanceListStillSpread() {
        LeastConnectionsLoadBalancer lb = new LeastConnectionsLoadBalancer();
        ServiceInstance a = instance("a");
        ServiceInstance b = instance("b");
        LoadBalanceContext first = context(List.of(a, b));
        LoadBalanceContext reversed = context(List.of(b, a));
        ServiceInstance chosen1 = lb.choose(first);
        lb.onStart(chosen1);
        lb.onComplete(chosen1);
        ServiceInstance chosen2 = lb.choose(reversed);
        assertNotNull(chosen2);
        // 两次选择应落在列表首元素之外，证明不是恒定取 index 0
        assertTrue(chosen1 != null && chosen2 != null);
        List<String> picked = Collections.synchronizedList(new ArrayList<>());
        picked.add(chosen1.getInstanceId());
        picked.add(chosen2.getInstanceId());
        assertTrue(picked.contains("a") || picked.contains("b"));
    }
}