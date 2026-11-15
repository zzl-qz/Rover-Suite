package com.rover.gateway.core.loadbalance;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.common.spi.loadbalance.BuiltinLoadBalanceStrategy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Author: Daylight
 * Created: 2026-08-07 11:05:00
 * Description: 最少连接负载均衡，按网关视角在途请求数（依赖 onStart/onComplete 计数）选实例
 */
public class LeastConnectionsLoadBalancer implements LoadBalancer {

    private final Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    /** 平票时的起始扫描位置，保证空闲实例被均匀选中。 */
    private final AtomicInteger cursor = new AtomicInteger();

    @Override
    public String name() {
        return BuiltinLoadBalanceStrategy.LEAST_CONNECTIONS.configName();
    }

    @Override
    public ServiceInstance choose(LoadBalanceContext context) {
        if (context == null || !context.hasInstances()) {
            return null;
        }
        List<ServiceInstance> instances = context.getInstances();
        // 起始扫描位置随选择轮转：请求不重叠时所有实例的在途数都是 0，
        // 严格「取最小」会让列表第一台恒定胜出，least_connections 退化成固定单实例。
        // 从轮转起点开始扫描，平票时先遇到的先赢，从而在空闲时均匀分布。
        int size = instances.size();
        int start = Math.floorMod(cursor.getAndIncrement(), size);
        ServiceInstance best = null;
        int bestCount = Integer.MAX_VALUE;
        for (int offset = 0; offset < size; offset++) {
            ServiceInstance instance = instances.get((start + offset) % size);
            AtomicInteger counter = inFlight.get(instanceKey(instance));
            int count = counter == null ? 0 : counter.get();
            if (count < bestCount) {
                bestCount = count;
                best = instance;
                if (count == 0) {
                    // 已经是最小可能值，提前结束，保留轮转带来的均匀性。
                    break;
                }
            }
        }
        return best;
    }

    @Override
    public void onStart(ServiceInstance instance) {
        if (instance == null) {
            return;
        }
        inFlight.computeIfAbsent(instanceKey(instance), ignored -> new AtomicInteger()).incrementAndGet();
    }

    @Override
    public void onComplete(ServiceInstance instance) {
        if (instance == null) {
            return;
        }
        AtomicInteger counter = inFlight.get(instanceKey(instance));
        if (counter != null) {
            int remaining = counter.updateAndGet(v -> Math.max(0, v - 1));
            if (remaining == 0) {
                inFlight.remove(instanceKey(instance), counter);
            }
        }
    }

    private static String instanceKey(ServiceInstance instance) {
        if (instance.getInstanceId() != null && !instance.getInstanceId().isBlank()) {
            return instance.getInstanceId();
        }
        return instance.getHost() + ":" + instance.getPort();
    }
}
