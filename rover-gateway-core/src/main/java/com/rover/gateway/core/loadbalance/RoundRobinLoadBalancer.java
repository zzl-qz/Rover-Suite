package com.rover.gateway.core.loadbalance;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.BuiltinLoadBalanceStrategy;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Author: Daylight
 * Created: 2026-08-07 16:40:00
 * Description: 轮询负载均衡，默认策略，按集群键独立分片计数（避免高并发多核缓存行乒乓）
 */
public class RoundRobinLoadBalancer implements LoadBalancer {

    private static final int MAX_COUNTER_KEYS = 4096;
    private static final String DEFAULT_CLUSTER_KEY = "default";
    private static final int MIN_STRIPES = 8;
    private static final int MAX_STRIPES = 32;
    /** 每分片占 16 个 long（128B），同时覆盖 x86-64（64B）与 ARM64（128B）缓存行，杜绝伪共享。 */
    private static final int STRIDE_SHIFT = 4;
    private static final int LONGS_PER_STRIPE = 1 << STRIDE_SHIFT;
    private static final int STRIPE_COUNT = resolveStripeCount();
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final VarHandle LONG_ARRAY_HANDLE = MethodHandles.arrayElementVarHandle(long[].class);

    private final Map<String, StripedCounter> counters = new ConcurrentHashMap<>();
    /** 键满了共用，别 clear 把已有计数清零。 */
    private final StripedCounter overflowCounter = new StripedCounter();
    /** 最近访问的单集群快路径缓存，减少热点单路由重复哈希查表。 */
    private volatile CachedCounter lastCounter;

    @Override
    public String name() {
        return BuiltinLoadBalanceStrategy.ROUND_ROBIN.configName();
    }

    @Override
    public ServiceInstance choose(LoadBalanceContext context) {
        if (context == null || !context.hasInstances()) {
            return null;
        }
        List<ServiceInstance> instances = context.getInstances();
        int size = instances.size();
        if (size == 1) {
            return instances.get(0);
        }
        String key = context.getClusterKey() == null ? DEFAULT_CLUSTER_KEY : context.getClusterKey();
        StripedCounter counter = resolveCounter(key);
        int index = (int) Math.floorMod(counter.next(), size);
        return instances.get(index);
    }

    private StripedCounter resolveCounter(String key) {
        CachedCounter cached = lastCounter;
        if (cached != null && cached.key.equals(key)) {
            return cached.counter;
        }
        StripedCounter counter = counters.get(key);
        if (counter == null) {
            counter = counters.size() >= MAX_COUNTER_KEYS
                    ? overflowCounter
                    : counters.computeIfAbsent(key, ignored -> new StripedCounter());
        }
        lastCounter = new CachedCounter(key, counter);
        return counter;
    }

    private static int resolveStripeCount() {
        int target = Math.max(MIN_STRIPES, Runtime.getRuntime().availableProcessors() * 2);
        int powerOfTwo = Integer.highestOneBit(target - 1) << 1;
        return Math.min(MAX_STRIPES, Math.max(MIN_STRIPES, powerOfTwo));
    }

    private record CachedCounter(String key, StripedCounter counter) {
    }

    private static final class StripedCounter {
        private final long[] slots;

        StripedCounter() {
            this.slots = new long[STRIPE_COUNT * LONGS_PER_STRIPE];
            // 各分片错位初始化，保证多 EventLoop 首笔请求也能均匀分散到不同实例。
            for (int s = 0; s < STRIPE_COUNT; s++) {
                slots[s << STRIDE_SHIFT] = s;
            }
        }

        @SuppressWarnings("deprecation")
        long next() {
            int stripe = (int) (Thread.currentThread().getId() & STRIPE_MASK);
            return (long) LONG_ARRAY_HANDLE.getAndAdd(slots, stripe << STRIDE_SHIFT, 1L);
        }
    }
}
