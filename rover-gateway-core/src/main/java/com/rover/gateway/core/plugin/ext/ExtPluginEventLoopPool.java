package com.rover.gateway.core.plugin.ext;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单 {@link EventLoop} 线程独占的无锁外部插件连接池。
 *
 * <p>空闲连接栈（LIFO）、等待队列与在用计数均严格限制在绑定的 {@link EventLoop} 线程内读写，
 * 热路径复用空闲连接零锁、零线程切换；支持超时强关脏连接、复用连接静默断开自动重试一次及空闲自动回收。</p>
 */
final class ExtPluginEventLoopPool {

    private static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int RECV_BUF_MIN = 2048;
    private static final int RECV_BUF_INITIAL = 4096;
    private static final int RECV_BUF_MAX = 65_536;

    private final ExtPluginEndpoint endpoint;
    private final EventLoop loop;
    private final int maxPoolSize;
    private final int maxPendingAcquires;
    private final Set<Channel> liveChannels;
    private final AtomicBoolean parentClosed;
    private final AtomicInteger createdCount;
    private final Bootstrap bootstrap;

    private final ArrayDeque<Channel> idle = new ArrayDeque<>();
    private final ArrayDeque<Exchange<?>> pending = new ArrayDeque<>();
    private int inUse;
    volatile int idleSize;
    private volatile boolean poolClosed;

