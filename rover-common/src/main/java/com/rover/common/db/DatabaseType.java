package com.rover.common.db;

import java.util.Locale;

/**
 * 支持的持久化存储后端类型。
 *
 * <ul>
 *   <li>{@link #SQLITE}：默认内置嵌入式单文件数据库（WAL 模式），零外部依赖；</li>
 *   <li>{@link #MYSQL}：外置集中式 MySQL 8.x，适合多节点共享状态；</li>
 *   <li>{@link #POSTGRESQL}：外置集中式 PostgreSQL，适合多节点共享状态；</li>
 *   <li>{@link #H2}：保留的历史嵌入式兼容后端。</li>
 * </ul>
 */
public enum DatabaseType {

    SQLITE(true),
    MYSQL(false),
    POSTGRESQL(false),
    H2(true);

    private final boolean embedded;

    DatabaseType(boolean embedded) {
        this.embedded = embedded;
    }

    /** 是否为本机单文件嵌入式数据库（SQLite / H2）。 */
    public boolean isEmbedded() {
        return embedded;
    }

    /**
     * 解析配置中的数据库类型；空白返回默认 {@link #SQLITE}，支持 {@code pg} / {@code postgres} 别名。
     */
    public static DatabaseType from(String raw) {
        if (raw == null || raw.isBlank()) {
            return SQLITE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sqlite", "sqlite3" -> SQLITE;
            case "mysql" -> MYSQL;
            case "pg", "postgres", "postgresql" -> POSTGRESQL;
            case "h2" -> H2;
            default -> throw new IllegalArgumentException(
                    "不支持的数据库类型: " + raw + "，可选: sqlite / mysql / postgresql / h2");
        };
    }

    /** 根据 JDBC URL 前缀自动推断数据库类型。 */
    public static DatabaseType detectFromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return SQLITE;
        }
        String lower = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:sqlite:")) {
            return SQLITE;
        }
        if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mariadb:")) {
            return MYSQL;
        }
        if (lower.startsWith("jdbc:postgresql:")) {
            return POSTGRESQL;
        }
        if (lower.startsWith("jdbc:h2:")) {
            return H2;
        }
        throw new IllegalArgumentException("无法从 JDBC URL 识别数据库类型: " + jdbcUrl);
    }
}
