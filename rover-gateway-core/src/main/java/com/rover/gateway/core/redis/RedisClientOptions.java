package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;

/**
 * {@link AsyncRedisClient} 不可变连接与超时配置。
 */
public final class RedisClientOptions {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 6379;
    public static final int DEFAULT_DATABASE = 0;
    public static final int DEFAULT_COMMAND_TIMEOUT_MILLIS = 50;
    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 500;
    public static final int DEFAULT_MAX_CONNECTIONS = 8;
    public static final int DEFAULT_MAX_PENDING_COMMANDS = 1024;
    public static final long DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS = 100L;
    public static final long DEFAULT_RECONNECT_MAX_DELAY_MILLIS = 5_000L;
    public static final int DEFAULT_IO_THREADS = 2;

    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65_535;
    private static final int MAX_CONNECTIONS_LIMIT = 256;
    private static final int MAX_TIMEOUT_MILLIS = 60_000;

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int database;
    private final int commandTimeoutMillis;
    private final int connectTimeoutMillis;
    private final int maxConnections;
    private final int maxPendingCommands;
    private final long reconnectInitialDelayMillis;
    private final long reconnectMaxDelayMillis;
    private final int ioThreads;

    private RedisClientOptions(Builder builder) {
        this.host = Checks.isNotBlank(builder.host, () -> new IllegalArgumentException("redisHost 不能为空"));
        this.port = Checks.inRange(
                builder.port,
                MIN_PORT,
                MAX_PORT,
                () -> new IllegalArgumentException("redisPort 必须在 1..65535 之间: " + builder.port));
        this.username = (builder.username == null || builder.username.isBlank()) ? null : builder.username.strip();
        this.password = (builder.password == null || builder.password.isEmpty()) ? null : builder.password;
        Checks.isTrue(
                builder.database >= 0,
                () -> new IllegalArgumentException("redisDatabase 不能为负数: " + builder.database));
        this.database = builder.database;
        this.commandTimeoutMillis = Checks.inRange(
                builder.commandTimeoutMillis,
                1,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "commandTimeoutMillis 必须在 1.." + MAX_TIMEOUT_MILLIS + " 之间: " + builder.commandTimeoutMillis));
        this.connectTimeoutMillis = Checks.inRange(
                builder.connectTimeoutMillis,
                1,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "connectTimeoutMillis 必须在 1.." + MAX_TIMEOUT_MILLIS + " 之间: " + builder.connectTimeoutMillis));
        this.maxConnections = Checks.inRange(
                builder.maxConnections,
                1,
                MAX_CONNECTIONS_LIMIT,
                () -> new IllegalArgumentException(
                        "maxConnections 必须在 1.." + MAX_CONNECTIONS_LIMIT + " 之间: " + builder.maxConnections));
        this.maxPendingCommands = Checks.isPositive(
                builder.maxPendingCommands,
                () -> new IllegalArgumentException("maxPendingCommands 必须大于 0: " + builder.maxPendingCommands));
        Checks.isTrue(
                builder.reconnectInitialDelayMillis > 0L,
                () -> new IllegalArgumentException("reconnectInitialDelayMillis 必须大于 0"));
        Checks.isTrue(
                builder.reconnectMaxDelayMillis >= builder.reconnectInitialDelayMillis,
                () -> new IllegalArgumentException("reconnectMaxDelayMillis 不能小于 reconnectInitialDelayMillis"));
        this.reconnectInitialDelayMillis = builder.reconnectInitialDelayMillis;
        this.reconnectMaxDelayMillis = builder.reconnectMaxDelayMillis;
        this.ioThreads = Checks.isPositive(
                builder.ioThreads,
                () -> new IllegalArgumentException("ioThreads 必须大于 0: " + builder.ioThreads));
    }

    public static Builder builder() {
        return new Builder();
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    public boolean hasAuth() {
        return password != null;
    }

    public int database() {
        return database;
    }

    public int commandTimeoutMillis() {
        return commandTimeoutMillis;
    }

    public int connectTimeoutMillis() {
        return connectTimeoutMillis;
    }

    public int maxConnections() {
        return maxConnections;
    }

    public int maxPendingCommands() {
        return maxPendingCommands;
    }

    public long reconnectInitialDelayMillis() {
        return reconnectInitialDelayMillis;
    }

    public long reconnectMaxDelayMillis() {
        return reconnectMaxDelayMillis;
    }

    public int ioThreads() {
        return ioThreads;
    }

    /** {@link RedisClientOptions} 链式构建器。 */
    public static final class Builder {

        private String host = DEFAULT_HOST;
        private int port = DEFAULT_PORT;
        private String username;
        private String password;
        private int database = DEFAULT_DATABASE;
        private int commandTimeoutMillis = DEFAULT_COMMAND_TIMEOUT_MILLIS;
        private int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS;
        private int maxConnections = DEFAULT_MAX_CONNECTIONS;
        private int maxPendingCommands = DEFAULT_MAX_PENDING_COMMANDS;
        private long reconnectInitialDelayMillis = DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS;
        private long reconnectMaxDelayMillis = DEFAULT_RECONNECT_MAX_DELAY_MILLIS;
        private int ioThreads = DEFAULT_IO_THREADS;

        private Builder() {
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder database(int database) {
            this.database = database;
            return this;
        }

        public Builder commandTimeoutMillis(int commandTimeoutMillis) {
            this.commandTimeoutMillis = commandTimeoutMillis;
            return this;
        }

        public Builder connectTimeoutMillis(int connectTimeoutMillis) {
            this.connectTimeoutMillis = connectTimeoutMillis;
            return this;
        }

        public Builder maxConnections(int maxConnections) {
            this.maxConnections = maxConnections;
            return this;
        }

        public Builder maxPendingCommands(int maxPendingCommands) {
            this.maxPendingCommands = maxPendingCommands;
            return this;
        }

        public Builder reconnectInitialDelayMillis(long reconnectInitialDelayMillis) {
            this.reconnectInitialDelayMillis = reconnectInitialDelayMillis;
            return this;
        }

        public Builder reconnectMaxDelayMillis(long reconnectMaxDelayMillis) {
            this.reconnectMaxDelayMillis = reconnectMaxDelayMillis;
            return this;
        }

        public Builder ioThreads(int ioThreads) {
            this.ioThreads = ioThreads;
            return this;
        }

        public RedisClientOptions build() {
            return new RedisClientOptions(this);
        }
    }
}
