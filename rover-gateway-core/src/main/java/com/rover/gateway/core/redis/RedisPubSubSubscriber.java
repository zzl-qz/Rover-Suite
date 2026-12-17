package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * 独立 Netty 连接实现的 Redis Pub/Sub 订阅器：
 * 支持 {@code AUTH}/{@code SELECT} 握手、多频道订阅、断线指数退避自动重连与自动重订阅，
 * 供 Phase 2 多节点配置实时广播直接复用。
 */
@Slf4j
public final class RedisPubSubSubscriber implements AutoCloseable {

    private static final String KIND_SUBSCRIBE = "subscribe";
    private static final String KIND_UNSUBSCRIBE = "unsubscribe";
    private static final String KIND_MESSAGE = "message";
    private static final int MIN_PUBSUB_FRAME_ELEMENTS = 3;

    private final RedisClientOptions options;
    private final EventLoop eventLoop;
    private final Class<? extends Channel> channelClass;
    private final Runnable onCloseCallback;
    private final Map<String, CopyOnWriteArrayList<Consumer<String>>> listeners = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<RedisPubSubSubscriber> initialReady = new CompletableFuture<>();

    private volatile Channel channel;
    private volatile boolean connected;
    private volatile ScheduledFuture<?> reconnectTask;
    private long currentBackoffMillis;

    RedisPubSubSubscriber(
            RedisClientOptions options,
            EventLoop eventLoop,
            Class<? extends Channel> channelClass,
            String initialChannel,
            Consumer<String> initialListener,
            Runnable onCloseCallback) {
        this.options = options;
        this.eventLoop = eventLoop;
        this.channelClass = channelClass;
        this.onCloseCallback = onCloseCallback;
        this.currentBackoffMillis = options.reconnectInitialDelayMillis();
        String normalizedChannel = Checks.isNotBlank(
                initialChannel, () -> new IllegalArgumentException("订阅频道不能为空"));
        Checks.isNotNull(initialListener, () -> new IllegalArgumentException("消息回调不能为空"));
        this.listeners.computeIfAbsent(normalizedChannel, ignored -> new CopyOnWriteArrayList<>())
                .add(initialListener);
    }

    /** 发起首次异步连接与订阅，待收到首条 {@code subscribe} 确认帧后完成。 */
    CompletableFuture<RedisPubSubSubscriber> start() {
        connectNow(true);
        return initialReady;
    }

    /** 在同一订阅连接上追加监听额外频道或为现有频道追加监听器。 */
    public void addChannelListener(String channelName, Consumer<String> listener) {
        Checks.isTrue(!closed.get(), () -> new RedisException("Redis Pub/Sub 订阅器已关闭"));
        String normalized = Checks.isNotBlank(channelName, () -> new IllegalArgumentException("订阅频道不能为空"));
        Checks.isNotNull(listener, () -> new IllegalArgumentException("消息回调不能为空"));
        boolean isNewChannel = !listeners.containsKey(normalized);
        listeners.computeIfAbsent(normalized, ignored -> new CopyOnWriteArrayList<>()).add(listener);
        Channel ch = this.channel;
        if (isNewChannel && connected && ch != null && ch.isActive()) {
            ch.writeAndFlush(RespCodec.encodeStringCommand(ch.alloc(), "SUBSCRIBE", normalized));
        }
    }

    /** 取消订阅指定频道。 */
    public void unsubscribe(String channelName) {
        if (channelName == null || channelName.isBlank()) {
            return;
        }
        String normalized = channelName.strip();
        listeners.remove(normalized);
        Channel ch = this.channel;
        if (connected && ch != null && ch.isActive()) {
            ch.writeAndFlush(RespCodec.encodeStringCommand(ch.alloc(), "UNSUBSCRIBE", normalized));
        }
    }

    /** 当前是否已建立连接并处于订阅态。 */
    public boolean isConnected() {
        return connected && !closed.get();
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected = false;
        ScheduledFuture<?> task = this.reconnectTask;
        if (task != null) {
            task.cancel(false);
        }
        if (!initialReady.isDone()) {
            initialReady.completeExceptionally(new RedisException("Redis Pub/Sub 订阅器已关闭"));
        }
        Channel ch = this.channel;
        if (ch != null && ch.isOpen()) {
            ch.close();
        }
        listeners.clear();
        if (onCloseCallback != null) {
            onCloseCallback.run();
        }
    }

