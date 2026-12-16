package com.rover.common.log;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import com.rover.common.db.SqlSchemaHelper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import lombok.extern.slf4j.Slf4j;

/**
 * JDBC 追加式记录库，支持异步写入、时间范围查询与超期清理。
 * 默认使用内置 SQLite（WAL 模式），同时支持通过 {@link DatabaseConfig} 切换 MySQL / PostgreSQL / H2。
 * 高优记录入队短暂等待，遥测队列满时丢弃并计数；单写线程批量落盘。
 */
@Slf4j
public class JdbcRecordStore implements RecordStore {

    private static final int BATCH = 200;
    /** 高优证据入队阻塞等待上限：正常情况下高优队列几乎为空，立即成功；仅在极端积压时短暂等待，不无限阻塞业务 */
    private static final long CRITICAL_OFFER_TIMEOUT_MS = 500;

    private final RoverDataSource dataSource;
    private final SqlDialect dialect;
    /** 高优队列：诊断证据，尽量不丢 */
    private final BlockingQueue<Record> criticalQueue;
    /** 普通队列：遥测，满了 best-effort 丢 */
    private final BlockingQueue<Record> normalQueue;
    private final AtomicLong droppedNormal = new AtomicLong(0);
    private final AtomicLong droppedCritical = new AtomicLong(0);
    private final Thread writer;
    private final Object writeLock = new Object();
    private volatile boolean running = true;

    public JdbcRecordStore(String dbPath) {
        this(DatabaseConfig.sqlite(dbPath), 8192);
    }

    public JdbcRecordStore(String dbPath, int normalCapacity) {
        this(DatabaseConfig.sqlite(dbPath), normalCapacity, Math.max(normalCapacity * 2, 16384));
    }

    public JdbcRecordStore(String dbPath, int normalCapacity, int criticalCapacity) {
        this(DatabaseConfig.sqlite(dbPath), normalCapacity, criticalCapacity);
    }

    public JdbcRecordStore(DatabaseConfig config) {
        this(config, 8192, 16384);
    }

    public JdbcRecordStore(DatabaseConfig config, int normalCapacity) {
        this(config, normalCapacity, Math.max(normalCapacity * 2, 16384));
    }

    public JdbcRecordStore(DatabaseConfig config, int normalCapacity, int criticalCapacity) {
        this.dataSource = RoverDataSource.open(config);
        this.dialect = dataSource.dialect();
        log.info("落盘记录库已就绪: {}", config.displayTarget());
        this.normalQueue = new ArrayBlockingQueue<>(Math.max(1, normalCapacity));
        this.criticalQueue = new ArrayBlockingQueue<>(Math.max(1, criticalCapacity));
        try (Connection conn = openConnection()) {
            migrate(conn);
        } catch (SQLException e) {
            dataSource.close();
            throw new IllegalStateException("初始化落盘记录库失败: " + config.displayTarget(), e);
        }
        this.writer = new Thread(this::writeLoop, "rover-record-writer");
        this.writer.setDaemon(true);
        this.writer.start();
    }

    public DatabaseConfig databaseConfig() {
        return dataSource.config();
    }

    private Connection openConnection() {
        try {
            return dataSource.getConnection();
        } catch (SQLException e) {
            throw new IllegalStateException("获取记录库连接失败: " + dataSource.config().displayTarget(), e);
        }
    }

