package com.rover.agent.runtime.cluster;

import com.rover.common.util.Checks;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Admin 控制面高可用分布式租约管理器接口。
 *
 * <p>用于多活 Admin 集群中的单主调度守卫（如定时巡检、Ops Agent 后台执行器与遥测采集），
 * 通过数据库原子抢占、单调递增 {@code fencingToken} 与后台心跳续租保障任意时刻至多一个有效 Leader。
 */
public interface DistributedLeaseManager extends AutoCloseable {

    /** 当前节点唯一标识。 */
    String nodeId();

    /** 默认主租约名称。 */
    String defaultLeaseName();

    /** 当前租约配置。 */
    ClusterLeaseProperties properties();

    /** 尝试原子抢占或续租指定租约；抢占或续租成功返回 {@code true}。 */
    boolean tryAcquireOrRenew(String leaseName);

    /** 尝试抢占或续租默认主租约。 */
    default boolean tryAcquireOrRenew() {
        return tryAcquireOrRenew(defaultLeaseName());
    }

    /** 判断当前节点是否为指定租约的有效 Leader。 */
    boolean isLeader(String leaseName);

    /** 判断当前节点是否为默认主租约的有效 Leader。 */
    default boolean isLeader() {
        return isLeader(defaultLeaseName());
    }

    /** 查询指定租约的最新快照记录；尚无记录时返回 {@link Optional#empty()}。 */
    Optional<LeaseRecord> snapshot(String leaseName);

    /** 查询默认主租约的最新快照记录。 */
    default Optional<LeaseRecord> snapshot() {
        return snapshot(defaultLeaseName());
    }

    /** 主动释放当前节点持有的指定租约。 */
    boolean release(String leaseName);

    /** 优雅停机时主动释放当前节点持有的全部租约，将故障切换时间缩短至亚秒级。 */
    void releaseAll();

    /** 启动后台心跳续租调度（幂等）。 */
    void start();

    /** 停止后台心跳并主动释放全部租约（幂等）。 */
    @Override
    void close();

    /**
     * 单机/内存模式开箱即用实现：无需数据库，当前进程即为唯一有效 Leader。
     */
    static DistributedLeaseManager standalone(ClusterLeaseProperties properties) {
        return standalone(properties, Clock.systemUTC());
    }

    static DistributedLeaseManager standalone(ClusterLeaseProperties properties, Clock clock) {
        return new StandaloneLeaseManager(properties, clock);
    }

    final class StandaloneLeaseManager implements DistributedLeaseManager {

        private final ClusterLeaseProperties properties;
        private final Clock clock;
        private final ConcurrentHashMap<String, LeaseRecord> leases = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private StandaloneLeaseManager(ClusterLeaseProperties properties, Clock clock) {
            this.properties = Checks.isNotNull(
                    properties, () -> new IllegalArgumentException("ClusterLeaseProperties 不能为空"));
            this.clock = clock == null ? Clock.systemUTC() : clock;
        }

        @Override
        public String nodeId() {
            return properties.nodeId();
        }

        @Override
        public String defaultLeaseName() {
            return properties.defaultLeaseName();
        }

        @Override
        public ClusterLeaseProperties properties() {
            return properties;
        }

        @Override
        public boolean tryAcquireOrRenew(String leaseName) {
            String normalized = Checks.isNotBlank(leaseName, () -> new IllegalArgumentException("leaseName 不能为空"));
            if (closed.get()) {
                return false;
            }
            long now = clock.millis();
            long expiresAt = Math.addExact(now, properties.leaseTtlMillis());
            leases.compute(normalized, (key, existing) -> {
                long token = (existing == null || existing.isExpiredAt(now))
                        ? (existing == null ? 1L : existing.fencingToken() + 1L)
                        : existing.fencingToken();
                return new LeaseRecord(key, nodeId(), token, expiresAt, now);
            });
            return true;
        }

        @Override
        public boolean isLeader(String leaseName) {
            if (closed.get() || leaseName == null || leaseName.isBlank()) {
                return false;
            }
            String normalized = leaseName.strip();
            LeaseRecord record = leases.get(normalized);
            if (record == null && normalized.equals(defaultLeaseName())) {
                tryAcquireOrRenew(normalized);
                record = leases.get(normalized);
            }
            if (record == null) {
                return false;
            }
            if (record.isExpiredAt(clock.millis()) && normalized.equals(defaultLeaseName())) {
                tryAcquireOrRenew(normalized);
                record = leases.get(normalized);
            }
            return record != null && record.isOwnedBy(nodeId(), clock.millis());
        }

        @Override
        public Optional<LeaseRecord> snapshot(String leaseName) {
            if (leaseName == null || leaseName.isBlank()) {
                return Optional.empty();
            }
            String normalized = leaseName.strip();
            if (!closed.get() && normalized.equals(defaultLeaseName())) {
                LeaseRecord existing = leases.get(normalized);
                if (existing == null || existing.isExpiredAt(clock.millis())) {
                    tryAcquireOrRenew(normalized);
                }
            }
            return Optional.ofNullable(leases.get(normalized));
        }

        @Override
        public boolean release(String leaseName) {
            if (leaseName == null || leaseName.isBlank()) {
                return false;
            }
            String normalized = leaseName.strip();
            long now = clock.millis();
            LeaseRecord updated = leases.computeIfPresent(normalized, (key, existing) ->
                    new LeaseRecord(key, existing.ownerId(), existing.fencingToken(), 0L, now));
            return updated != null;
        }

        @Override
        public void releaseAll() {
            long now = clock.millis();
            leases.replaceAll((key, existing) ->
                    new LeaseRecord(key, existing.ownerId(), existing.fencingToken(), 0L, now));
        }

        @Override
        public void start() {
            if (!closed.get()) {
                tryAcquireOrRenew(defaultLeaseName());
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                releaseAll();
            }
        }
    }
}
