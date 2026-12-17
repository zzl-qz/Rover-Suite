package com.rover.agent.runtime.cluster;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlSchemaHelper;
import com.rover.common.util.Checks;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基于标准 ANSI SQL 的多数据库分布式租约管理器（100% 兼容 SQLite / MySQL / PostgreSQL / H2）。
 *
 * <p>核心并发与防脑裂保证：
 * <ul>
 *   <li>表结构 {@code rover_cluster_leases (lease_name PRIMARY KEY, owner_id, fencing_token,
 *       expires_at_millis, updated_at_millis)} 仅使用四种数据库完全通用的标准列类型；</li>
 *   <li>通过单条原子条件 {@code UPDATE} 与主键唯一约束 {@code INSERT} 实现互斥抢占与续租，
 *       且 {@code fencing_token} 的 {@code CASE} 表达式写在 {@code owner_id} 赋值之前，
 *       兼容 MySQL 从左到右求值与 PostgreSQL/SQLite/H2 的标准快照求值语义；</li>
 *   <li>释放租约时保留记录并将 {@code expires_at_millis} 置 0，确保后续接管节点的 {@code fencing_token}
 *       在优雅让主与宕机超时两种路径下均严格单调递增。</li>
 * </ul>
 */
public final class JdbcDistributedLeaseManager implements DistributedLeaseManager {

    private static final Logger log = LoggerFactory.getLogger(JdbcDistributedLeaseManager.class);

    public static final String TABLE_NAME = "rover_cluster_leases";
    private static final int MAX_BUSY_RETRIES = 4;
    private static final long BUSY_RETRY_SLEEP_MILLIS = 15L;

    private static final String DDL_CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                    + "lease_name VARCHAR(128) PRIMARY KEY, "
                    + "owner_id VARCHAR(128) NOT NULL, "
                    + "fencing_token BIGINT NOT NULL, "
                    + "expires_at_millis BIGINT NOT NULL, "
                    + "updated_at_millis BIGINT NOT NULL)";

    private static final String SQL_ACQUIRE_OR_RENEW =
            "UPDATE " + TABLE_NAME
                    + " SET fencing_token = CASE"
                    + " WHEN owner_id = ? AND expires_at_millis > ? THEN fencing_token"
                    + " ELSE fencing_token + 1 END,"
                    + " owner_id = ?,"
                    + " expires_at_millis = ?,"
                    + " updated_at_millis = ?"
                    + " WHERE lease_name = ?"
                    + " AND (owner_id = ? OR expires_at_millis <= ?)";

    private static final String SQL_INSERT_LEASE =
            "INSERT INTO " + TABLE_NAME
                    + " (lease_name, owner_id, fencing_token, expires_at_millis, updated_at_millis)"
                    + " VALUES (?, ?, 1, ?, ?)";

    private static final String SQL_SELECT_LEASE =
            "SELECT lease_name, owner_id, fencing_token, expires_at_millis, updated_at_millis"
                    + " FROM " + TABLE_NAME
                    + " WHERE lease_name = ?";

    private static final String SQL_RELEASE_ONE =
            "UPDATE " + TABLE_NAME
                    + " SET expires_at_millis = 0, updated_at_millis = ?"
                    + " WHERE lease_name = ? AND owner_id = ?";

    private static final String SQL_RELEASE_ALL =
            "UPDATE " + TABLE_NAME
                    + " SET expires_at_millis = 0, updated_at_millis = ?"
                    + " WHERE owner_id = ? AND expires_at_millis > 0";

    @FunctionalInterface
    private interface ConnectionProvider {
        Connection getConnection() throws SQLException;
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T execute(Connection connection) throws SQLException;
    }

    private final ConnectionProvider connectionProvider;
    private final RoverDataSource ownedDataSource;
    private final ClusterLeaseProperties properties;
    private final Clock clock;

    private final Set<String> trackedLeases = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<ScheduledExecutorService> schedulerRef = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> heartbeatTaskRef = new AtomicReference<>();

    /** 基于 {@link DatabaseConfig} 打开独立池化数据源（关闭本管理器时自动关闭连接池）。 */
    public JdbcDistributedLeaseManager(DatabaseConfig databaseConfig, ClusterLeaseProperties properties) {
        this(databaseConfig, properties, Clock.systemUTC());
    }

    public JdbcDistributedLeaseManager(DatabaseConfig databaseConfig, ClusterLeaseProperties properties, Clock clock) {
        this(
                RoverDataSource.open(
                        Checks.isNotNull(databaseConfig, () -> new IllegalArgumentException("DatabaseConfig 不能为空"))),
                properties,
                clock);
    }

