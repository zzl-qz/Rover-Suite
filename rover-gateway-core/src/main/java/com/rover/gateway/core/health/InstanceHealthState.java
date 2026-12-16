package com.rover.gateway.core.health;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 单个上游实例（按 {@code host:port} 唯一标识）的无锁健康状态机。
 *
 * <p>读路径仅做一次 {@code volatile} 引用读取，零锁、零分配；写路径通过 CAS 原子推进
 * {@code HEALTHY <-> UNHEALTHY} 状态与连续成功/失败计数，确保状态翻转事件只触发一次。
 */
public final class InstanceHealthState {

    /** 实例健康状态枚举。 */
    public enum Status {
        HEALTHY,
        UNHEALTHY
    }

    /** 实例健康状态只读快照，供诊断输出与状态机 CAS 复用。 */
    public record Snapshot(
            Status status,
            int consecutiveFailures,
            int consecutiveSuccesses,
            long lastProbeTimeMillis) {

        public boolean isHealthy() {
            return status == Status.HEALTHY;
        }
    }

    private final AtomicReference<Snapshot> current =
            new AtomicReference<>(new Snapshot(Status.HEALTHY, 0, 0, 0L));

    /** 热路径无锁、零分配读取。 */
    public boolean isHealthy() {
        return current.get().isHealthy();
    }

    /** 返回当前不可变快照。 */
    public Snapshot snapshot() {
        return current.get();
    }

    /**
     * 记录一次探活失败；连续失败达到 {@code unhealthyThreshold} 时从 HEALTHY 翻转为 UNHEALTHY。
     *
     * @return 仅当本次调用触发了 {@code HEALTHY -> UNHEALTHY} 翻转时返回 {@code true}
     */
    boolean recordFailure(int unhealthyThreshold, long nowMillis) {
        int threshold = Math.max(1, unhealthyThreshold);
        while (true) {
            Snapshot prev = current.get();
            int failures = prev.consecutiveFailures() + 1;
            Status nextStatus = prev.status();
            boolean flippedToUnhealthy = false;
            if (prev.status() == Status.HEALTHY && failures >= threshold) {
                nextStatus = Status.UNHEALTHY;
                flippedToUnhealthy = true;
            }
            Snapshot next = new Snapshot(nextStatus, failures, 0, nowMillis);
            if (current.compareAndSet(prev, next)) {
                return flippedToUnhealthy;
            }
        }
    }

    /**
     * 记录一次探活成功；处于 UNHEALTHY 且连续成功达到 {@code healthyThreshold} 时恢复为 HEALTHY。
     *
     * @return 仅当本次调用触发了 {@code UNHEALTHY -> HEALTHY} 恢复时返回 {@code true}
     */
    boolean recordSuccess(int healthyThreshold, long nowMillis) {
        int threshold = Math.max(1, healthyThreshold);
        while (true) {
            Snapshot prev = current.get();
            int successes = prev.consecutiveSuccesses() + 1;
            Status nextStatus = prev.status();
            boolean flippedToHealthy = false;
            if (prev.status() == Status.UNHEALTHY && successes >= threshold) {
                nextStatus = Status.HEALTHY;
                flippedToHealthy = true;
            }
            Snapshot next = new Snapshot(nextStatus, 0, successes, nowMillis);
            if (current.compareAndSet(prev, next)) {
                return flippedToHealthy;
            }
        }
    }
}
