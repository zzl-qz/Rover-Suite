package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import com.rover.gateway.core.redis.RedisCommandConnection.PendingCommand;
import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 零外部依赖的纯 Netty 4.1 异步非阻塞 RESP2 Redis 客户端。
 *
 * <p>核心能力：
 * <ul>
 *   <li>有界非阻塞连接池 + EventLoop 定时任务命令超时 + 断线自动重建；</li>
 *   <li>支持 {@code AUTH [username] password}、{@code SELECT db} 与二进制安全 {@code byte[]}；</li>
 *   <li>{@link #evalShaOrLoad(String, String, List, List)} 自动缓存脚本并在 {@code NOSCRIPT} 时回退 {@code EVAL} 重载；</li>
 *   <li>{@link #getBytes}/{@link #setExBytes}/{@link #del} 供分布式缓存复用；</li>
 *   <li>{@link #publish}/{@link #subscribe} 供多节点配置实时同步复用。</li>
 * </ul>
 */
public final class AsyncRedisClient implements AutoCloseable {

    private static final byte[] CMD_PING = bytes("PING");
    private static final byte[] CMD_GET = bytes("GET");
    private static final byte[] CMD_SETEX = bytes("SETEX");
    private static final byte[] CMD_DEL = bytes("DEL");
    private static final byte[] CMD_PUBLISH = bytes("PUBLISH");
    private static final byte[] CMD_EVALSHA = bytes("EVALSHA");
    private static final byte[] CMD_EVAL = bytes("EVAL");
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final long SHUTDOWN_QUIET_PERIOD_MS = 0L;
    private static final long SHUTDOWN_TIMEOUT_MS = 500L;

    private final RedisClientOptions options;
    private final EventLoopGroup eventLoopGroup;
    private final Class<? extends Channel> clientChannelClass;
    private final boolean ownsEventLoopGroup;
    private final AtomicBoolean closed = new AtomicBoolean();

    private final Object poolLock = new Object();
    private final ArrayDeque<RedisCommandConnection> idleConnections = new ArrayDeque<>();
    private final ArrayDeque<PendingCommand> pendingWaiters = new ArrayDeque<>();
    private final Set<RedisCommandConnection> liveConnections = ConcurrentHashMap.newKeySet();
    private final Set<RedisPubSubSubscriber> subscribers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, String> scriptShaCache = new ConcurrentHashMap<>();
    private int totalConnections;

    private final RedisCommandConnection.PoolCallback poolCallback = new PoolCallbackImpl();

    /** 使用独立守护 EventLoopGroup 创建异步 Redis 客户端。 */
    public AsyncRedisClient(RedisClientOptions options) {
        this.options = Checks.isNotNull(options, () -> new IllegalArgumentException("options 不能为空"));
        IoTransport transport = IoTransport.current();
        this.eventLoopGroup = createOwnedGroup(transport, options.ioThreads());
        this.clientChannelClass = transport.clientChannelClass();
        this.ownsEventLoopGroup = true;
    }

    /** 复用外部 Netty {@link EventLoopGroup} 创建异步 Redis 客户端（关闭客户端时不会关闭外部线程组）。 */
    public AsyncRedisClient(RedisClientOptions options, EventLoopGroup externalGroup) {
        this.options = Checks.isNotNull(options, () -> new IllegalArgumentException("options 不能为空"));
        this.eventLoopGroup = Checks.isNotNull(externalGroup, () -> new IllegalArgumentException("eventLoopGroup 不能为空"));
        this.clientChannelClass = resolveChannelClass(externalGroup);
        this.ownsEventLoopGroup = false;
    }

    /** 发送原始二进制安全 Redis 命令并返回异步 RESP2 响应。 */
    public CompletableFuture<RespValue> execute(List<byte[]> args) {
        Checks.isTrue(args != null && !args.isEmpty(), () -> new IllegalArgumentException("Redis 命令参数不能为空"));
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
        }
        PendingCommand command = new PendingCommand(args);
        EventLoop timerLoop = eventLoopGroup.next();
        ScheduledFuture<?> timeoutFuture = timerLoop.schedule(
                () -> onCommandTimeout(command),
                options.commandTimeoutMillis(),
                TimeUnit.MILLISECONDS);
        command.attachTimeout(timeoutFuture);
        dispatch(command);
        return command.future;
    }

    /** 发送 UTF-8 字符串 Redis 命令并返回异步 RESP2 响应。 */
    public CompletableFuture<RespValue> executeStrings(String... args) {
        Checks.isTrue(args != null && args.length > 0, () -> new IllegalArgumentException("Redis 命令参数不能为空"));
        List<byte[]> encoded = new ArrayList<>(args.length);
        for (String arg : args) {
            Checks.isNotNull(arg, () -> new IllegalArgumentException("Redis 命令参数元素不能为 null"));
            encoded.add(bytes(arg));
        }
        return execute(encoded);
    }

    /**
     * 优先通过 {@code EVALSHA} 执行 Lua 脚本；若 Redis 返回 {@code NOSCRIPT}，
     * 自动无缝回退 {@code EVAL} 执行并在服务端重新缓存该脚本。
     */
    public CompletableFuture<RespValue> evalShaOrLoad(
            String sha1,
            String script,
            List<String> keys,
            List<String> args) {
        Checks.isNotBlank(script, () -> new IllegalArgumentException("Lua 脚本不能为空"));
        List<String> safeKeys = keys == null ? List.of() : keys;
        List<String> safeArgs = args == null ? List.of() : args;
        String resolvedSha = (sha1 != null && !sha1.isBlank())
                ? sha1.strip()
                : scriptShaCache.computeIfAbsent(script, AsyncRedisClient::sha1Hex);

        List<byte[]> evalShaCmd = buildEvalArgs(CMD_EVALSHA, bytes(resolvedSha), safeKeys, safeArgs);
        return execute(evalShaCmd).handle((value, error) -> {
            if (error == null) {
                return CompletableFuture.completedFuture(value);
            }
            Throwable cause = unwrap(error);
            if (cause instanceof RedisException redisEx && redisEx.isNoScript()) {
                List<byte[]> evalCmd = buildEvalArgs(CMD_EVAL, bytes(script), safeKeys, safeArgs);
                return execute(evalCmd);
            }
            return CompletableFuture.<RespValue>failedFuture(cause);
        }).thenCompose(stage -> stage);
    }

    /** 二进制安全读取键对应字节数组；键不存在时返回 {@code null}。 */
    public CompletableFuture<byte[]> getBytes(String key) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        return execute(List.of(CMD_GET, bytes(key))).thenApply(RespValue::asBytes);
    }

    /** 二进制安全写入键值并设置秒级 TTL（{@code SETEX key ttlSeconds value}）。 */
    public CompletableFuture<Boolean> setExBytes(String key, int ttlSeconds, byte[] value) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        Checks.isPositive(ttlSeconds, () -> new IllegalArgumentException("ttlSeconds 必须大于 0: " + ttlSeconds));
        Checks.isNotNull(value, () -> new IllegalArgumentException("value 不能为 null"));
        List<byte[]> cmd = List.of(CMD_SETEX, bytes(key), bytes(Integer.toString(ttlSeconds)), value);
        return execute(cmd).thenApply(resp -> "OK".equalsIgnoreCase(resp.asString()));
    }

    /** 删除指定键，返回实际删除的键数量。 */
    public CompletableFuture<Long> del(String key) {
        Checks.isNotBlank(key, () -> new IllegalArgumentException("Redis key 不能为空"));
        return execute(List.of(CMD_DEL, bytes(key))).thenApply(RespValue::asLong);
    }

    /** 向指定 Pub/Sub 频道发布消息，返回接收到该消息的订阅者数量。 */
    public CompletableFuture<Long> publish(String channel, String message) {
        Checks.isNotBlank(channel, () -> new IllegalArgumentException("Redis Pub/Sub channel 不能为空"));
        Checks.isNotNull(message, () -> new IllegalArgumentException("Redis Pub/Sub message 不能为 null"));
        return execute(List.of(CMD_PUBLISH, bytes(channel), bytes(message))).thenApply(RespValue::asLong);
    }

    /**
     * 建立独立订阅连接并订阅指定频道；断线后自动指数退避重连并自动重订阅。
     */
    public CompletableFuture<RedisPubSubSubscriber> subscribe(String channel, Consumer<String> onMessage) {
        Checks.isNotBlank(channel, () -> new IllegalArgumentException("Redis Pub/Sub channel 不能为空"));
        Checks.isNotNull(onMessage, () -> new IllegalArgumentException("Redis Pub/Sub onMessage 不能为空"));
        if (closed.get()) {
            return CompletableFuture.failedFuture(new RedisException("Redis 客户端已关闭"));
        }
        final RedisPubSubSubscriber[] holder = new RedisPubSubSubscriber[1];
        RedisPubSubSubscriber subscriber = new RedisPubSubSubscriber(
                options,
                eventLoopGroup.next(),
                clientChannelClass,
                channel,
                onMessage,
                () -> {
                    if (holder[0] != null) {
                        subscribers.remove(holder[0]);
                    }
                });
        holder[0] = subscriber;
        subscribers.add(subscriber);
        return subscriber.start();
    }

    /** 发送 {@code PING} 探测连通性。 */
    public CompletableFuture<String> ping() {
        return execute(List.of(CMD_PING)).thenApply(RespValue::asString);
    }

    public RedisClientOptions options() {
        return options;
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
        for (RedisPubSubSubscriber subscriber : new ArrayList<>(subscribers)) {
            subscriber.close();
        }
        subscribers.clear();

        List<PendingCommand> cancelledWaiters;
        synchronized (poolLock) {
            cancelledWaiters = new ArrayList<>(pendingWaiters);
            pendingWaiters.clear();
            idleConnections.clear();
        }
        for (PendingCommand waiter : cancelledWaiters) {
            waiter.fail(new RedisException("Redis 客户端已关闭"));
        }
        for (RedisCommandConnection conn : new ArrayList<>(liveConnections)) {
            conn.closeFromClient();
        }
        liveConnections.clear();

        if (ownsEventLoopGroup) {
            eventLoopGroup.shutdownGracefully(
                    SHUTDOWN_QUIET_PERIOD_MS, SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void dispatch(PendingCommand command) {
        if (closed.get()) {
            command.fail(new RedisException("Redis 客户端已关闭"));
            return;
        }
        RedisCommandConnection reusable = null;
        boolean shouldOpenNew = false;
        boolean queueFull = false;

        synchronized (poolLock) {
            if (closed.get()) {
                command.fail(new RedisException("Redis 客户端已关闭"));
                return;
            }
            while (!idleConnections.isEmpty()) {
                RedisCommandConnection candidate = idleConnections.pollFirst();
                if (candidate.isUsableIdle()) {
                    reusable = candidate;
                    break;
                }
            }
            if (reusable == null) {
                if (totalConnections < options.maxConnections()) {
                    totalConnections++;
                    shouldOpenNew = true;
                } else if (pendingWaiters.size() < options.maxPendingCommands()) {
                    pendingWaiters.addLast(command);
                } else {
                    queueFull = true;
                }
            }
        }

        if (reusable != null) {
            reusable.execute(command, true);
        } else if (shouldOpenNew) {
            openNewConnectionFor(command);
        } else if (queueFull) {
            command.fail(new RedisException(
                    "Redis 连接池等待队列已满 (maxPendingCommands=" + options.maxPendingCommands() + ")"));
        }
    }

    private void openNewConnectionFor(PendingCommand command) {
        RedisCommandConnection connection = new RedisCommandConnection(options, poolCallback, command);
        liveConnections.add(connection);
        if (closed.get()) {
            connection.closeFromClient();
            return;
        }
        Bootstrap bootstrap = new Bootstrap()
                .group(eventLoopGroup)
                .channel(clientChannelClass)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, options.connectTimeoutMillis())
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("resp-decoder", new RespCodec.Decoder());
                        ch.pipeline().addLast("redis-command-handler", connection);
                    }
                });

        ChannelFuture connectFuture = bootstrap.connect(options.host(), options.port());
        connection.attachChannel(connectFuture.channel());
        connectFuture.addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                connection.onConnectComplete(future.channel(), null);
            } else {
                connection.onConnectComplete(null, future.cause());
            }
        });
    }

    private void onCommandTimeout(PendingCommand command) {
        boolean timedOut = command.fail(RedisException.timeout(
                "Redis 命令超时 (" + options.commandTimeoutMillis() + "ms, "
                        + options.host() + ":" + options.port() + ")"));
        if (!timedOut) {
            return;
        }
        synchronized (poolLock) {
            pendingWaiters.remove(command);
        }
        RedisCommandConnection bound = command.boundConnection();
        if (bound != null) {
            bound.evictIfRunning(command);
        }
    }

    private PendingCommand pollNextLiveWaiterLocked() {
        while (!pendingWaiters.isEmpty()) {
            PendingCommand next = pendingWaiters.pollFirst();
            if (!next.isDone()) {
                return next;
            }
        }
        return null;
    }

    private final class PoolCallbackImpl implements RedisCommandConnection.PoolCallback {

        @Override
        public void onCommandCompleted(RedisCommandConnection connection) {
            PendingCommand nextWaiter = null;
            boolean closeConnection = false;
            synchronized (poolLock) {
                if (closed.get() || !connection.isUsableIdle()) {
                    closeConnection = true;
                } else {
                    nextWaiter = pollNextLiveWaiterLocked();
                    if (nextWaiter == null) {
                        idleConnections.addFirst(connection);
                    }
                }
            }
            if (closeConnection) {
                connection.closeFromClient();
            } else if (nextWaiter != null) {
                connection.execute(nextWaiter, true);
            }
        }

        @Override
        public void onConnectionClosed(RedisCommandConnection connection) {
            liveConnections.remove(connection);
            PendingCommand nextWaiter = null;
            synchronized (poolLock) {
                idleConnections.remove(connection);
                if (totalConnections > 0) {
                    totalConnections--;
                }
                if (!closed.get() && totalConnections < options.maxConnections()) {
                    nextWaiter = pollNextLiveWaiterLocked();
                    if (nextWaiter != null) {
                        totalConnections++;
                    }
                }
            }
            if (nextWaiter != null) {
                openNewConnectionFor(nextWaiter);
            }
        }

        @Override
        public void retryOnFreshConnection(PendingCommand command) {
            dispatch(command);
        }
    }

    private static List<byte[]> buildEvalArgs(
            byte[] evalOrShaCmd,
            byte[] scriptOrSha,
            List<String> keys,
            List<String> args) {
        List<byte[]> result = new ArrayList<>(3 + keys.size() + args.size());
        result.add(evalOrShaCmd);
        result.add(scriptOrSha);
        result.add(bytes(Integer.toString(keys.size())));
        for (String key : keys) {
            Checks.isNotNull(key, () -> new IllegalArgumentException("Redis Lua key 不能为 null"));
            result.add(bytes(key));
        }
        for (String arg : args) {
            Checks.isNotNull(arg, () -> new IllegalArgumentException("Redis Lua arg 不能为 null"));
            result.add(bytes(arg));
        }
        return result;
    }

    private static EventLoopGroup createOwnedGroup(IoTransport transport, int threads) {
        DefaultThreadFactory factory = new DefaultThreadFactory("rover-redis", true);
        return switch (transport) {
            case EPOLL -> new EpollEventLoopGroup(threads, factory);
            case KQUEUE -> new KQueueEventLoopGroup(threads, factory);
            case NIO -> new NioEventLoopGroup(threads, factory);
        };
    }

    private static Class<? extends Channel> resolveChannelClass(EventLoopGroup group) {
        if (group instanceof EpollEventLoopGroup) {
            return EpollSocketChannel.class;
        }
        if (group instanceof KQueueEventLoopGroup) {
            return KQueueSocketChannel.class;
        }
        return NioSocketChannel.class;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
