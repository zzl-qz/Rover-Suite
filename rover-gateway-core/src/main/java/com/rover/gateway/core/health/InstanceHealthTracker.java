package com.rover.gateway.core.health;

import com.rover.common.model.ServiceInstance;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 上游实例主动健康状态追踪器（按 {@code host:port} 聚合）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>热路径无锁、零分配：所有实例健康时仅读 {@code unhealthyCount == 0} 即快速放行；</li>
 *   <li>未知/未探测实例默认健康（fail-open），仅当连续失败达到 {@code unhealthyThreshold} 后才摘除；</li>
 *   <li>状态翻转（{@code HEALTHY <-> UNHEALTHY}）精确记日志并维护全局不健康计数。</li>
 * </ul>
 */
@Slf4j
public final class InstanceHealthTracker {

    private static final int MAX_TRACKED_INSTANCES = 8_192;

    private final HealthCheckSettings settings;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, InstanceHealthState> states = new ConcurrentHashMap<>();
    private final AtomicInteger unhealthyCount = new AtomicInteger();

    public InstanceHealthTracker() {
        this(HealthCheckSettings.defaults(), System::currentTimeMillis);
    }

    public InstanceHealthTracker(HealthCheckSettings settings) {
        this(settings, System::currentTimeMillis);
    }

    public InstanceHealthTracker(HealthCheckSettings settings, LongSupplier clock) {
        this.settings = settings == null ? HealthCheckSettings.defaults() : settings;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * 热路径无锁、零分配判断实例是否健康。
     * 未被探测或未知实例默认返回 {@code true}（fail-open），直到连续失败达到阈值。
     */
    public boolean isHealthy(String hostPort) {
        if (unhealthyCount.get() == 0 || hostPort == null || hostPort.isBlank()) {
            return true;
        }
        InstanceHealthState state = states.get(hostPort);
        return state == null || state.isHealthy();
    }

    /** 便捷重载：全健康时甚至不拼接 {@code host:port} 字符串，彻底零分配。 */
    public boolean isHealthy(ServiceInstance instance) {
        if (instance == null) {
            return false;
        }
        if (unhealthyCount.get() == 0) {
            return true;
        }
        return isHealthy(hostPortOf(instance));
    }

    /** 当前是否存在至少一个被标记为 UNHEALTHY 的实例（瞬态 -1 亦保守走 states 查询）。 */
    public boolean hasUnhealthy() {
        return unhealthyCount.get() != 0;
    }

    /** 当前处于 UNHEALTHY 状态的实例数量。 */
    public int unhealthyCount() {
        return Math.max(0, unhealthyCount.get());
    }

    /**
     * 过滤掉已知 UNHEALTHY 的实例；全健康时直接原样返回输入列表，零分配。
     */
    public List<ServiceInstance> filterHealthy(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty() || unhealthyCount.get() == 0) {
            return instances;
        }
        List<ServiceInstance> healthy = new ArrayList<>(instances.size());
        for (ServiceInstance instance : instances) {
            if (instance != null && isHealthy(hostPortOf(instance))) {
                healthy.add(instance);
            }
        }
        return healthy;
    }

    /** 记录一次探活成功；连续成功达到阈值后从 UNHEALTHY 恢复为 HEALTHY。 */
    public void recordSuccess(String hostPort) {
        if (hostPort == null || hostPort.isBlank()) {
            return;
        }
        InstanceHealthState state = getOrCreateState(hostPort);
        if (state == null) {
            return;
        }
        if (state.recordSuccess(settings.healthyThreshold(), clock.getAsLong())) {
            // 与 HEALTHY -> UNHEALTHY 的 incrementAndGet 严格 1:1 成对，直接 -1 保证并发交换律不漂移。
            int remaining = Math.max(0, unhealthyCount.decrementAndGet());
            log.info("上游实例主动健康检查恢复为 HEALTHY: hostPort={}, healthyThreshold={}, remainingUnhealthy={}",
                    hostPort, settings.healthyThreshold(), remaining);
        }
    }

    /** 记录一次探活失败；连续失败达到阈值后从 HEALTHY 翻转为 UNHEALTHY。 */
    public void recordFailure(String hostPort) {
        if (hostPort == null || hostPort.isBlank()) {
            return;
        }
        InstanceHealthState state = getOrCreateState(hostPort);
        if (state == null) {
            return;
        }
        if (state.recordFailure(settings.unhealthyThreshold(), clock.getAsLong())) {
            int total = unhealthyCount.incrementAndGet();
            log.warn("上游实例主动健康检查标记为 UNHEALTHY: hostPort={}, unhealthyThreshold={}, totalUnhealthy={}",
                    hostPort, settings.unhealthyThreshold(), total);
        }
    }

    /** 返回当前所有已追踪实例的只读诊断快照。 */
    public Map<String, InstanceHealthState.Snapshot> snapshot() {
        Map<String, InstanceHealthState.Snapshot> copy = new LinkedHashMap<>(states.size());
        for (Map.Entry<String, InstanceHealthState> entry : states.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().snapshot());
        }
        return Collections.unmodifiableMap(copy);
    }

    public HealthCheckSettings getSettings() {
        return settings;
    }

    private InstanceHealthState getOrCreateState(String hostPort) {
        InstanceHealthState existing = states.get(hostPort);
        if (existing != null) {
            return existing;
        }
        if (states.size() >= MAX_TRACKED_INSTANCES) {
            return null;
        }
        return states.computeIfAbsent(hostPort, ignored -> new InstanceHealthState());
    }

    private static String hostPortOf(ServiceInstance instance) {
        return instance.getHost() + ":" + instance.getPort();
    }
}
