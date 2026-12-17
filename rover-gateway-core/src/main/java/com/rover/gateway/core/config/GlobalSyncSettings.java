package com.rover.gateway.core.config;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import com.rover.common.util.Checks;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.sync.ConfigSyncBus;
import com.rover.gateway.core.sync.ConfigSyncSettings;
import com.rover.gateway.core.sync.PollingConfigSyncBus;
import com.rover.gateway.core.sync.PostgresConfigSyncBus;
import com.rover.gateway.core.sync.RedisConfigSyncBus;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * 多节点实时配置同步不可变配置（对应 {@code rover.gateway.sync.*} 与 {@code -Drover.gateway.sync.*}）。
 */
public record GlobalSyncSettings(
        boolean enabled,
        String type,
        String nodeId,
        String channel,
        String redisHost,
        int redisPort,
        String redisPassword,
        int redisDatabase,
        String pgUrl,
        String pgUsername,
        String pgPassword,
        long pollIntervalMs) {

    public static final String PROP_PREFIX = "rover.gateway.sync.";
    public static final String PROP_ENABLED = PROP_PREFIX + "enabled";
    public static final String PROP_TYPE = PROP_PREFIX + "type";
    public static final String PROP_NODE_ID = PROP_PREFIX + "nodeId";
    public static final String PROP_CHANNEL = PROP_PREFIX + "channel";
    public static final String PROP_REDIS_HOST = PROP_PREFIX + "redisHost";
    public static final String PROP_REDIS_PORT = PROP_PREFIX + "redisPort";
    public static final String PROP_REDIS_PASSWORD = PROP_PREFIX + "redisPassword";
    public static final String PROP_REDIS_DATABASE = PROP_PREFIX + "redisDatabase";
    public static final String PROP_PG_URL = PROP_PREFIX + "pgUrl";
    public static final String PROP_PG_USERNAME = PROP_PREFIX + "pgUsername";
    public static final String PROP_PG_PASSWORD = PROP_PREFIX + "pgPassword";
    public static final String PROP_POLL_INTERVAL_MS = PROP_PREFIX + "pollIntervalMs";

    public GlobalSyncSettings {
        type = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        nodeId = blankToNull(nodeId);
        channel = blankToNull(channel);
        redisHost = (redisHost == null || redisHost.isBlank())
                ? RedisClientOptions.DEFAULT_HOST : redisHost.strip();
        redisPassword = (redisPassword == null || redisPassword.isEmpty()) ? null : redisPassword;
        pgUrl = blankToNull(pgUrl);
        pgUsername = pgUsername == null ? "" : pgUsername.strip();
        pgPassword = pgPassword == null ? "" : pgPassword;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public static GlobalSyncSettings defaults() {
        return new GlobalSyncSettings(
                false, "", null, null,
                RedisClientOptions.DEFAULT_HOST, RedisClientOptions.DEFAULT_PORT,
                null, RedisClientOptions.DEFAULT_DATABASE,
                null, "", "", 0L);
    }

    public static GlobalSyncSettings fromSystemProperties() {
        return new GlobalSyncSettings(
                sysBool(PROP_ENABLED, false),
                sysStr(PROP_TYPE, ""),
                sysStr(PROP_NODE_ID, null),
                sysStr(PROP_CHANNEL, null),
                sysStr(PROP_REDIS_HOST, RedisClientOptions.DEFAULT_HOST),
                sysInt(PROP_REDIS_PORT, RedisClientOptions.DEFAULT_PORT),
                System.getProperty(PROP_REDIS_PASSWORD),
                sysInt(PROP_REDIS_DATABASE, RedisClientOptions.DEFAULT_DATABASE),
                sysStr(PROP_PG_URL, null),
                sysStr(PROP_PG_USERNAME, ""),
                System.getProperty(PROP_PG_PASSWORD, ""),
                sysLong(PROP_POLL_INTERVAL_MS, 0L));
    }

    /** 解析同步后端类型：支持 {@code redis} / {@code postgresql}（或 {@code postgres}） / {@code polling}。 */
    public ConfigSyncSettings.Mode resolvedMode() {
        if (type.isEmpty() || "none".equals(type)) {
            return ConfigSyncSettings.Mode.NONE;
        }
        return switch (type) {
            case "redis" -> ConfigSyncSettings.Mode.REDIS;
            case "postgresql", "postgres" -> ConfigSyncSettings.Mode.POSTGRES;
            case "polling" -> ConfigSyncSettings.Mode.POLLING;
            default -> throw new IllegalArgumentException(
                    "sync.type 仅支持 redis / postgresql / polling: " + type);
        };
    }

    /** 构造核心 {@link ConfigSyncSettings}（自动按模式补齐默认频道与轮询间隔）。 */
    public ConfigSyncSettings toCoreSettings() {
        ConfigSyncSettings.Mode mode = resolvedMode();
        if (enabled) {
            Checks.isTrue(mode != ConfigSyncSettings.Mode.NONE,
                    () -> new IllegalArgumentException(
                            "sync.enabled=true 时必须配置 sync.type (redis/postgresql/polling)"));
        }
        return switch (mode) {
            case REDIS -> ConfigSyncSettings.redis(nodeId, channel);
            case POSTGRES -> ConfigSyncSettings.postgres(
                    nodeId, channel,
                    pollIntervalMs > 0L
                            ? pollIntervalMs : ConfigSyncSettings.DEFAULT_POSTGRES_POLL_TIMEOUT_MILLIS);
            case POLLING -> ConfigSyncSettings.polling(
                    nodeId,
                    pollIntervalMs > 0L ? pollIntervalMs : ConfigSyncSettings.DEFAULT_POLL_INTERVAL_MILLIS);
            case NONE -> ConfigSyncSettings.defaults();
        };
    }

    /** 构造 Redis 同步总线使用的 {@link RedisClientOptions}。 */
    public RedisClientOptions toRedisClientOptions() {
        return RedisClientOptions.builder()
                .host(redisHost)
                .port(redisPort)
                .password(redisPassword)
                .database(redisDatabase)
                .commandTimeoutMillis(1_000)
                .connectTimeoutMillis(2_000)
                .build();
    }

    /** 解析 PostgreSQL 同步总线连接配置（优先使用 {@code sync.pgUrl}，否则回退共享 PostgreSQL storage）。 */
    public DatabaseConfig resolvePostgresConfig(DatabaseConfig fallbackStorage) {
        if (pgUrl != null) {
            return DatabaseConfig.postgresql(pgUrl, pgUsername, pgPassword);
        }
        if (fallbackStorage != null && fallbackStorage.type() == DatabaseType.POSTGRESQL) {
            return fallbackStorage;
        }
        throw new IllegalArgumentException(
                "sync.type=postgresql 时必须配置 rover.gateway.sync.pgUrl（或使用 PostgreSQL storage）");
    }

    /** 按已启用配置创建对应 {@link ConfigSyncBus} 实现。 */
    public ConfigSyncBus createBus(DatabaseConfig fallbackStorage, LongSupplier revisionSupplier) {
        Checks.isTrue(enabled, () -> new IllegalStateException("syncSettings 未启用"));
        ConfigSyncSettings coreSettings = toCoreSettings();
        return switch (coreSettings.mode()) {
            case REDIS -> new RedisConfigSyncBus(toRedisClientOptions(), coreSettings);
            case POSTGRES -> new PostgresConfigSyncBus(resolvePostgresConfig(fallbackStorage), coreSettings);
            case POLLING -> new PollingConfigSyncBus(revisionSupplier, coreSettings);
            case NONE -> throw new IllegalArgumentException(
                    "sync.enabled=true 时必须配置 sync.type (redis/postgresql/polling)");
        };
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip();
    }

    private static boolean sysBool(String key, boolean fallback) {
        String raw = System.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : Boolean.parseBoolean(raw.strip());
    }

    private static String sysStr(String key, String fallback) {
        String raw = System.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : raw.strip();
    }

    private static int sysInt(String key, int fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("系统属性 " + key + " 必须为整数: " + raw, ex);
        }
    }

    private static long sysLong(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("系统属性 " + key + " 必须为长整数: " + raw, ex);
        }
    }
}
