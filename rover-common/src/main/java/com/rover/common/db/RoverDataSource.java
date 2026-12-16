package com.rover.common.db;

import com.rover.common.util.Checks;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import lombok.extern.slf4j.Slf4j;

/**
 * 统一数据源封装：基于 HikariCP 管理连接池，屏蔽 SQLite / MySQL / PostgreSQL / H2 差异。
 *
 * <p>嵌入式 SQLite 采用 WAL + {@code busy_timeout=5000} + 单写连接池，避免重复开关文件带来的高昂 fsync 开销；
 * 外置 MySQL / PostgreSQL 采用有界连接池并支持多节点共享读写。
 */
@Slf4j
public final class RoverDataSource implements AutoCloseable {

    private final DatabaseConfig config;
    private final SqlDialect dialect;
    private final HikariDataSource pool;

    private RoverDataSource(DatabaseConfig config, SqlDialect dialect, HikariDataSource pool) {
        this.config = config;
        this.dialect = dialect;
        this.pool = pool;
    }

    /** 按配置初始化并返回一个可复用的池化数据源。 */
    public static RoverDataSource open(DatabaseConfig config) {
        Checks.isNotNull(config, () -> new IllegalArgumentException("DatabaseConfig 不能为空"));
        ensureParentDirectory(config);
        SqlDialect dialect = SqlDialect.forType(config.type());
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(config.effectiveJdbcUrl());
        if (!config.username().isEmpty()) {
            hikari.setUsername(config.username());
            hikari.setPassword(config.password());
        }
        hikari.setMaximumPoolSize(config.maxPoolSize());
        hikari.setMinimumIdle(config.type().isEmbedded() ? 1 : Math.min(2, config.maxPoolSize()));
        hikari.setConnectionTimeout(config.connectionTimeoutMillis());
        hikari.setPoolName("rover-" + config.type().name().toLowerCase());
        if (config.type() == DatabaseType.SQLITE) {
            hikari.setConnectionInitSql(
                    "PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL; PRAGMA busy_timeout=5000; PRAGMA foreign_keys=ON;");
        }
        HikariDataSource pool = new HikariDataSource(hikari);
        log.debug("RoverDataSource opened: type={}, target={}", config.type(), config.displayTarget());
        return new RoverDataSource(config, dialect, pool);
    }

    /** 打开一条独立直连（不经连接池），适用于需要完全独立生命周期或单测直接检查文件的场景。 */
    public static Connection openDirectConnection(DatabaseConfig config) throws SQLException {
        Checks.isNotNull(config, () -> new IllegalArgumentException("DatabaseConfig 不能为空"));
        ensureParentDirectory(config);
        SqlDialect dialect = SqlDialect.forType(config.type());
        Connection conn = config.username().isEmpty()
                ? DriverManager.getConnection(config.effectiveJdbcUrl())
                : DriverManager.getConnection(config.effectiveJdbcUrl(), config.username(), config.password());
        dialect.configureConnection(conn);
        return conn;
    }

    public Connection getConnection() throws SQLException {
        return pool.getConnection();
    }

    public DatabaseConfig config() {
        return config;
    }

    public SqlDialect dialect() {
        return dialect;
    }

    public DatabaseType type() {
        return config.type();
    }

    public boolean isEmbedded() {
        return config.type().isEmbedded();
    }

    @Override
    public void close() {
        if (!pool.isClosed()) {
            pool.close();
        }
    }

    private static void ensureParentDirectory(DatabaseConfig config) {
        Path file = config.embeddedFile();
        if (file != null && file.getParent() != null) {
            try {
                Files.createDirectories(file.getParent());
            } catch (IOException ex) {
                throw new IllegalStateException("创建数据库目录失败: " + file.getParent(), ex);
            }
        }
    }
}