    private void migrate(Connection conn) {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_migrations ("
                    + "version INT PRIMARY KEY, "
                    + "description VARCHAR(255), "
                    + "applied_at TIMESTAMP)");
        } catch (SQLException e) {
            throw new IllegalStateException("初始化迁移版本表失败", e);
        }
        int current = currentVersion(conn);
        if (current < 1) {
            applyBaselineMigration(conn);
            log.info("落盘记录库迁移已应用: v1 baseline");
        }
    }

    private int currentVersion(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT MAX(version) FROM schema_migrations")) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取迁移版本失败", e);
        }
        return 0;
    }

    private void applyBaselineMigration(Connection conn) {
        String createRecords = SqlSchemaHelper.adaptDdl(
                "CREATE TABLE IF NOT EXISTS records ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                        + "ts BIGINT NOT NULL, "
                        + "type VARCHAR(40) NOT NULL, "
                        + "target VARCHAR(255), "
                        + "payload CLOB)",
                dialect);
        try {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute(createRecords);
            }
            SqlSchemaHelper.createIndexIfAbsent(conn, "records", "idx_records_ts", "ts");
            SqlSchemaHelper.createIndexIfAbsent(conn, "records", "idx_records_target_ts", "target, ts");
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO schema_migrations (version, description, applied_at) VALUES (?, ?, ?)")) {
                ps.setInt(1, 1);
                ps.setString(2, "baseline");
                ps.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
                ps.executeUpdate();
            }
            conn.commit();
            conn.setAutoCommit(true);
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
                // 回滚失败忽略
            }
            try {
                conn.setAutoCommit(true);
            } catch (SQLException ignored) {
                // 恢复自动提交失败忽略
            }
            throw new IllegalStateException("应用迁移 v1 失败: baseline", e);
        }
    }

    @Override
    public void log(Record record) {
        if (record == null) {
            return;
        }
        boolean enqueued = false;
        if (record.type().isCritical()) {
            // 诊断证据：尽量不丢。队列满则短暂阻塞等待，仍失败才计数丢弃（极端积压才发生）
            try {
                if (criticalQueue.offer(record, CRITICAL_OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    enqueued = true;
                } else {
                    long d = droppedCritical.incrementAndGet();
                    if (d % 100 == 1) {
                        log.error("关键日志队列持续积压, 累计丢弃 {} 条诊断证据! 检查磁盘/写入性能", d);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (criticalQueue.offer(record)) {
                    enqueued = true;
                } else {
                    droppedCritical.incrementAndGet();
                    log.error("关键日志入队被中断, 丢弃诊断证据: {}", record.type());
                }
            }
        } else {
            // 遥测：满则直接丢弃, best-effort, 绝不让业务等待
            if (normalQueue.offer(record)) {
                enqueued = true;
            } else {
                long d = droppedNormal.incrementAndGet();
                if (d % 1000 == 1) {
                    log.warn("遥测日志队列已满, 累计丢弃 {} 条(best-effort, 不阻塞业务)", d);
                }
            }
        }
        if (enqueued) {
            LockSupport.unpark(writer);
        }
    }

    private void writeLoop() {
        List<Record> batch = new ArrayList<>(BATCH);
        long idleParkNanos = TimeUnit.MILLISECONDS.toNanos(200);
        while (running) {
            if (criticalQueue.isEmpty() && normalQueue.isEmpty()) {
                LockSupport.parkNanos(idleParkNanos);
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                continue;
            }
            // 在 writeLock 内统一出队并落盘，避免 writer 已出队但未提交时 flush() 空返的竞态
            synchronized (writeLock) {
                criticalQueue.drainTo(batch, BATCH);
                if (batch.isEmpty()) {
                    normalQueue.drainTo(batch, BATCH);
                }
                if (!batch.isEmpty()) {
                    flushBatch(batch);
                    batch.clear();
                }
            }
        }
        // 关闭前把残余队列刷完（高优优先）
        synchronized (writeLock) {
            criticalQueue.drainTo(batch);
            normalQueue.drainTo(batch);
            if (!batch.isEmpty()) {
                flushBatch(batch);
                batch.clear();
            }
        }
    }

    private void flushBatch(List<Record> batch) {
        synchronized (writeLock) {
            try (Connection conn = openConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "INSERT INTO records (ts, type, target, payload) VALUES (?, ?, ?, ?)")) {
                conn.setAutoCommit(false);
                try {
                    for (Record r : batch) {
                        ps.setLong(1, r.ts());
                        ps.setString(2, r.type().name());
                        ps.setString(3, r.target());
                        ps.setString(4, r.payload());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {
                        // 回滚失败忽略
                    }
                    throw e;
                } finally {
                    try {
                        conn.setAutoCommit(true);
                    } catch (SQLException ignored) {
                        // 恢复自动提交失败忽略
                    }
                }
            } catch (SQLException e) {
                log.warn("批量写入日志失败, 丢弃 {} 条", batch.size(), e);
            }
        }
    }

    @Override
    public List<Record> query(LogQuery q) {
        List<Record> result = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ts, type, target, payload FROM records WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (q.from() != null) {
            sql.append(" AND ts >= ?");
            params.add(q.from());
        }
        if (q.to() != null) {
            sql.append(" AND ts <= ?");
            params.add(q.to());
        }
        if (q.target() != null && !q.target().isBlank()) {
            sql.append(" AND target = ?");
            params.add(q.target());
        }
        if (q.types() != null && !q.types().isEmpty()) {
            sql.append(" AND type IN (");
            for (int i = 0; i < q.types().size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('?');
                params.add(q.types().get(i).name());
            }
            sql.append(")");
        }
        sql.append(" ORDER BY ts DESC LIMIT ?");
        params.add(q.limit() <= 0 ? 200 : Math.min(q.limit(), 5000));

        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new Record(
                            rs.getLong(1),
                            RecordType.valueOf(rs.getString(2)),
                            rs.getString(3),
                            rs.getString(4)));
                }
            }
        } catch (SQLException e) {
            log.warn("查询日志失败", e);
        }
        return result;
    }

    @Override
    public long purgeOlderThan(long cutoffMillis) {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM records WHERE ts < ?")) {
            ps.setLong(1, cutoffMillis);
            return ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("清理过期日志失败", e);
            return 0;
        }
    }

    @Override
    public long purgeOlderThan(long cutoffMillis, List<RecordType> types) {
        if (types == null || types.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("DELETE FROM records WHERE ts < ? AND type IN (");
        for (int i = 0; i < types.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            ps.setLong(idx++, cutoffMillis);
            for (RecordType t : types) {
                ps.setString(idx++, t.name());
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("按类型清理过期日志失败", e);
            return 0;
        }
    }

    @Override
    public void flush() {
        synchronized (writeLock) {
            List<Record> batch = new ArrayList<>(BATCH);
            criticalQueue.drainTo(batch);
            normalQueue.drainTo(batch);
            if (!batch.isEmpty()) {
                flushBatch(batch);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        LockSupport.unpark(writer);
        try {
            writer.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        dataSource.close();
    }
}