    private JdbcDistributedLeaseManager(
            RoverDataSource ownedDataSource,
            ClusterLeaseProperties properties,
            Clock clock) {
        this(ownedDataSource::getConnection, ownedDataSource, properties, clock);
    }

    /** 复用外部 {@link DataSource}（关闭本管理器时不会关闭外部数据源）。 */
    public JdbcDistributedLeaseManager(DataSource dataSource, ClusterLeaseProperties properties) {
        this(dataSource, properties, Clock.systemUTC());
    }

    public JdbcDistributedLeaseManager(DataSource dataSource, ClusterLeaseProperties properties, Clock clock) {
        this(
                Checks.isNotNull(dataSource, () -> new IllegalArgumentException("DataSource 不能为空"))::getConnection,
                null,
                properties,
                clock);
    }

    private JdbcDistributedLeaseManager(
            ConnectionProvider connectionProvider,
            RoverDataSource ownedDataSource,
            ClusterLeaseProperties properties,
            Clock clock) {
        this.connectionProvider = connectionProvider;
        this.ownedDataSource = ownedDataSource;
        this.properties = Checks.isNotNull(
                properties, () -> new IllegalArgumentException("ClusterLeaseProperties 不能为空"));
        this.clock = clock == null ? Clock.systemUTC() : clock;
        ensureSchema();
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
        try {
            boolean acquired = executeWithBusyRetry(connection ->
                    acquireOrRenewInConnection(connection, normalized, now, expiresAt));
            if (acquired) {
                trackedLeases.add(normalized);
            }
            return acquired;
        } catch (SQLException ex) {
            log.warn("尝试抢占/续租分布式租约失败: leaseName={}, nodeId={}, reason={}",
                    normalized, nodeId(), ex.getMessage());
            return false;
        }
    }

    @Override
    public boolean isLeader(String leaseName) {
        if (closed.get() || leaseName == null || leaseName.isBlank()) {
            return false;
        }
        try {
            return snapshot(leaseName)
                    .map(record -> record.isOwnedBy(nodeId(), clock.millis()))
                    .orElse(false);
        } catch (RuntimeException ex) {
            log.warn("校验租约 Leader 状态失败，保守返回 false: leaseName={}, nodeId={}, reason={}",
                    leaseName, nodeId(), ex.getMessage());
            return false;
        }
    }

    @Override
    public Optional<LeaseRecord> snapshot(String leaseName) {
        if (leaseName == null || leaseName.isBlank()) {
            return Optional.empty();
        }
        String normalized = leaseName.strip();
        try {
            return executeWithBusyRetry(connection -> querySnapshot(connection, normalized));
        } catch (SQLException ex) {
            throw new IllegalStateException("读取分布式租约快照失败: " + normalized, ex);
        }
    }

