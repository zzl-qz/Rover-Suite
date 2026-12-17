package com.rover.gateway.core.redis;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 单条非阻塞 Netty RESP2 命令连接：负责 {@code AUTH}/{@code SELECT} 握手、单在途命令收发、
 * 超时驱逐与陈旧空闲连接自动回收。
 */
@Slf4j
final class RedisCommandConnection extends SimpleChannelInboundHandler<RespValue> {

    private enum State {
        CONNECTING,
        AUTH_SENT,
        SELECT_SENT,
        READY,
        CLOSED
    }

    /** 连接生命周期回调，由 {@link AsyncRedisClient} 连接池实现。 */
    interface PoolCallback {
        void onCommandCompleted(RedisCommandConnection connection);

        void onConnectionClosed(RedisCommandConnection connection);

        void retryOnFreshConnection(PendingCommand command);
    }

    private final RedisClientOptions options;
    private final PoolCallback poolCallback;
    private final AtomicReference<PendingCommand> inFlight = new AtomicReference<>();
    private final AtomicBoolean slotReleased = new AtomicBoolean();
    private volatile Channel channel;
    private volatile State state = State.CONNECTING;
    private volatile boolean runningReusedCommand;

    RedisCommandConnection(RedisClientOptions options, PoolCallback poolCallback, PendingCommand initialCommand) {
        this.options = options;
        this.poolCallback = poolCallback;
        initialCommand.bind(this);
        this.inFlight.set(initialCommand);
    }

    /** 提前绑定尚未完成握手的 Channel，确保连接阶段超时可立即取消底层建连。 */
    void attachChannel(Channel ch) {
        this.channel = ch;
        if (state == State.CLOSED && ch != null && ch.isOpen()) {
            ch.close();
        }
    }

    /** 连接建立结果回调（由 {@link AsyncRedisClient} Bootstrap 异步触发）。 */
    void onConnectComplete(Channel ch, Throwable cause) {
        if (cause != null || ch == null) {
            PendingCommand cmd = inFlight.getAndSet(null);
            state = State.CLOSED;
            releasePoolSlotOnce();
            if (cmd != null) {
                cmd.fail(new RedisException(
                        "连接 Redis 失败 (" + options.host() + ":" + options.port() + "): "
                                + (cause == null ? "unknown" : cause.getMessage()),
                        cause));
            }
            return;
        }
        this.channel = ch;
        if (state == State.CLOSED) {
            // 连接建立完成前已被超时驱逐或客户端关闭，立即关闭通道防泄漏
            ch.close();
        }
    }

    boolean isUsableIdle() {
        Channel ch = this.channel;
        return state == State.READY && !slotReleased.get() && ch != null && ch.isActive();
    }

    /** 在已就绪的复用连接上派发下一条命令。 */
    void execute(PendingCommand command, boolean reused) {
        command.bind(this);
        this.runningReusedCommand = reused;
        inFlight.set(command);
        if (command.isDone()) {
            if (inFlight.compareAndSet(command, null)) {
                this.runningReusedCommand = false;
                poolCallback.onCommandCompleted(this);
            }
            return;
        }
        Channel ch = this.channel;
        if (ch == null || !ch.isActive()) {
            if (inFlight.compareAndSet(command, null)) {
                this.runningReusedCommand = false;
                closeAndRelease();
                if (reused && command.tryClaimStaleRetry()) {
                    poolCallback.retryOnFreshConnection(command);
                } else {
                    command.fail(new RedisException("Redis 连接已断开"));
                }
            }
            return;
        }
        writeCommandFrame(ch, command, reused);
    }

    /** 当命令超时时由超时定时器触发：仅在当前连接仍持有该命令时驱逐连接，绝不误杀已复用的其他命令。 */
    void evictIfRunning(PendingCommand timedOut) {
        if (inFlight.compareAndSet(timedOut, null)) {
            closeAndRelease();
        }
    }

