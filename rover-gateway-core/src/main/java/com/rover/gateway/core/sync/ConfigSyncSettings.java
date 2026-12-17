package com.rover.gateway.core.sync;

import com.rover.common.util.Checks;
import java.util.UUID;

/**
 * 多节点配置同步总线配置参数。
 */
public record ConfigSyncSettings(
        Mode mode,
        String nodeId,
        String channel,
        long pollIntervalMillis,
        long reconnectInitialDelayMillis,
        long reconnectMaxDelayMillis) {

    /** 支持的同步总线后端模式。 */
    public enum Mode {
        NONE,
        REDIS,
        POSTGRES,
        POLLING
    }

    public static final String DEFAULT_REDIS_CHANNEL = "rover:config:sync";
    public static final String DEFAULT_POSTGRES_CHANNEL = "rover_config_sync";
    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 2_000L;
    public static final long DEFAULT_POSTGRES_POLL_TIMEOUT_MILLIS = 500L;
    public static final long DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS = 200L;
    public static final long DEFAULT_RECONNECT_MAX_DELAY_MILLIS = 5_000L;

    public ConfigSyncSettings {
        mode = mode == null ? Mode.NONE : mode;
        nodeId = (nodeId == null || nodeId.isBlank()) ? generateNodeId() : nodeId.strip();
        if (channel == null || channel.isBlank()) {
            channel = mode == Mode.POSTGRES ? DEFAULT_POSTGRES_CHANNEL : DEFAULT_REDIS_CHANNEL;
        } else {
            channel = channel.strip();
        }
        Checks.isTrue(pollIntervalMillis > 0L,
                () -> new IllegalArgumentException("pollIntervalMillis 必须大于 0: " + pollIntervalMillis));
        Checks.isTrue(reconnectInitialDelayMillis > 0L,
                () -> new IllegalArgumentException(
                        "reconnectInitialDelayMillis 必须大于 0: " + reconnectInitialDelayMillis));
        Checks.isTrue(reconnectMaxDelayMillis >= reconnectInitialDelayMillis,
                () -> new IllegalArgumentException("reconnectMaxDelayMillis 不能小于 reconnectInitialDelayMillis"));
    }

    /** 默认关闭多节点广播（单机模式零开销）。 */
    public static ConfigSyncSettings defaults() {
        return new ConfigSyncSettings(
                Mode.NONE,
                generateNodeId(),
                DEFAULT_REDIS_CHANNEL,
                DEFAULT_POLL_INTERVAL_MILLIS,
                DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS,
                DEFAULT_RECONNECT_MAX_DELAY_MILLIS);
    }

    /** 构造 Redis Pub/Sub 模式配置。 */
    public static ConfigSyncSettings redis(String nodeId, String channel) {
        return new ConfigSyncSettings(
                Mode.REDIS,
                nodeId,
                channel == null || channel.isBlank() ? DEFAULT_REDIS_CHANNEL : channel,
                DEFAULT_POLL_INTERVAL_MILLIS,
                DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS,
                DEFAULT_RECONNECT_MAX_DELAY_MILLIS);
    }

    /** 构造 PostgreSQL LISTEN/NOTIFY 模式配置。 */
    public static ConfigSyncSettings postgres(String nodeId, String channel, long pollTimeoutMillis) {
        return new ConfigSyncSettings(
                Mode.POSTGRES,
                nodeId,
                channel == null || channel.isBlank() ? DEFAULT_POSTGRES_CHANNEL : channel,
                pollTimeoutMillis > 0L ? pollTimeoutMillis : DEFAULT_POSTGRES_POLL_TIMEOUT_MILLIS,
                DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS,
                DEFAULT_RECONNECT_MAX_DELAY_MILLIS);
    }

    /** 构造轻量轮询兜底模式配置。 */
    public static ConfigSyncSettings polling(String nodeId, long pollIntervalMillis) {
        return new ConfigSyncSettings(
                Mode.POLLING,
                nodeId,
                DEFAULT_REDIS_CHANNEL,
                pollIntervalMillis > 0L ? pollIntervalMillis : DEFAULT_POLL_INTERVAL_MILLIS,
                DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS,
                DEFAULT_RECONNECT_MAX_DELAY_MILLIS);
    }

    /** 生成短随机节点标识，用于区分集群中不同 Gateway 实例。 */
    public static String generateNodeId() {
        return "gw-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
