package com.rover.common.db;

import com.rover.common.util.Checks;
import java.nio.file.Path;

/**
 * 不可变数据库连接配置：屏蔽 SQLite / MySQL / PostgreSQL / H2 的 URL 与连接池差异。
 *
 * <p>嵌入式后端（{@code sqlite} / {@code h2}）只需提供 {@code path}；
 * 集中式后端（{@code mysql} / {@code postgresql}）提供标准 {@code jdbcUrl}、{@code username}、{@code password}。
 */
public record DatabaseConfig(
        DatabaseType type,
        String path,
        String jdbcUrl,
        String username,
        String password,
        int maxPoolSize,
        long connectionTimeoutMillis) {

    public static final int DEFAULT_EMBEDDED_POOL_SIZE = 4;
    public static final int DEFAULT_EXTERNAL_POOL_SIZE = 10;
    public static final long DEFAULT_CONNECTION_TIMEOUT_MILLIS = 10_000L;

    public DatabaseConfig {
        DatabaseType resolvedType = type == null ? DatabaseType.SQLITE : type;
        type = resolvedType;
        path = blankToNull(path);
        jdbcUrl = blankToNull(jdbcUrl);
        username = username == null ? "" : username.trim();
        password = password == null ? "" : password;
        if (resolvedType.isEmbedded()) {
            Checks.isTrue(path != null || jdbcUrl != null,
                    () -> new IllegalArgumentException(resolvedType + " 存储需要指定 path 或 jdbcUrl"));
        } else {
            Checks.isNotBlank(jdbcUrl,
                    () -> new IllegalArgumentException(resolvedType + " 存储需要指定 jdbcUrl"));
        }
        int defaultPool = type.isEmbedded() ? DEFAULT_EMBEDDED_POOL_SIZE : DEFAULT_EXTERNAL_POOL_SIZE;
        maxPoolSize = maxPoolSize <= 0 ? defaultPool : maxPoolSize;
        connectionTimeoutMillis = connectionTimeoutMillis <= 0
                ? DEFAULT_CONNECTION_TIMEOUT_MILLIS : connectionTimeoutMillis;
    }

    /** 默认内置 SQLite 单文件配置（自动补齐 {@code .db} 后缀）。 */
    public static DatabaseConfig sqlite(String filePath) {
        Checks.isNotBlank(filePath, () -> new IllegalArgumentException("SQLite 数据库路径不能为空"));
        return new DatabaseConfig(DatabaseType.SQLITE, filePath.trim(), null, "", "",
                DEFAULT_EMBEDDED_POOL_SIZE, DEFAULT_CONNECTION_TIMEOUT_MILLIS);
    }

    public static DatabaseConfig sqlite(Path filePath) {
        Checks.isNotNull(filePath, () -> new IllegalArgumentException("SQLite 数据库路径不能为空"));
        return sqlite(filePath.toAbsolutePath().toString());
    }

    /** 外置 MySQL 配置。 */
    public static DatabaseConfig mysql(String jdbcUrl, String username, String password) {
        return new DatabaseConfig(DatabaseType.MYSQL, null, jdbcUrl, username, password,
                DEFAULT_EXTERNAL_POOL_SIZE, DEFAULT_CONNECTION_TIMEOUT_MILLIS);
    }

    /** 外置 PostgreSQL 配置。 */
    public static DatabaseConfig postgresql(String jdbcUrl, String username, String password) {
        return new DatabaseConfig(DatabaseType.POSTGRESQL, null, jdbcUrl, username, password,
                DEFAULT_EXTERNAL_POOL_SIZE, DEFAULT_CONNECTION_TIMEOUT_MILLIS);
    }

    /** 兼容历史 H2 单文件配置。 */
    public static DatabaseConfig h2(String filePath) {
        Checks.isNotBlank(filePath, () -> new IllegalArgumentException("H2 数据库路径不能为空"));
        return new DatabaseConfig(DatabaseType.H2, filePath.trim(), null, "sa", "",
                DEFAULT_EMBEDDED_POOL_SIZE, DEFAULT_CONNECTION_TIMEOUT_MILLIS);
    }

    public static DatabaseConfig h2(Path filePath) {
        Checks.isNotNull(filePath, () -> new IllegalArgumentException("H2 数据库路径不能为空"));
        return h2(filePath.toAbsolutePath().toString());
    }

    /**
     * 从 YAML / 环境变量参数组装配置。
     * 若未显式指定 {@code type}，当 {@code jdbcUrl} 非空时按 URL 前缀自动识别，否则默认 {@link DatabaseType#SQLITE}。
     */
    public static DatabaseConfig resolve(
            String rawType,
            String path,
            String jdbcUrl,
            String username,
            String password,
            int maxPoolSize) {
        DatabaseType resolvedType = (rawType == null || rawType.isBlank()) && jdbcUrl != null && !jdbcUrl.isBlank()
                ? DatabaseType.detectFromJdbcUrl(jdbcUrl)
                : DatabaseType.from(rawType);
        String resolvedUser = (resolvedType == DatabaseType.H2 && (username == null || username.isBlank()))
                ? "sa" : username;
        return new DatabaseConfig(resolvedType, path, jdbcUrl, resolvedUser, password,
                maxPoolSize, DEFAULT_CONNECTION_TIMEOUT_MILLIS);
    }

    /**
     * 解析实际用于连接的 JDBC URL。
     */
    public String effectiveJdbcUrl() {
        if (jdbcUrl != null) {
            return jdbcUrl;
        }
        return switch (type) {
            case SQLITE -> "jdbc:sqlite:" + normalizeSqlitePath(path)
                    + "?transaction_mode=IMMEDIATE&busy_timeout=5000&journal_mode=WAL&synchronous=FULL&foreign_keys=ON";
            case H2 -> "jdbc:h2:file:" + path.replace('\\', '/') + ";DB_CLOSE_DELAY=0;AUTO_SERVER=TRUE;WRITE_DELAY=0";
            case MYSQL, POSTGRESQL -> throw new IllegalStateException(type + " 必须提供 jdbcUrl");
        };
    }

    /** 返回嵌入式数据库对应的磁盘文件路径；集中式数据库返回 null。 */
    public Path embeddedFile() {
        if (!type.isEmbedded() || path == null) {
            return null;
        }
        return switch (type) {
            case SQLITE -> Path.of(normalizeSqlitePath(path));
            case H2 -> Path.of(path.endsWith(".mv.db") ? path : path + ".mv.db");
            case MYSQL, POSTGRESQL -> null;
        };
    }

    /**
     * 为嵌入式库派生子存储配置（例如 Gateway 按 overlay 派生 state / isolations / config-actions 子库）；
     * 集中式 MySQL / PostgreSQL 直接复用同一数据源配置（共享表空间）。
     */
    public DatabaseConfig deriveSibling(Path embeddedBasePath) {
        if (!type.isEmbedded()) {
            return this;
        }
        return switch (type) {
            case SQLITE -> DatabaseConfig.sqlite(embeddedBasePath);
            case H2 -> DatabaseConfig.h2(embeddedBasePath);
            case MYSQL, POSTGRESQL -> this;
        };
    }

    /**
     * 基于显式配置的嵌入式基础路径（或回退路径）派生命名子库配置（如 {@code .state} / {@code .isolations}）。
     * 若显式配置了 {@code storage.path}，则始终尊重该路径并拼接 {@code suffix}，避免静默忽略用户配置的共享嵌入式路径；
     * 若仅配置了嵌入式 {@code jdbcUrl} 或属于集中式 MySQL/PostgreSQL，则直接复用当前配置。
     */
    public DatabaseConfig deriveSibling(Path defaultBasePath, String suffix) {
        if (!type.isEmbedded()) {
            return this;
        }
        if (path == null) {
            return jdbcUrl != null ? this : deriveSibling(defaultBasePath);
        }
        String normalizedSuffix = suffix == null ? "" : suffix.trim();
        String base = stripEmbeddedExtension(path);
        Path targetBase = Path.of(base + normalizedSuffix).toAbsolutePath();
        return deriveSibling(targetBase);
    }

    /** 返回嵌入式数据库去除扩展名后的绝对基础路径（用于派生同行文件如 {@code .fence.json}）；集中式返回回退路径。 */
    public Path embeddedBasePathOrDefault(Path fallback) {
        if (!type.isEmbedded() || path == null) {
            return fallback;
        }
        return Path.of(stripEmbeddedExtension(path)).toAbsolutePath();
    }

    /** 返回脱敏后的连接展示描述（不包含密码与敏感 query）。 */
    public String displayTarget() {
        if (type.isEmbedded() && embeddedFile() != null) {
            return type.name().toLowerCase() + ":" + embeddedFile().toAbsolutePath();
        }
        String url = effectiveJdbcUrl();
        int queryIdx = url.indexOf('?');
        return queryIdx >= 0 ? url.substring(0, queryIdx) : url;
    }

    private static String stripEmbeddedExtension(String raw) {
        String normalized = raw.replace('\\', '/');
        if (normalized.endsWith(".mv.db")) {
            return normalized.substring(0, normalized.length() - ".mv.db".length());
        }
        if (normalized.endsWith(".sqlite3")) {
            return normalized.substring(0, normalized.length() - ".sqlite3".length());
        }
        if (normalized.endsWith(".sqlite")) {
            return normalized.substring(0, normalized.length() - ".sqlite".length());
        }
        if (normalized.endsWith(".db")) {
            return normalized.substring(0, normalized.length() - ".db".length());
        }
        return normalized;
    }

    private static String normalizeSqlitePath(String raw) {
        String normalized = raw.replace('\\', '/');
        if (normalized.endsWith(".db") || normalized.endsWith(".sqlite") || normalized.endsWith(".sqlite3")) {
            return normalized;
        }
        return normalized + ".db";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