    /** 客户端关闭时主动释放该连接。 */
    void closeFromClient() {
        PendingCommand cmd = inFlight.getAndSet(null);
        closeAndRelease();
        if (cmd != null) {
            cmd.fail(new RedisException("Redis 客户端已关闭"));
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        this.channel = ctx.channel();
        if (state == State.CLOSED) {
            ctx.close();
            return;
        }
        if (options.hasAuth()) {
            state = State.AUTH_SENT;
            ByteBuf authBuf = options.username() != null
                    ? RespCodec.encodeStringCommand(ctx.alloc(), "AUTH", options.username(), options.password())
                    : RespCodec.encodeStringCommand(ctx.alloc(), "AUTH", options.password());
            writeHandshakeFrame(ctx, authBuf, "AUTH");
            return;
        }
        if (options.database() > 0) {
            state = State.SELECT_SENT;
            ByteBuf selectBuf = RespCodec.encodeStringCommand(
                    ctx.alloc(), "SELECT", Integer.toString(options.database()));
            writeHandshakeFrame(ctx, selectBuf, "SELECT");
            return;
        }
        enterReadyAndDispatch(ctx.channel());
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, RespValue msg) {
        State currentState = this.state;
        if (currentState == State.AUTH_SENT) {
            if (msg.isError()) {
                failInFlightAndClose(RedisException.serverError("Redis AUTH 失败: " + msg.asString()));
                return;
            }
            if (options.database() > 0) {
                state = State.SELECT_SENT;
                ByteBuf selectBuf = RespCodec.encodeStringCommand(
                        ctx.alloc(), "SELECT", Integer.toString(options.database()));
                writeHandshakeFrame(ctx, selectBuf, "SELECT");
                return;
            }
            enterReadyAndDispatch(ctx.channel());
            return;
        }
        if (currentState == State.SELECT_SENT) {
            if (msg.isError()) {
                failInFlightAndClose(RedisException.serverError("Redis SELECT 失败: " + msg.asString()));
                return;
            }
            enterReadyAndDispatch(ctx.channel());
            return;
        }
        if (currentState != State.READY) {
            return;
        }
        PendingCommand completed = inFlight.getAndSet(null);
        this.runningReusedCommand = false;
        if (completed == null) {
            log.debug("收到未匹配的 RESP2 响应，关闭异常连接: {}", msg);
            closeAndRelease();
            return;
        }
        // 先归还连接到空闲池，再回调业务 Future，避免回调内立即发起新命令时多建连接。
        poolCallback.onCommandCompleted(this);
        completed.complete(msg);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        boolean wasReused = this.runningReusedCommand;
        this.runningReusedCommand = false;
        PendingCommand lost = inFlight.getAndSet(null);
        state = State.CLOSED;
        releasePoolSlotOnce();
        if (lost != null) {
            if (wasReused && lost.tryClaimStaleRetry()) {
                poolCallback.retryOnFreshConnection(lost);
            } else {
                lost.fail(new RedisException(
                        "Redis 连接在等待响应时断开 (" + options.host() + ":" + options.port() + ")"));
            }
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("Redis 命令连接异常 ({}:{}): {}", options.host(), options.port(), cause.getMessage());
        boolean wasReused = this.runningReusedCommand;
        this.runningReusedCommand = false;
        PendingCommand pending = inFlight.getAndSet(null);
        closeAndRelease();
        if (pending != null) {
            if (wasReused && !(cause instanceof RedisException) && pending.tryClaimStaleRetry()) {
                poolCallback.retryOnFreshConnection(pending);
            } else {
                pending.fail(cause instanceof RedisException redisEx
                        ? redisEx
                        : new RedisException("Redis 通道异常: " + cause.getMessage(), cause));
            }
        }
    }

    private void enterReadyAndDispatch(Channel ch) {
        state = State.READY;
        PendingCommand initial = inFlight.get();
        if (initial == null || initial.isDone()) {
            inFlight.compareAndSet(initial, null);
            poolCallback.onCommandCompleted(this);
            return;
        }
        writeCommandFrame(ch, initial, false);
    }

    private void writeHandshakeFrame(ChannelHandlerContext ctx, ByteBuf frame, String stage) {
        ctx.writeAndFlush(frame).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                failInFlightAndClose(new RedisException(
                        "发送 Redis " + stage + " 握手命令失败", future.cause()));
            }
        });
    }

    private void writeCommandFrame(Channel ch, PendingCommand command, boolean reused) {
        ByteBuf frame;
        try {
            frame = RespCodec.encodeCommand(ch.alloc(), command.args);
        } catch (RuntimeException ex) {
            if (inFlight.compareAndSet(command, null)) {
                poolCallback.onCommandCompleted(this);
                command.fail(ex);
            }
            return;
        }
        ch.writeAndFlush(frame).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess() && inFlight.compareAndSet(command, null)) {
                this.runningReusedCommand = false;
                closeAndRelease();
                if (reused && command.tryClaimStaleRetry()) {
                    poolCallback.retryOnFreshConnection(command);
                } else {
                    command.fail(new RedisException("写入 Redis 命令失败", future.cause()));
                }
            }
        });
    }

    private void failInFlightAndClose(Throwable error) {
        PendingCommand pending = inFlight.getAndSet(null);
        closeAndRelease();
        if (pending != null) {
            pending.fail(error);
        }
    }

    private void closeAndRelease() {
        state = State.CLOSED;
        releasePoolSlotOnce();
        Channel ch = this.channel;
        if (ch != null && ch.isOpen()) {
            ch.close();
        }
    }

    private void releasePoolSlotOnce() {
        if (slotReleased.compareAndSet(false, true)) {
            poolCallback.onConnectionClosed(this);
        }
    }

    /** 在途命令上下文：绑定超时定时器、目标连接与完成状态，保证至多完成一次。 */
    static final class PendingCommand {

        final List<byte[]> args;
        final CompletableFuture<RespValue> future = new CompletableFuture<>();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final AtomicBoolean staleRetried = new AtomicBoolean();
        private volatile ScheduledFuture<?> timeoutTask;
        private volatile RedisCommandConnection boundConnection;

        PendingCommand(List<byte[]> args) {
            this.args = args;
        }

        boolean tryClaimStaleRetry() {
            return !finished.get() && staleRetried.compareAndSet(false, true);
        }

        void attachTimeout(ScheduledFuture<?> task) {
            this.timeoutTask = task;
            if (finished.get() && task != null) {
                task.cancel(false);
            }
        }

        void bind(RedisCommandConnection connection) {
            this.boundConnection = connection;
        }

        RedisCommandConnection boundConnection() {
            return boundConnection;
        }

        boolean isDone() {
            return finished.get();
        }

        boolean complete(RespValue value) {
            if (!finished.compareAndSet(false, true)) {
                return false;
            }
            cancelTimeout();
            if (value instanceof RespValue.ErrorValue error) {
                future.completeExceptionally(RedisException.serverError(error.message()));
            } else {
                future.complete(value);
            }
            return true;
        }

        boolean fail(Throwable error) {
            if (!finished.compareAndSet(false, true)) {
                return false;
            }
            cancelTimeout();
            future.completeExceptionally(error);
            return true;
        }

        private void cancelTimeout() {
            ScheduledFuture<?> task = this.timeoutTask;
            if (task != null) {
                task.cancel(false);
            }
        }
    }
}
