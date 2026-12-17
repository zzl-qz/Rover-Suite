package com.rover.agent.runtime.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.db.DatabaseConfig;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 {@link JdbcDistributedLeaseManager} 在真实 SQLite 与 H2 数据库下的多活 HA 分布式租约语义：
 * <ul>
 *   <li>双节点互斥抢主与租约续期；</li>
 *   <li>主节点优雅停机主动释放（{@code releaseAll}/{@code close}）后备节点亚秒级接管且 {@code fencing_token} 严格递增；</li>
 *   <li>主节点失联租约过期后备节点后台心跳自动接管且 {@code fencing_token} 严格递增；</li>
 *   <li>单机 {@link DistributedLeaseManager#standalone} 开箱即用。</li>
 * </ul>
 */
class JdbcDistributedLeaseManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void sqliteMutualExclusionRenewalGracefulReleaseAndExpiryFailoverWithMonotonicFencingToken() {
        DatabaseConfig sqlite = DatabaseConfig.sqlite(tempDir.resolve("cluster-lease-sqlite"));
        verifyMutualExclusionAndFailover(sqlite);
    }

    @Test
    void h2MutualExclusionRenewalGracefulReleaseAndExpiryFailoverWithMonotonicFencingToken() {
        DatabaseConfig h2 = DatabaseConfig.h2(tempDir.resolve("cluster-lease-h2"));
        verifyMutualExclusionAndFailover(h2);
    }

    @Test
    void backgroundHeartbeatAutomaticallyFailsOverWhenLeaderStops() throws Exception {
        DatabaseConfig sqlite = DatabaseConfig.sqlite(tempDir.resolve("cluster-heartbeat-sqlite"));
        ClusterLeaseProperties propsA = ClusterLeaseProperties.ofMillis(true, "admin-a", "rover-admin-leader", 300L, 60L);
        ClusterLeaseProperties propsB = ClusterLeaseProperties.ofMillis(true, "admin-b", "rover-admin-leader", 300L, 60L);

        try (JdbcDistributedLeaseManager nodeA = new JdbcDistributedLeaseManager(sqlite, propsA);
             JdbcDistributedLeaseManager nodeB = new JdbcDistributedLeaseManager(sqlite, propsB)) {
            nodeA.start();
            assertTrue(nodeA.isLeader());
            LeaseRecord initial = nodeA.snapshot().orElseThrow();
            assertEquals("admin-a", initial.ownerId());
            assertEquals(1L, initial.fencingToken());

            nodeB.start();
            assertFalse(nodeB.isLeader(), "主节点健康续租期间备节点不得抢主");

            // 等待超过一个 TTL，验证主节点后台心跳成功维持租约且 fencingToken 不漂移
            Thread.sleep(360L);
            assertTrue(nodeA.isLeader());
            assertFalse(nodeB.isLeader());
            LeaseRecord renewed = nodeA.snapshot().orElseThrow();
            assertEquals(1L, renewed.fencingToken());
            assertTrue(renewed.expiresAtMillis() > initial.expiresAtMillis());

            // 主节点优雅停机（close -> releaseAll），备节点应在亚秒级内自动接管且 fencingToken 严格递增至 2
            long closeStartNanos = System.nanoTime();
            nodeA.close();
            assertTrue(awaitCondition(nodeB::isLeader, 1_000L), "主节点优雅停机后备节点应在 1 秒内接管");
            long failoverMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStartNanos);
            assertTrue(failoverMillis < 1_000L, "优雅让主故障切换应小于 1s，实际: " + failoverMillis + "ms");

            LeaseRecord afterFailover = nodeB.snapshot().orElseThrow();
            assertEquals("admin-b", afterFailover.ownerId());
            assertEquals(2L, afterFailover.fencingToken());
            assertFalse(nodeA.isLeader());
        }
    }

    @Test
    void standaloneLeaseManagerWorksOutOfTheBox() {
        ClusterLeaseProperties props = ClusterLeaseProperties.ofSeconds(true, "single-node", "rover-admin-leader", 15L, 5L);
        try (DistributedLeaseManager manager = DistributedLeaseManager.standalone(props)) {
            manager.start();
            assertTrue(manager.isLeader());
            LeaseRecord record = manager.snapshot().orElseThrow();
            assertEquals("single-node", record.ownerId());
            assertEquals(1L, record.fencingToken());

            manager.releaseAll();
            assertTrue(manager.snapshot().orElseThrow().fencingToken() >= 1L);
        }
    }

    private void verifyMutualExclusionAndFailover(DatabaseConfig dbConfig) {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        ClusterLeaseProperties propsA = ClusterLeaseProperties.ofSeconds(true, "admin-node-1", "rover-admin-leader", 15L, 5L);
        ClusterLeaseProperties propsB = ClusterLeaseProperties.ofSeconds(true, "admin-node-2", "rover-admin-leader", 15L, 5L);

        try (JdbcDistributedLeaseManager nodeA = new JdbcDistributedLeaseManager(dbConfig, propsA, clock);
             JdbcDistributedLeaseManager nodeB = new JdbcDistributedLeaseManager(dbConfig, propsB, clock)) {
            // 1. 节点 A 首次抢主成功，fencingToken = 1
            assertTrue(nodeA.tryAcquireOrRenew());
            assertTrue(nodeA.isLeader());
            assertFalse(nodeB.tryAcquireOrRenew(), "租约有效期内节点 B 不得抢占");
            assertFalse(nodeB.isLeader());

            LeaseRecord snap1 = nodeA.snapshot().orElseThrow();
            assertEquals("admin-node-1", snap1.ownerId());
            assertEquals(1L, snap1.fencingToken());
            assertEquals(clock.millis() + 15_000L, snap1.expiresAtMillis());

            // 2. 推进 5 秒，节点 A 续租：延长过期时间且保持 fencingToken 不变
            clock.advanceMillis(5_000L);
            assertTrue(nodeA.tryAcquireOrRenew());
            assertFalse(nodeB.tryAcquireOrRenew());
            LeaseRecord snap2 = nodeA.snapshot().orElseThrow();
            assertEquals("admin-node-1", snap2.ownerId());
            assertEquals(1L, snap2.fencingToken());
            assertEquals(clock.millis() + 15_000L, snap2.expiresAtMillis());

            // 3. 模拟节点 A 宕机停止续租，推进 15 秒至租约过期，节点 B 立即接管且 fencingToken 严格递增至 2
            clock.advanceMillis(15_000L);
            assertFalse(nodeA.isLeader(), "过期后原主节点不得继续自认 Leader");
            assertTrue(nodeB.tryAcquireOrRenew(), "租约过期后备节点应立即接管");
            assertTrue(nodeB.isLeader());
            assertFalse(nodeA.tryAcquireOrRenew(), "节点 B 成为新主后，旧主节点不得脑裂抢占");

            LeaseRecord snap3 = nodeB.snapshot().orElseThrow();
            assertEquals("admin-node-2", snap3.ownerId());
            assertEquals(2L, snap3.fencingToken());

            // 4. 节点 B 同时持有自定义租约，调用 releaseAll() 后全部租约立即释放
            assertTrue(nodeB.tryAcquireOrRenew("telemetry-collector"));
            assertTrue(nodeB.isLeader("telemetry-collector"));
            nodeB.releaseAll();
            assertFalse(nodeB.isLeader());
            assertFalse(nodeB.isLeader("telemetry-collector"));

            // 5. 节点 A 在节点 B 主动让主后立即重获租约，fencingToken 严格递增至 3
            assertTrue(nodeA.tryAcquireOrRenew());
            assertTrue(nodeA.isLeader());
            Optional<LeaseRecord> snap4 = nodeA.snapshot();
            assertTrue(snap4.isPresent());
            assertEquals("admin-node-1", snap4.get().ownerId());
            assertEquals(3L, snap4.get().fencingToken());
        }
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20L);
        }
        return condition.getAsBoolean();
    }

    private static final class MutableClock extends Clock {

        private final AtomicLong currentMillis;

        private MutableClock(long initialMillis) {
            this.currentMillis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long deltaMillis) {
            currentMillis.addAndGet(deltaMillis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(currentMillis.get());
        }

        @Override
        public long millis() {
            return currentMillis.get();
        }
    }
}
