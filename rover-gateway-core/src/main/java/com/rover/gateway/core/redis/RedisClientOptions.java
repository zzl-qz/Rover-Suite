package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import com.rover.common.util.HostPort;
import io.lettuce.core.RedisURI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * {@link AsyncRedisClient} 不可变连接与超时配置：
 * 100% 兼容经典 {@code host}/{@code port}/{@code username}/{@code password}/{@code database} 构建方式，
 * 同时支持 {@code uri}（{@code redis://} / {@code rediss://} / {@code redis-sentinel://}）、{@code tls}、
 * {@code sentinelMasterId} 与 {@code clusterNodes}（Redis Cluster）。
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
    private static final String SCHEME_DELIMITER = "://";
    private static final String SENTINEL_SCHEME_PREFIX = "redis-sentinel://";

    private final String uri;
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int database;
    private final boolean tls;
    private final String sentinelMasterId;
    private final List<String> clusterNodes;
    private final int commandTimeoutMillis;
    private final int connectTimeoutMillis;
    private final int maxConnections;
    private final int maxPendingCommands;
    private final long reconnectInitialDelayMillis;
    private final long reconnectMaxDelayMillis;
    private final int ioThreads;

    private RedisClientOptions(Builder builder) {
        this.uri = blankToNull(builder.uri);
        this.host = Checks.isNotBlank(builder.host, () -> new IllegalArgumentException("redisHost 不能为空"));
        this.port = Checks.inRange(
                builder.port,
                MIN_PORT,
                MAX_PORT,
                () -> new IllegalArgumentException("redisPort 必须在 1..65535 之间: " + builder.port));
        this.username = blankToNull(builder.username);
        this.password = (builder.password == null || builder.password.isEmpty()) ? null : builder.password;
        Checks.isTrue(
                builder.database >= 0,
                () -> new IllegalArgumentException("redisDatabase 不能为负数: " + builder.database));
        this.database = builder.database;
        this.tls = builder.tls;
        this.sentinelMasterId = blankToNull(builder.sentinelMasterId);
        this.clusterNodes = normalizeClusterNodes(builder.clusterNodes);
        this.commandTimeoutMillis = Checks.inRange(
                builder.commandTimeoutMillis,
                1,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "commandTimeoutMillis 必须在 1.." + MAX_TIMEOUT_MILLIS + " 之间: "
                                + builder.commandTimeoutMillis));
        this.connectTimeoutMillis = Checks.inRange(
                builder.connectTimeoutMillis,
                1,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "connectTimeoutMillis 必须在 1.." + MAX_TIMEOUT_MILLIS + " 之间: "
                                + builder.connectTimeoutMillis));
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

        // 构造期即验证 URI / 集群节点格式，确保非法配置在启动/路由发布阶段快速失败。
        if (isCluster()) {
            toClusterUris();
        } else {
            toRedisUri();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public String uri() {
        return uri;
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

    public boolean tls() {
        return tls;
    }

    public String sentinelMasterId() {
        return sentinelMasterId;
    }

    public List<String> clusterNodes() {
        return clusterNodes;
    }

    public boolean isCluster() {
        return !clusterNodes.isEmpty();
    }

    public boolean isSentinel() {
        return sentinelMasterId != null
                || (uri != null && uri.regionMatches(true, 0, SENTINEL_SCHEME_PREFIX, 0,
                        SENTINEL_SCHEME_PREFIX.length()));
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

    /** 构造单机或 Sentinel 模式的 Lettuce {@link RedisURI}。 */
    public RedisURI toRedisUri() {
        Duration timeout = Duration.ofMillis(commandTimeoutMillis);
        if (uri != null) {
            RedisURI parsed = RedisURI.create(uri);
            if (tls) {
                parsed.setSsl(true);
            }
            parsed.setTimeout(timeout);
            return parsed;
        }
        RedisURI.Builder uriBuilder = sentinelMasterId != null
                ? RedisURI.Builder.sentinel(host, port, sentinelMasterId)
                : RedisURI.Builder.redis(host, port);
        uriBuilder.withDatabase(database)
                .withSsl(tls)
                .withTimeout(timeout);
        applyAuth(uriBuilder, username, password);
        return uriBuilder.build();
    }

    /** 构造 Redis Cluster 模式的种子节点 {@link RedisURI} 列表。 */
    public List<RedisURI> toClusterUris() {
        Checks.isTrue(!clusterNodes.isEmpty(), () -> new IllegalStateException("clusterNodes 不能为空"));
        Duration timeout = Duration.ofMillis(commandTimeoutMillis);
        List<RedisURI> uris = new ArrayList<>(clusterNodes.size());
        for (String node : clusterNodes) {
            if (node.contains(SCHEME_DELIMITER)) {
                RedisURI parsed = RedisURI.create(node);
                if (tls) {
                    parsed.setSsl(true);
                }
                parsed.setTimeout(timeout);
                uris.add(parsed);
            } else {
                HostPort hostPort = HostPort.require(node, "redisClusterNodes");
                RedisURI.Builder uriBuilder = RedisURI.Builder.redis(hostPort.host(), hostPort.port())
                        .withSsl(tls)
                        .withTimeout(timeout);
                applyAuth(uriBuilder, username, password);
                uris.add(uriBuilder.build());
            }
        }
        return List.copyOf(uris);
    }

    /** 返回脱敏展示目标（不含密码），用于日志与异常消息。 */
    public String displayTarget() {
        if (isCluster()) {
            return "cluster" + clusterNodes;
        }
        if (uri != null) {
            RedisURI parsed = RedisURI.create(uri);
            return (parsed.isSsl() ? "rediss://" : "redis://")
                    + (parsed.getHost() == null ? "sentinel" : parsed.getHost() + ":" + parsed.getPort())
                    + "/" + parsed.getDatabase();
        }
        return (tls ? "rediss://" : "redis://") + host + ":" + port + "/" + database;
    }

    private static void applyAuth(RedisURI.Builder builder, String username, String password) {
        if (password == null) {
            return;
        }
        if (username != null) {
            builder.withAuthentication(username, password.toCharArray());
        } else {
            builder.withPassword(password.toCharArray());
        }
    }

    private static List<String> normalizeClusterNodes(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(raw.size());
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                normalized.add(item.strip());
            }
        }
        return normalized.isEmpty() ? List.of() : List.copyOf(normalized);
    }

    private static String blankToNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.strip();
    }

    /** {@link RedisClientOptions} 链式构建器。 */
    public static final class Builder {

        private String uri;
        private String host = DEFAULT_HOST;
        private int port = DEFAULT_PORT;
        private String username;
        private String password;
        private int database = DEFAULT_DATABASE;
        private boolean tls = false;
        private String sentinelMasterId;
        private List<String> clusterNodes = List.of();
        private int commandTimeoutMillis = DEFAULT_COMMAND_TIMEOUT_MILLIS;
        private int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS;
        private int maxConnections = DEFAULT_MAX_CONNECTIONS;
        private int maxPendingCommands = DEFAULT_MAX_PENDING_COMMANDS;
        private long reconnectInitialDelayMillis = DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS;
        private long reconnectMaxDelayMillis = DEFAULT_RECONNECT_MAX_DELAY_MILLIS;
        private int ioThreads = DEFAULT_IO_THREADS;

        private Builder() {
        }

        public Builder uri(String uri) {
            this.uri = uri;
            return this;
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

        public Builder tls(boolean tls) {
            this.tls = tls;
            return this;
        }

        public Builder sentinelMasterId(String sentinelMasterId) {
            this.sentinelMasterId = sentinelMasterId;
            return this;
        }

        public Builder clusterNodes(Collection<String> clusterNodes) {
            this.clusterNodes = clusterNodes == null ? List.of() : new ArrayList<>(clusterNodes);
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
