package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import io.lettuce.core.resource.ClientResources;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 基于 Lettuce（底层复用项目统一 Netty 4.1）的异步非阻塞 Redis 客户端门面：
 * <ul>
 *   <li>天然支持单机、TLS（{@code rediss://}）、Sentinel 与 Redis Cluster；</li>
 *   <li>单条多路复用连接承载所有并发异步命令（{@code ByteArrayCodec} 二进制安全），断线按配置自动重连，
 *       断连期间快速失败（{@code REJECT_COMMANDS}）确保限流/缓存毫秒级降级；</li>
 *   <li>{@link #evalShaOrLoad(String, String, List, List)} 优先 {@code EVALSHA} 并在 {@code NOSCRIPT} 时自动回退
 *       {@code EVAL} 重载；</li>
 *   <li>{@link #subscribe(String, Consumer)} 建立独立 Lettuce Pub/Sub 连接，支持自动断线重连与重订阅。</li>
 * </ul>
 */
public final class AsyncRedisClient implements AutoCloseable {

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final long SHUTDOWN_QUIET_PERIOD_MS = 0L;
    private static final long SHUTDOWN_TIMEOUT_MS = 250L;
    private static final String NOSCRIPT_PREFIX = "NOSCRIPT";

    private final RedisClientOptions options;
    private final ClientResources clientResources;
    private final RedisClient standaloneClient;
    private final RedisClusterClient clusterClient;
    private final AbstractRedisClient lettuceClient;

    private final Object connectionLock = new Object();
    private CompletableFuture<StatefulConnection<byte[], byte[]>> connectionFuture;
    private final Set<Subscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, String> scriptShaCache = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 使用全局共享 {@link ClientResources} 创建异步 Redis 客户端。 */
    public AsyncRedisClient(RedisClientOptions options) {
        this(options, SharedRedisClientRegistry.sharedClientResources());
    }

    /** 使用指定共享 {@link ClientResources} 创建异步 Redis 客户端（关闭客户端时不关闭外部资源）。 */
    public AsyncRedisClient(RedisClientOptions options, ClientResources clientResources) {
        this.options = Checks.isNotNull(options, () -> new IllegalArgumentException("options 不能为空"));
        this.clientResources = Checks.isNotNull(
                clientResources, () -> new IllegalArgumentException("clientResources 不能为空"));
        SocketOptions socketOptions = SocketOptions.builder()
                .connectTimeout(Duration.ofMillis(options.connectTimeoutMillis()))
                .keepAlive(true)
                .tcpNoDelay(true)
                .build();
        TimeoutOptions timeoutOptions = TimeoutOptions.enabled(Duration.ofMillis(options.commandTimeoutMillis()));

        if (options.isCluster()) {
            RedisClusterClient cluster = RedisClusterClient.create(clientResources, options.toClusterUris());
            cluster.setOptions(ClusterClientOptions.builder()
                    .socketOptions(socketOptions)
                    .timeoutOptions(timeoutOptions)
                    .autoReconnect(true)
                    .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                    .build());
            this.standaloneClient = null;
            this.clusterClient = cluster;
            this.lettuceClient = cluster;
        } else {
            RedisClient standalone = RedisClient.create(clientResources, options.toRedisUri());
            standalone.setOptions(ClientOptions.builder()
                    .socketOptions(socketOptions)
                    .timeoutOptions(timeoutOptions)
                    .autoReconnect(true)
                    .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                    .build());
            this.standaloneClient = standalone;
            this.clusterClient = null;
            this.lettuceClient = standalone;
        }
    }

    /**
     * 优先通过 {@code EVALSHA} 执行 Lua 脚本；若 Redis 返回 {@code NOSCRIPT}，
     * 自动无缝回退 {@code EVAL} 执行并在服务端重新缓存该脚本。
     */
    public CompletableFuture<List<Object>> evalShaOrLoad(
            String sha1,
            String script,
            List<String> keys,
            List<String> args) {
        Checks.isNotBlank(script, () -> new IllegalArgumentException("Lua 脚本不能为空"));
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
        }
        String resolvedSha = (sha1 != null && !sha1.isBlank())
                ? sha1.strip()
                : scriptShaCache.computeIfAbsent(script, AsyncRedisClient::sha1Hex);
        byte[][] encodedKeys = encodeStringArray(keys, "Redis Lua key 不能为 null");
        byte[][] encodedArgs = encodeStringArray(args, "Redis Lua arg 不能为 null");

        return executeOnCommands(commands -> commands.<List<Object>>evalsha(
                        resolvedSha, ScriptOutputType.MULTI, encodedKeys, encodedArgs))
                .handle((value, error) -> {
                    if (error == null) {
                        return CompletableFuture.completedFuture(normalizeScriptResult(value));
                    }
                    Throwable cause = unwrap(error);
                    if (isNoScriptError(cause)) {
                        return executeOnCommands(commands -> commands.<List<Object>>eval(
                                script, ScriptOutputType.MULTI, encodedKeys, encodedArgs))
                                .thenApply(AsyncRedisClient::normalizeScriptResult);
                    }
                    return CompletableFuture.<List<Object>>failedFuture(translateException(cause));
                })
                .thenCompose(stage -> stage);
    }

    /** 二进制安全读取键对应字节数组；键不存在时返回 {@code null}。 */
    public CompletableFuture<byte[]> getBytes(String key) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        return executeOnCommands(commands -> commands.get(utf8Bytes(key)));
    }

    /** 二进制安全写入键值并设置秒级 TTL（{@code SETEX key ttlSeconds value}）。 */
    public CompletableFuture<Boolean> setExBytes(String key, int ttlSeconds, byte[] value) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        Checks.isPositive(ttlSeconds, () -> new IllegalArgumentException("ttlSeconds 必须大于 0: " + ttlSeconds));
        Checks.isNotNull(value, () -> new IllegalArgumentException("value 不能为 null"));
        return executeOnCommands(commands -> commands.setex(utf8Bytes(key), ttlSeconds, value))
                .thenApply(resp -> "OK".equalsIgnoreCase(resp));
    }

    /** 删除指定键，返回实际删除的键数量。 */
    public CompletableFuture<Long> del(String key) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        return executeOnCommands(commands -> commands.del(utf8Bytes(key)));
    }

    /** 向指定 Pub/Sub 频道发布消息，返回接收到该消息的订阅者数量。 */
    public CompletableFuture<Long> publish(String channel, String message) {
        Checks.isNotBlank(channel, () -> new IllegalArgumentException("Redis Pub/Sub channel 不能为空"));
        Checks.isNotNull(message, () -> new IllegalArgumentException("Redis Pub/Sub message 不能为 null"));
        return executeOnCommands(commands -> commands.publish(utf8Bytes(channel), utf8Bytes(message)));
    }

    /** 建立独立 Lettuce Pub/Sub 长连接并订阅指定频道（内置断线自动重连与重订阅）。 */
    public CompletableFuture<Subscription> subscribe(String channel, Consumer<String> onMessage) {
        Checks.isNotBlank(channel, () -> new IllegalArgumentException("Redis Pub/Sub channel 不能为空"));
        Checks.isNotNull(onMessage, () -> new IllegalArgumentException("Redis Pub/Sub onMessage 不能为空"));
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
        }
        String normalizedChannel = channel.strip();
        CompletableFuture<StatefulRedisPubSubConnection<String, String>> pubSubFuture = openPubSubConnectionAsync();
        return pubSubFuture.thenCompose(conn -> {
            if (closed.get()) {
                conn.closeAsync();
                return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
            }
            conn.setTimeout(Duration.ofMillis(options.commandTimeoutMillis()));
            conn.addListener(new RedisPubSubAdapter<>() {
                @Override
                public void message(String ch, String message) {
                    if (normalizedChannel.equals(ch) && message != null) {
                        onMessage.accept(message);
                    }
                }
            });
            AtomicReference<Subscription> holder = new AtomicReference<>();
            Subscription subscription = new Subscription(normalizedChannel, conn, () -> {
                Subscription current = holder.get();
                if (current != null) {
                    subscriptions.remove(current);
                }
            });
            holder.set(subscription);
            subscriptions.add(subscription);
            return conn.async().subscribe(normalizedChannel).toCompletableFuture()
                    .handle((ignored, error) -> {
                        if (error != null) {
                            subscription.close();
                            throw translateException(error);
                        }
                        if (closed.get()) {
                            subscription.close();
                            throw new RedisException("Redis 客户端已关闭");
                        }
                        return subscription;
                    });
        }).handle((subscription, error) -> {
            if (error != null) {
                throw translateException(error);
            }
            return subscription;
        });
    }

    /** 发送 {@code PING} 探测连通性。 */
    public CompletableFuture<String> ping() {
        return executeOnCommands(RedisClusterAsyncCommands::ping);
    }

    public RedisClientOptions options() {
        return options;
    }

    public ClientResources clientResources() {
        return clientResources;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** 计算 Lua 脚本的 40 位小写十六进制 SHA-1 摘要（与 Redis {@code SCRIPT LOAD} 一致）。 */
    public static String sha1Hex(String script) {
        Checks.isNotNull(script, () -> new IllegalArgumentException("script 不能为 null"));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(script.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = HEX_DIGITS[v >>> 4];
                hex[i * 2 + 1] = HEX_DIGITS[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-1 摘要算法", ex);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (Subscription subscription : new ArrayList<>(subscriptions)) {
            subscription.close();
        }
        subscriptions.clear();

        CompletableFuture<StatefulConnection<byte[], byte[]>> pending;
        synchronized (connectionLock) {
            pending = this.connectionFuture;
            this.connectionFuture = null;
        }
        if (pending != null) {
            pending.whenComplete((conn, err) -> {
                if (conn != null) {
                    try {
                        conn.close();
                    } catch (RuntimeException ignored) {
                        // 关闭清理阶段忽略残留异常
                    }
                }
            });
            if (pending.isDone() && !pending.isCompletedExceptionally()) {
                StatefulConnection<byte[], byte[]> conn = pending.getNow(null);
                if (conn != null) {
                    try {
                        conn.close();
                    } catch (RuntimeException ignored) {
                        // 关闭清理阶段忽略残留异常
                    }
                }
            }
        }
        lettuceClient.shutdown(SHUTDOWN_QUIET_PERIOD_MS, SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /** 活跃 Pub/Sub 频道订阅句柄。 */
    public static final class Subscription implements AutoCloseable {

        private final String channel;
        private final StatefulRedisPubSubConnection<String, String> connection;
        private final Runnable onClose;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Subscription(
                String channel,
                StatefulRedisPubSubConnection<String, String> connection,
                Runnable onClose) {
            this.channel = channel;
            this.connection = connection;
            this.onClose = onClose;
        }

        public String channel() {
            return channel;
        }

        public boolean isConnected() {
            return !closed.get() && connection.isOpen();
        }

        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                connection.close();
            } catch (RuntimeException ignored) {
                // 关闭清理阶段忽略残留异常
            } finally {
                onClose.run();
            }
        }
    }

    private <T> CompletableFuture<T> executeOnCommands(
            Function<RedisClusterAsyncCommands<byte[], byte[]>, RedisFuture<T>> action) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
        }
        return ensureConnectionAsync().thenCompose(conn -> {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
            }
            try {
                RedisFuture<T> future = action.apply(commandsOf(conn));
                return future.toCompletableFuture();
            } catch (RuntimeException ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }).handle((result, error) -> {
            if (error != null) {
                throw translateException(error);
            }
            return result;
        });
    }

    private CompletableFuture<StatefulConnection<byte[], byte[]>> ensureConnectionAsync() {
        synchronized (connectionLock) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
            }
            if (connectionFuture != null) {
                if (!connectionFuture.isDone()) {
                    return connectionFuture;
                }
                if (!connectionFuture.isCompletedExceptionally()) {
                    StatefulConnection<byte[], byte[]> existing = connectionFuture.getNow(null);
                    if (existing != null && existing.isOpen()) {
                        return connectionFuture;
                    }
                    // 已建立的 Lettuce 连接在 autoReconnect 恢复期间仍由 Lettuce 托管，直接复用
                    if (existing != null) {
                        return connectionFuture;
                    }
                }
                connectionFuture = null;
            }
            CompletableFuture<StatefulConnection<byte[], byte[]>> created = openDataConnectionAsync();
            connectionFuture = created;
            created.whenComplete((conn, error) -> {
                if (error != null) {
                    synchronized (connectionLock) {
                        if (connectionFuture == created) {
                            connectionFuture = null;
                        }
                    }
                    return;
                }
                if (conn != null) {
                    conn.setTimeout(Duration.ofMillis(options.commandTimeoutMillis()));
                    if (closed.get()) {
                        conn.closeAsync();
                    }
                }
            });
            return created;
        }
    }

    private CompletableFuture<StatefulConnection<byte[], byte[]>> openDataConnectionAsync() {
        if (clusterClient != null) {
            return clusterClient.connectAsync(ByteArrayCodec.INSTANCE)
                    .thenApply(conn -> conn);
        }
        return standaloneClient.connectAsync(ByteArrayCodec.INSTANCE, options.toRedisUri())
                .toCompletableFuture()
                .thenApply(conn -> conn);
    }

    private CompletableFuture<StatefulRedisPubSubConnection<String, String>> openPubSubConnectionAsync() {
        if (clusterClient != null) {
            return clusterClient.connectPubSubAsync(StringCodec.UTF8)
                    .thenApply(conn -> conn);
        }
        return standaloneClient.connectPubSubAsync(StringCodec.UTF8, options.toRedisUri())
                .toCompletableFuture();
    }

    @SuppressWarnings("unchecked")
    private static RedisClusterAsyncCommands<byte[], byte[]> commandsOf(StatefulConnection<byte[], byte[]> conn) {
        if (conn instanceof StatefulRedisConnection<?, ?> standalone) {
            return ((StatefulRedisConnection<byte[], byte[]>) standalone).async();
        }
        if (conn instanceof StatefulRedisClusterConnection<?, ?> cluster) {
            return ((StatefulRedisClusterConnection<byte[], byte[]>) cluster).async();
        }
        throw new IllegalStateException("不支持的 Lettuce 连接类型: " + conn.getClass().getName());
    }

    private static List<Object> normalizeScriptResult(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> list) {
            List<Object> normalized = new ArrayList<>(list.size());
            for (Object item : list) {
                normalized.add(normalizeScriptElement(item));
            }
            return normalized;
        }
        return List.of(normalizeScriptElement(raw));
    }

    private static Object normalizeScriptElement(Object item) {
        if (item instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        if (item instanceof List<?> nested) {
            return normalizeScriptResult(nested);
        }
        return item;
    }

    private static byte[][] encodeStringArray(List<String> values, String nullMessage) {
        if (values == null || values.isEmpty()) {
            return new byte[0][];
        }
        byte[][] encoded = new byte[values.size()][];
        for (int i = 0; i < values.size(); i++) {
            String item = Checks.isNotNull(values.get(i), () -> new IllegalArgumentException(nullMessage));
            encoded[i] = utf8Bytes(item);
        }
        return encoded;
    }

    private static byte[] utf8Bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isNoScriptError(Throwable cause) {
        if (cause instanceof RedisNoScriptException) {
            return true;
        }
        if (cause instanceof RedisException redisEx && redisEx.isNoScript()) {
            return true;
        }
        String msg = cause == null ? null : cause.getMessage();
        return msg != null && msg.startsWith(NOSCRIPT_PREFIX);
    }

    private static RedisException translateException(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof RedisException redisEx) {
            return redisEx;
        }
        if (cause instanceof RedisCommandTimeoutException || cause instanceof TimeoutException) {
            return RedisException.timeout(cause.getMessage(), cause);
        }
        if (cause instanceof RedisNoScriptException || cause instanceof RedisCommandExecutionException) {
            return RedisException.serverError(cause.getMessage(), cause);
        }
        String message = cause == null ? "Redis 调用失败" : cause.getMessage();
        return new RedisException(message == null ? cause.getClass().getSimpleName() : message, cause);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