    ExtPluginEventLoopPool(
            ExtPluginEndpoint endpoint,
            EventLoop loop,
            Class<? extends Channel> channelClass,
            int maxPoolSize,
            int maxPendingAcquires,
            int idleTimeoutSeconds,
            Set<Channel> liveChannels,
            AtomicBoolean parentClosed,
            AtomicInteger createdCount) {
        this.endpoint = endpoint;
        this.loop = loop;
        this.maxPoolSize = maxPoolSize;
        this.maxPendingAcquires = maxPendingAcquires;
        this.liveChannels = liveChannels;
        this.parentClosed = parentClosed;
        this.createdCount = createdCount;

        Bootstrap b = new Bootstrap()
                .group(loop)
                .channel(channelClass)
                .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, DEFAULT_CONNECT_TIMEOUT_MILLIS)
                .option(ChannelOption.RCVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(
                        RECV_BUF_MIN, RECV_BUF_INITIAL, RECV_BUF_MAX))
                .remoteAddress(endpoint.resolveNettyAddress())
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ExtPluginNettyChannelHandler.ConnectionHandler connHandler =
                                new ExtPluginNettyChannelHandler.ConnectionHandler(ExtPluginEventLoopPool.this);
                        ch.pipeline().addLast(
                                "idle",
                                new IdleStateHandler(0, 0, idleTimeoutSeconds, TimeUnit.SECONDS));
                        ch.pipeline().addLast(
                                "frameDecoder",
                                new ExtPluginNettyChannelHandler.FrameDecoder(connHandler));
                        ch.pipeline().addLast("handler", connHandler);
                    }
                });
        if (endpoint.isTcp()) {
            b.option(ChannelOption.TCP_NODELAY, Boolean.TRUE);
            b.option(ChannelOption.SO_KEEPALIVE, Boolean.TRUE);
        }
        this.bootstrap = b;
    }

    void submit(Exchange<?> exchange) {
        if (poolClosed || parentClosed.get()) {
            exchange.fail(new IOException("外部插件连接池已关闭"));
            return;
        }
        long remainingNanos = exchange.deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            exchange.fail(new SocketTimeoutException("外部插件请求在排队阶段已超时"));
            return;
        }
        exchange.timeoutFuture = loop.schedule(
                () -> onExchangeTimeout(exchange),
                remainingNanos,
                TimeUnit.NANOSECONDS);

        if (inUse < maxPoolSize) {
            Channel reused = pollActiveIdle();
            if (reused != null) {
                inUse++;
                dispatchOnChannel(reused, exchange, true);
                return;
            }
            inUse++;
            connectAndDispatch(exchange);
            return;
        }
        if (pending.size() >= maxPendingAcquires) {
            exchange.fail(new IOException("外部插件连接池等待队列饱和（maxPending=" + maxPendingAcquires + "）"));
            return;
        }
        pending.offerLast(exchange);
    }

    void finishExchangeSuccess(
            Channel ch,
            ExtPluginNettyChannelHandler.ConnectionHandler handler,
            Exchange<?> exchange,
            Object result) {
        exchange.boundChannel = null;
        exchange.boundHandler = null;
        if (exchange.isCompleted()) {
            discardAcquiredChannel(ch, handler);
            return;
        }
        exchange.cancelTimeout();
        exchange.releaseRequestFrame();
        // 先归还连接到空闲栈或直接移交下一个排队请求，再触发业务 Future 回调
        releaseHealthyChannel(ch, handler);
        exchange.succeedUnchecked(result);
    }

    void finishExchangeFailure(
            Channel ch,
            ExtPluginNettyChannelHandler.ConnectionHandler handler,
            Exchange<?> exchange,
            Throwable cause,
            boolean allowStaleRetry) {
        exchange.boundChannel = null;
        exchange.boundHandler = null;
        liveChannels.remove(ch);
        closeQuietly(ch);

        boolean canRetry = allowStaleRetry
                && exchange.reusedConnection
                && !exchange.receivedResponseBytes
                && exchange.hasRequestFrame()
                && !exchange.isCompleted()
                && !poolClosed
                && !parentClosed.get()
                && System.nanoTime() < exchange.deadlineNanos;
        if (canRetry) {
            handler.acquired = false;
            connectAndDispatch(exchange);
            return;
        }
        if (handler.acquired) {
            handler.acquired = false;
            inUse = Math.max(0, inUse - 1);
        }
        if (!exchange.isCompleted()) {
            exchange.fail(wrapExchangeError(cause));
        }
        if (!poolClosed && !parentClosed.get()) {
            drainPending();
        }
    }

    void onChannelInactive(
            Channel ch,
            ExtPluginNettyChannelHandler.ConnectionHandler handler,
            Exchange<?> activeExchange) {
        liveChannels.remove(ch);
        if (activeExchange != null) {
            finishExchangeFailure(
                    ch,
                    handler,
                    activeExchange,
                    new EOFException("读取外部插件响应帧时对端提前关闭连接"),
                    true);
            return;
        }
        if (handler.acquired) {
            handler.acquired = false;
            inUse = Math.max(0, inUse - 1);
            if (!poolClosed && !parentClosed.get()) {
                drainPending();
            }
            return;
        }
        if (idle.remove(ch)) {
            idleSize = idle.size();
        }
    }

    void close() {
        if (poolClosed) {
            return;
        }
        poolClosed = true;
        if (loop.inEventLoop()) {
            closeOnLoop();
            return;
        }
        try {
            loop.execute(this::closeOnLoop);
        } catch (RejectedExecutionException ignored) {
            idleSize = 0;
        }
    }

    private void connectAndDispatch(Exchange<?> exchange) {
        ChannelFuture connectFuture;
        try {
            connectFuture = bootstrap.connect();
        } catch (Throwable ex) {
            inUse = Math.max(0, inUse - 1);
            exchange.fail(wrapExchangeError(ex));
            drainPending();
            return;
        }
        exchange.connectingChannel = connectFuture.channel();
        connectFuture.addListener((ChannelFuture future) -> onConnectComplete(future, exchange));
    }

    private void onConnectComplete(ChannelFuture future, Exchange<?> exchange) {
        exchange.connectingChannel = null;
        if (!future.isSuccess()) {
            inUse = Math.max(0, inUse - 1);
            if (!exchange.isCompleted()) {
                exchange.fail(wrapExchangeError(future.cause()));
            }
            drainPending();
            return;
        }
        Channel ch = future.channel();
        ExtPluginNettyChannelHandler.ConnectionHandler handler =
                ch.pipeline().get(ExtPluginNettyChannelHandler.ConnectionHandler.class);
        if (poolClosed || parentClosed.get() || exchange.isCompleted() || !ch.isActive() || handler == null) {
            closeQuietly(ch);
            inUse = Math.max(0, inUse - 1);
            if (!exchange.isCompleted()) {
                exchange.fail(new IOException(poolClosed || parentClosed.get()
                        ? "外部插件连接池已关闭"
                        : "外部插件连接建立后失效"));
            }
            drainPending();
            return;
        }
        liveChannels.add(ch);
        createdCount.incrementAndGet();
        dispatchOnChannel(ch, exchange, false);
    }

    private void dispatchOnChannel(Channel ch, Exchange<?> exchange, boolean reused) {
        ExtPluginNettyChannelHandler.ConnectionHandler handler =
                ch.pipeline().get(ExtPluginNettyChannelHandler.ConnectionHandler.class);
        if (handler == null || !ch.isActive()) {
            liveChannels.remove(ch);
            closeQuietly(ch);
            if (reused && !exchange.isCompleted() && !poolClosed && !parentClosed.get()
                    && System.nanoTime() < exchange.deadlineNanos) {
                connectAndDispatch(exchange);
                return;
            }
            inUse = Math.max(0, inUse - 1);
            if (!exchange.isCompleted()) {
                exchange.fail(new IOException("外部插件连接不可用"));
            }
            drainPending();
            return;
        }
        handler.acquired = true;
        handler.activeExchange = exchange;
        exchange.boundChannel = ch;
        exchange.boundHandler = handler;
        exchange.reusedConnection = reused;
        exchange.receivedResponseBytes = false;

        ByteBuf toWrite = reused ? exchange.retainedCopyForSend() : exchange.takeRequestFrame();
        if (toWrite == null) {
            handler.activeExchange = null;
            finishExchangeFailure(ch, handler, exchange, new IOException("请求帧缓冲区已释放"), false);
            return;
        }
        ch.writeAndFlush(toWrite).addListener((ChannelFuture writeFuture) -> {
            if (!writeFuture.isSuccess()
                    && handler.activeExchange == exchange
                    && !exchange.isCompleted()) {
                handler.activeExchange = null;
                finishExchangeFailure(ch, handler, exchange, writeFuture.cause(), true);
            }
        });
    }

    private void releaseHealthyChannel(Channel ch, ExtPluginNettyChannelHandler.ConnectionHandler handler) {
        if (!handler.acquired) {
            return;
        }
        if (poolClosed || parentClosed.get() || !ch.isActive()) {
            discardAcquiredChannel(ch, handler);
            return;
        }
        Exchange<?> next = pollLivePending();
        if (next != null) {
            dispatchOnChannel(ch, next, true);
            return;
        }
        handler.acquired = false;
        trimDeadIdleHead();
        if (idle.size() < maxPoolSize) {
            idle.offerLast(ch);
            idleSize = idle.size();
        } else {
            liveChannels.remove(ch);
            closeQuietly(ch);
        }
        inUse = Math.max(0, inUse - 1);
    }

    private void discardAcquiredChannel(Channel ch, ExtPluginNettyChannelHandler.ConnectionHandler handler) {
        liveChannels.remove(ch);
        closeQuietly(ch);
        if (handler.acquired) {
            handler.acquired = false;
            inUse = Math.max(0, inUse - 1);
            if (!poolClosed && !parentClosed.get()) {
                drainPending();
            }
        }
    }

    private void onExchangeTimeout(Exchange<?> exchange) {
        if (exchange.isCompleted()) {
            return;
        }
        if (exchange.boundChannel != null && exchange.boundHandler != null) {
            Channel ch = exchange.boundChannel;
            ExtPluginNettyChannelHandler.ConnectionHandler handler = exchange.boundHandler;
            if (handler.activeExchange == exchange) {
                handler.activeExchange = null;
            }
            exchange.boundChannel = null;
            exchange.boundHandler = null;
            liveChannels.remove(ch);
            closeQuietly(ch);
            if (handler.acquired) {
                handler.acquired = false;
                inUse = Math.max(0, inUse - 1);
            }
            exchange.fail(new SocketTimeoutException("外部插件调用超时: " + endpoint.raw()));
            if (!poolClosed && !parentClosed.get()) {
                drainPending();
            }
            return;
        }
        if (exchange.connectingChannel != null) {
            Channel ch = exchange.connectingChannel;
            exchange.fail(new SocketTimeoutException("连接外部插件超时: " + endpoint.raw()));
            closeQuietly(ch);
            return;
        }
        pending.remove(exchange);
        exchange.fail(new SocketTimeoutException("等待外部插件连接池许可超时（poolSize=" + maxPoolSize + "）"));
    }

    private void drainPending() {
        while (!poolClosed && !parentClosed.get() && inUse < maxPoolSize) {
            Exchange<?> next = pollLivePending();
            if (next == null) {
                return;
            }
            Channel reused = pollActiveIdle();
            if (reused != null) {
                inUse++;
                dispatchOnChannel(reused, next, true);
            } else {
                inUse++;
                connectAndDispatch(next);
            }
        }
    }

    private void closeOnLoop() {
        poolClosed = true;
        Exchange<?> waiter;
        while ((waiter = pending.pollFirst()) != null) {
            if (!waiter.isCompleted()) {
                waiter.fail(new IOException("外部插件连接池已关闭"));
            }
        }
        Channel ch;
        while ((ch = idle.pollFirst()) != null) {
            liveChannels.remove(ch);
            closeQuietly(ch);
        }
        idleSize = 0;
    }

    private Channel pollActiveIdle() {
        Channel ch;
        while ((ch = idle.pollLast()) != null) {
            idleSize = idle.size();
            if (ch.isActive()) {
                return ch;
            }
            liveChannels.remove(ch);
            closeQuietly(ch);
        }
        return null;
    }

    private void trimDeadIdleHead() {
        while (!idle.isEmpty() && !idle.peekFirst().isActive()) {
            Channel dead = idle.pollFirst();
            liveChannels.remove(dead);
            closeQuietly(dead);
        }
        idleSize = idle.size();
    }

    private Exchange<?> pollLivePending() {
        Exchange<?> waiter;
        while ((waiter = pending.pollFirst()) != null) {
            if (!waiter.isCompleted()) {
                return waiter;
            }
        }
        return null;
    }

    static void closeQuietly(Channel channel) {
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
    }

    static void releaseQuietly(ByteBuf buf) {
        if (buf != null && buf.refCnt() > 0) {
            buf.release();
        }
    }

    private static IOException wrapExchangeError(Throwable cause) {
        if (cause instanceof IOException io) {
            return io;
        }
        if (cause == null) {
            return new IOException("外部插件通信失败");
        }
        return new IOException("外部插件通信失败: " + cause.getMessage(), cause);
    }

    /** 单次 RPC 请求-响应交换上下文（在绑定 EventLoop 上无锁流转并严格管理 ByteBuf 生命周期）。 */
    static final class Exchange<T> {

        final CompletableFuture<T> future = new CompletableFuture<>();
        final long deadlineNanos;
        private final ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder;
        private ByteBuf requestFrame;
        private boolean completed;
        ScheduledFuture<?> timeoutFuture;
        Channel boundChannel;
        ExtPluginNettyChannelHandler.ConnectionHandler boundHandler;
        Channel connectingChannel;
        boolean reusedConnection;
        boolean receivedResponseBytes;

        Exchange(ByteBuf requestFrame, long deadlineNanos, ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) {
            this.requestFrame = requestFrame;
            this.deadlineNanos = deadlineNanos;
            this.decoder = decoder;
        }

        boolean isCompleted() {
            return completed;
        }

        boolean hasRequestFrame() {
            return requestFrame != null && requestFrame.refCnt() > 0;
        }

        void markResponseBytesReceived() {
            if (!receivedResponseBytes) {
                receivedResponseBytes = true;
                releaseRequestFrame();
            }
        }

        ByteBuf retainedCopyForSend() {
            if (requestFrame == null || requestFrame.refCnt() <= 0) {
                return null;
            }
            return requestFrame.retainedDuplicate();
        }

        ByteBuf takeRequestFrame() {
            ByteBuf buf = requestFrame;
            requestFrame = null;
            return buf;
        }

        void releaseRequestFrame() {
            ByteBuf buf = requestFrame;
            if (buf != null) {
                requestFrame = null;
                releaseQuietly(buf);
            }
        }

        void cancelTimeout() {
            ScheduledFuture<?> task = timeoutFuture;
            if (task != null) {
                timeoutFuture = null;
                task.cancel(false);
            }
        }

        T decode(int frameType, ByteBuf payloadBuf) throws IOException {
            return decoder.decode(frameType, payloadBuf);
        }

        @SuppressWarnings("unchecked")
        void succeedUnchecked(Object result) {
            if (completed) {
                return;
            }
            completed = true;
            cancelTimeout();
            releaseRequestFrame();
            future.complete((T) result);
        }

        void fail(Throwable error) {
            if (completed) {
                return;
            }
            completed = true;
            cancelTimeout();
            releaseRequestFrame();
            future.completeExceptionally(error);
        }
    }
}
