package com.rover.common.db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 数据库 SQL 方言抽象：集中隔离 SQLite / MySQL / PostgreSQL / H2 之间的极少数语法差异，
 * 让所有业务存储层只写标准 ANSI SQL。
 */
public interface SqlDialect {

    DatabaseType type();

    /** 自增主键列定义片段（如 {@code INTEGER PRIMARY KEY AUTOINCREMENT} / {@code BIGSERIAL PRIMARY KEY}）。 */
    String autoIncrementPrimaryKey();

    /** 长文本 / JSON 字段类型（SQLite/PG: TEXT, MySQL: LONGTEXT, H2: CLOB）。 */
    String textType();

    /** 双精度浮点类型（统一采用标准 ANSI {@code DOUBLE PRECISION}，兼容全部四种数据库）。 */
    default String doubleType() {
        return "DOUBLE PRECISION";
    }

    /** 是否支持 {@code ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY}（SQLite 不支持）。 */
    boolean supportsAlterAddConstraint();

    /** 连接建立后的方言级初始化（如 SQLite 开启 WAL、busy_timeout 与外键约束）。 */
    default void configureConnection(Connection connection) throws SQLException {
        // 默认无需额外 PRAGMA
    }

    /** 在线一致性单文件备份（仅嵌入式数据库支持）。 */
    void backupTo(Connection connection, Path targetFile) throws SQLException;

    static SqlDialect forType(DatabaseType type) {
        return switch (type) {
            case SQLITE -> SqliteDialect.INSTANCE;
            case MYSQL -> MysqlDialect.INSTANCE;
            case POSTGRESQL -> PostgresqlDialect.INSTANCE;
            case H2 -> H2Dialect.INSTANCE;
        };
    }

    enum SqliteDialect implements SqlDialect {
        INSTANCE;

        @Override public DatabaseType type() { return DatabaseType.SQLITE; }
        @Override public String autoIncrementPrimaryKey() { return "INTEGER PRIMARY KEY AUTOINCREMENT"; }
        @Override public String textType() { return "TEXT"; }
        @Override public boolean supportsAlterAddConstraint() { return false; }

        @Override
        public void configureConnection(Connection connection) throws SQLException {
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=FULL");
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("PRAGMA foreign_keys=ON");
            }
        }

        @Override
        public void backupTo(Connection connection, Path targetFile) throws SQLException {
            String escaped = targetFile.toAbsolutePath().toString().replace("'", "''");
            try (Statement st = connection.createStatement()) {
                st.execute("VACUUM INTO '" + escaped + "'");
            }
        }
    }

    enum MysqlDialect implements SqlDialect {
        INSTANCE;

        @Override public DatabaseType type() { return DatabaseType.MYSQL; }
        @Override public String autoIncrementPrimaryKey() { return "BIGINT AUTO_INCREMENT PRIMARY KEY"; }
        @Override public String textType() { return "LONGTEXT"; }
        @Override public boolean supportsAlterAddConstraint() { return true; }

        @Override
        public void backupTo(Connection connection, Path targetFile) {
            throw new UnsupportedOperationException("外置 MySQL 不支持内置文件备份，请使用 mysqldump 等专业工具");
        }
    }

    enum PostgresqlDialect implements SqlDialect {
        INSTANCE;

        @Override public DatabaseType type() { return DatabaseType.POSTGRESQL; }
        @Override public String autoIncrementPrimaryKey() { return "BIGSERIAL PRIMARY KEY"; }
        @Override public String textType() { return "TEXT"; }
        @Override public boolean supportsAlterAddConstraint() { return true; }

        @Override
        public void backupTo(Connection connection, Path targetFile) {
            throw new UnsupportedOperationException("外置 PostgreSQL 不支持内置文件备份，请使用 pg_dump 等专业工具");
        }
    }

    enum H2Dialect implements SqlDialect {
        INSTANCE;

        @Override public DatabaseType type() { return DatabaseType.H2; }
        @Override public String autoIncrementPrimaryKey() { return "BIGINT AUTO_INCREMENT PRIMARY KEY"; }
        @Override public String textType() { return "CLOB"; }
        @Override public boolean supportsAlterAddConstraint() { return true; }

        @Override
        public void backupTo(Connection connection, Path targetFile) throws SQLException {
            try (PreparedStatement ps = connection.prepareStatement("BACKUP TO ?")) {
                ps.setString(1, targetFile.toAbsolutePath().toString());
                ps.execute();
            }
        }
    }
}