    private void connectNow(boolean isInitialAttempt) {
        if (closed.get()) {
            return;
        }
        Bootstrap bootstrap = new Bootstrap()
                .group(eventLoop)
                .channel(channelClass)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, options.connectTimeoutMillis())
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("resp-decoder", new RespCodec.Decoder());
                        ch.pipeline().addLast("pubsub-handler", new SubscriberHandler(isInitialAttempt));
                    }
                });

        bootstrap.connect(options.host(), options.port()).addListener((ChannelFutureListener) future -> {
            if (closed.get()) {
                if (future.isSuccess()) {
                    future.channel().close();
                }
                return;
            }
            if (!future.isSuccess()) {
                Throwable cause = future.cause();
                if (isInitialAttempt && !initialReady.isDone()) {
                    initialReady.completeExceptionally(new RedisException(
                            "连接 Redis Pub/Sub 失败 (" + options.host() + ":" + options.port() + ")", cause));
                    close();
                } else {
                    scheduleReconnect();
                }
            }
        });
    }

    private void scheduleReconnect() {
        if (closed.get() || eventLoop.isShuttingDown()) {
            return;
        }
        long delay = currentBackoffMillis;
        currentBackoffMillis = Math.min(options.reconnectMaxDelayMillis(), Math.max(delay * 2L, delay));
        log.debug("Redis Pub/Sub 断线，将于 {} ms 后重连 ({}:{})", delay, options.host(), options.port());
        reconnectTask = eventLoop.schedule(() -> connectNow(false), delay, TimeUnit.MILLISECONDS);
    }

    private void dispatchMessage(String channelName, String payload) {
        CopyOnWriteArrayList<Consumer<String>> callbacks = listeners.get(channelName);
        if (callbacks == null || callbacks.isEmpty()) {
            return;
        }
        for (Consumer<String> callback : callbacks) {
            try {
                callback.accept(payload);
            } catch (Throwable ex) {
                log.warn("Redis Pub/Sub 频道 '{}' 消费回调异常: {}", channelName, ex.getMessage(), ex);
            }
        }
    }

    private enum HandshakeState {
        AUTH_SENT,
        SELECT_SENT,
        SUBSCRIBED
    }

    private final class SubscriberHandler extends SimpleChannelInboundHandler<RespValue> {

        private final boolean initialAttempt;
        private HandshakeState state;

        private SubscriberHandler(boolean initialAttempt) {
            this.initialAttempt = initialAttempt;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            if (closed.get()) {
                ctx.close();
                return;
            }
            channel = ctx.channel();
            if (options.hasAuth()) {
                state = HandshakeState.AUTH_SENT;
                ByteBuf auth = options.username() != null
                        ? RespCodec.encodeStringCommand(ctx.alloc(), "AUTH", options.username(), options.password())
                        : RespCodec.encodeStringCommand(ctx.alloc(), "AUTH", options.password());
                ctx.writeAndFlush(auth);
                return;
            }
            if (options.database() > 0) {
                state = HandshakeState.SELECT_SENT;
                ctx.writeAndFlush(RespCodec.encodeStringCommand(
                        ctx.alloc(), "SELECT", Integer.toString(options.database())));
                return;
            }
            sendSubscribeAll(ctx);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, RespValue msg) {
            if (state == HandshakeState.AUTH_SENT) {
                if (msg.isError()) {
                    handleHandshakeFailure(ctx, "Redis Pub/Sub AUTH 失败: " + msg.asString());
                    return;
                }
                if (options.database() > 0) {
                    state = HandshakeState.SELECT_SENT;
                    ctx.writeAndFlush(RespCodec.encodeStringCommand(
                            ctx.alloc(), "SELECT", Integer.toString(options.database())));
                    return;
                }
                sendSubscribeAll(ctx);
                return;
            }
            if (state == HandshakeState.SELECT_SENT) {
                if (msg.isError()) {
                    handleHandshakeFailure(ctx, "Redis Pub/Sub SELECT 失败: " + msg.asString());
                    return;
                }
                sendSubscribeAll(ctx);
                return;
            }
            handlePubSubFrame(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            connected = false;
            if (closed.get()) {
                return;
            }
            if (initialAttempt && !initialReady.isDone()) {
                initialReady.completeExceptionally(new RedisException(
                        "Redis Pub/Sub 首次订阅完成前连接断开 (" + options.host() + ":" + options.port() + ")"));
                close();
                return;
            }
            scheduleReconnect();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("Redis Pub/Sub 连接异常: {}", cause.getMessage());
            ctx.close();
        }

        private void sendSubscribeAll(ChannelHandlerContext ctx) {
            state = HandshakeState.SUBSCRIBED;
            List<String> channels = new ArrayList<>(listeners.keySet());
            if (channels.isEmpty()) {
                connected = true;
                currentBackoffMillis = options.reconnectInitialDelayMillis();
                initialReady.complete(RedisPubSubSubscriber.this);
                return;
            }
            String[] cmd = new String[channels.size() + 1];
            cmd[0] = "SUBSCRIBE";
            for (int i = 0; i < channels.size(); i++) {
                cmd[i + 1] = channels.get(i);
            }
            ctx.writeAndFlush(RespCodec.encodeStringCommand(ctx.alloc(), cmd));
        }

        private void handleHandshakeFailure(ChannelHandlerContext ctx, String message) {
            RedisException error = RedisException.serverError(message);
            if (!initialReady.isDone()) {
                initialReady.completeExceptionally(error);
                close();
            }
            ctx.close();
        }

        private void handlePubSubFrame(RespValue frame) {
            if (!(frame instanceof RespValue.ArrayValue array) || array.isNull()) {
                return;
            }
            List<RespValue> elements = array.elements();
            if (elements.size() < MIN_PUBSUB_FRAME_ELEMENTS) {
                return;
            }
            String kindRaw = elements.get(0).asString();
            if (kindRaw == null) {
                return;
            }
            String kind = kindRaw.toLowerCase(Locale.ROOT);
            if (KIND_SUBSCRIBE.equals(kind)) {
                connected = true;
                currentBackoffMillis = options.reconnectInitialDelayMillis();
                initialReady.complete(RedisPubSubSubscriber.this);
            } else if (KIND_MESSAGE.equals(kind)) {
                String chName = elements.get(1).asString();
                String payload = elements.get(2).asString();
                if (chName != null && payload != null) {
                    dispatchMessage(chName, payload);
                }
            } else if (KIND_UNSUBSCRIBE.equals(kind)) {
                log.debug("Redis Pub/Sub 已取消订阅频道: {}", elements.get(1).asString());
            }
        }
    }
}