    @Override
    public boolean release(String leaseName) {
        if (leaseName == null || leaseName.isBlank()) {
            return false;
        }
        String normalized = leaseName.strip();
        trackedLeases.remove(normalized);
        long now = clock.millis();
        try {
            int updated = executeWithBusyRetry(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(SQL_RELEASE_ONE)) {
                    ps.setLong(1, now);
                    ps.setString(2, normalized);
                    ps.setString(3, nodeId());
                    return ps.executeUpdate();
                }
            });
            if (updated > 0) {
                log.info("已主动释放分布式租约: leaseName={}, nodeId={}", normalized, nodeId());
            }
            return updated > 0;
        } catch (SQLException ex) {
            log.warn("释放分布式租约失败: leaseName={}, nodeId={}, reason={}",
                    normalized, nodeId(), ex.getMessage());
            return false;
        }
    }

    @Override
    public void releaseAll() {
        trackedLeases.clear();
        long now = clock.millis();
        try {
            int updated = executeWithBusyRetry(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(SQL_RELEASE_ALL)) {
                    ps.setLong(1, now);
                    ps.setString(2, nodeId());
                    return ps.executeUpdate();
                }
            });
            if (updated > 0) {
                log.info("优雅停机已主动释放本节点持有的全部分布式租约: nodeId={}, count={}", nodeId(), updated);
            }
        } catch (SQLException ex) {
            log.warn("释放本节点全部分布式租约失败: nodeId={}, reason={}", nodeId(), ex.getMessage());
        }
    }

    @Override
    public void start() {
        Checks.isTrue(!closed.get(), () -> new IllegalStateException("JdbcDistributedLeaseManager 已关闭，不能重复启动"));
        if (!started.compareAndSet(false, true)) {
            return;
        }
        trackedLeases.add(defaultLeaseName());
        boolean leader = tryAcquireOrRenew(defaultLeaseName());
        log.info("Admin HA 分布式租约心跳已启动: nodeId={}, lease={}, leader={}, ttlMs={}, renewIntervalMs={}",
                nodeId(), defaultLeaseName(), leader, properties.leaseTtlMillis(), properties.renewIntervalMillis());

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rover-cluster-lease-" + nodeId());
            thread.setDaemon(true);
            return thread;
        });
        schedulerRef.set(scheduler);
        ScheduledFuture<?> task = scheduler.scheduleWithFixedDelay(
                this::heartbeatTick,
                properties.renewIntervalMillis(),
                properties.renewIntervalMillis(),
                TimeUnit.MILLISECONDS);
        heartbeatTaskRef.set(task);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> task = heartbeatTaskRef.getAndSet(null);
        if (task != null) {
            task.cancel(false);
        }
        ScheduledExecutorService scheduler = schedulerRef.getAndSet(null);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        try {
            releaseAll();
        } finally {
            if (ownedDataSource != null) {
                ownedDataSource.close();
            }
        }
    }

    private void heartbeatTick() {
        if (closed.get()) {
            return;
        }
        trackedLeases.add(defaultLeaseName());
        for (String leaseName : trackedLeases) {
            if (closed.get()) {
                return;
            }
            try {
                tryAcquireOrRenew(leaseName);
            } catch (Throwable ex) {
                log.warn("分布式租约心跳续租异常: leaseName={}, nodeId={}, reason={}",
                        leaseName, nodeId(), ex.getMessage());
            }
        }
    }

    private void ensureSchema() {
        try {
            executeWithBusyRetry(connection -> {
                try (Statement st = connection.createStatement()) {
                    st.execute(DDL_CREATE_TABLE);
                }
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("初始化分布式租约表 " + TABLE_NAME + " 失败", ex);
        }
    }

    private boolean acquireOrRenewInConnection(
            Connection connection, String leaseName, long now, long expiresAt) throws SQLException {
        int updated = executeConditionalUpdate(connection, leaseName, now, expiresAt);
        if (updated == 1) {
            return true;
        }
        try (PreparedStatement insert = connection.prepareStatement(SQL_INSERT_LEASE)) {
            insert.setString(1, leaseName);
            insert.setString(2, nodeId());
            insert.setLong(3, expiresAt);
            insert.setLong(4, now);
            return insert.executeUpdate() == 1;
        } catch (SQLException ex) {
            if (!SqlSchemaHelper.isUniqueConstraintViolation(ex)) {
                throw ex;
            }
            // 并发节点抢先插入：再尝试一次条件更新，若对方已过期可立即接管，否则说明对方活跃持有。
            return executeConditionalUpdate(connection, leaseName, now, expiresAt) == 1;
        }
    }

    private int executeConditionalUpdate(
            Connection connection, String leaseName, long now, long expiresAt) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(SQL_ACQUIRE_OR_RENEW)) {
            update.setString(1, nodeId());
            update.setLong(2, now);
            update.setString(3, nodeId());
            update.setLong(4, expiresAt);
            update.setLong(5, now);
            update.setString(6, leaseName);
            update.setString(7, nodeId());
            update.setLong(8, now);
            return update.executeUpdate();
        }
    }

    private Optional<LeaseRecord> querySnapshot(Connection connection, String leaseName) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(SQL_SELECT_LEASE)) {
            ps.setString(1, leaseName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new LeaseRecord(
                        rs.getString("lease_name"),
                        rs.getString("owner_id"),
                        rs.getLong("fencing_token"),
                        rs.getLong("expires_at_millis"),
                        rs.getLong("updated_at_millis")));
            }
        }
    }

    private <T> T executeWithBusyRetry(SqlWork<T> work) throws SQLException {
        SQLException lastError = null;
        for (int attempt = 0; attempt < MAX_BUSY_RETRIES; attempt++) {
            try (Connection connection = connectionProvider.getConnection()) {
                if (!connection.getAutoCommit()) {
                    connection.setAutoCommit(true);
                }
                return work.execute(connection);
            } catch (SQLException ex) {
                if (!isTransientLockBusy(ex) || attempt + 1 >= MAX_BUSY_RETRIES) {
                    throw ex;
                }
                lastError = ex;
                try {
                    Thread.sleep(BUSY_RETRY_SLEEP_MILLIS * (attempt + 1L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw lastError;
    }

    private static boolean isTransientLockBusy(SQLException ex) {
        int code = ex.getErrorCode();
        if (code == 5 || code == 6) {
            return true;
        }
        String message = ex.getMessage();
        return message != null && (message.contains("SQLITE_BUSY") || message.contains("database is locked"));
    }
}
