package com.rover.gateway.core.proxy;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.pool.ChannelPoolHandler;
import io.netty.util.Timeout;
import java.net.ConnectException;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 单 EventLoop 线程独占的无锁连接池。
 *
 * <p>所有可变状态（空闲队列、等待队列、在用计数）仅在绑定的 {@link EventLoop} 线程内读写：
 * 同线程缓存命中时直接同步弹出活跃连接，零 Promise、零锁、零回调包装；
 * 仅在新建连接或达到并发上限排队时走异步回调。</p>
 */
final class EventLoopChannelPool {

    private final EventLoop loop;
    private final Bootstrap bootstrap;
    private final ChannelPoolHandler handler;
    private final UpstreamTimeoutWheel timeoutWheel;
    private final int connectTimeoutMillis;
    private final int maxConnections;
    private final int maxPendingAcquires;

    /** 仅限 {@link #loop} 线程访问的空闲连接栈（LIFO 复用热连接）。 */
    private final ArrayDeque<Channel> idle = new ArrayDeque<>();
    /** 仅限 {@link #loop} 线程访问的排队获取列表。 */
    private final ArrayDeque<AcquireWaiter> pending = new ArrayDeque<>();
    private int inUse;
    private int pendingCount;
    private volatile boolean closed;

    EventLoopChannelPool(
            EventLoop loop,
            Bootstrap bootstrap,
            ChannelPoolHandler handler,
            UpstreamTimeoutWheel timeoutWheel,
            int connectTimeoutMillis,
            int maxConnections,
            int maxPendingAcquires) {
        this.loop = Objects.requireNonNull(loop, "loop");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.timeoutWheel = timeoutWheel;
        this.connectTimeoutMillis = Math.max(0, connectTimeoutMillis);
        this.maxConnections = Math.max(1, maxConnections);
        this.maxPendingAcquires = Math.max(1, maxPendingAcquires);
        this.bootstrap = Objects.requireNonNull(bootstrap, "bootstrap")
                .clone(loop)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) throws Exception {
                        handler.channelCreated(ch);
                    }
                });
    }

    /**
     * 同 EventLoop 热路径同步借连接：命中活跃空闲连接时零分配直接返回，未命中返回 {@code null}。
     */
    Channel tryAcquireNow() {
        if (closed || !loop.inEventLoop() || inUse >= maxConnections) {
            return null;
        }
        Channel channel = pollActiveIdle();
        if (channel == null) {
            return null;
        }
        inUse++;
        try {
            handler.channelAcquired(channel);
            return channel;
        } catch (Exception err) {
            closeQuietly(channel);
            inUse = Math.max(0, inUse - 1);
            return null;
        }
    }

    /** 异步借连接：优先复用空闲连接，否则在上限内发起建连或入队等待。 */
    void acquire(Consumer<Channel> onSuccess, Consumer<Throwable> onFailure) {
        if (closed) {
            onFailure.accept(new IllegalStateException("ChannelPool was closed"));
            return;
        }
        if (loop.inEventLoop()) {
            acquireOnLoop(onSuccess, onFailure);
            return;
        }
        try {
            loop.execute(() -> acquireOnLoop(onSuccess, onFailure));
        } catch (RejectedExecutionException err) {
            onFailure.accept(err);
        }
    }

    /** 归还健康连接（非活跃连接会自动丢弃）。 */
    void release(Channel channel) {
        release(channel, false);
    }

    /** 归还连接；当 {@code discard} 为 true 时强制关闭且绝不重新入池。 */
    void release(Channel channel, boolean discard) {
        if (channel == null) {
            return;
        }
        if (loop.inEventLoop()) {
            releaseOnLoop(channel, discard);
            return;
        }
        try {
            loop.execute(() -> releaseOnLoop(channel, discard));
        } catch (RejectedExecutionException alreadyTerminated) {
            closeQuietly(channel);
        }
    }

    /** 优雅关闭连接池：拒绝所有排队等待者并关闭所有空闲连接。 */
    void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (loop.inEventLoop()) {
            closeOnLoop();
            return;
        }
        try {
            loop.execute(this::closeOnLoop);
        } catch (RejectedExecutionException alreadyTerminated) {
            // 所属 EventLoop 已随 Worker 组终止，池内连接已一并关闭。
        }
    }

    boolean isClosed() {
        return closed;
    }

    int idleCount() {
        return idle.size();
    }

    int inUseCount() {
        return inUse;
    }

    int pendingCount() {
        return pendingCount;
    }

    private void acquireOnLoop(Consumer<Channel> onSuccess, Consumer<Throwable> onFailure) {
        if (closed) {
            onFailure.accept(new IllegalStateException("ChannelPool was closed"));
            return;
        }
        if (inUse < maxConnections) {
            Channel reused = pollActiveIdle();
            if (reused != null) {
                inUse++;
                if (invokeChannelAcquired(reused, onFailure)) {
                    onSuccess.accept(reused);
                } else {
                    closeQuietly(reused);
                    inUse = Math.max(0, inUse - 1);
                    drainPending();
                }
                return;
            }
            inUse++;
            connectNew(onSuccess, onFailure);
            return;
        }
        enqueueWaiter(onSuccess, onFailure);
    }

    private void connectNew(Consumer<Channel> onSuccess, Consumer<Throwable> onFailure) {
        ChannelFuture connectFuture;
        try {
            connectFuture = bootstrap.connect();
        } catch (Exception err) {
            inUse = Math.max(0, inUse - 1);
            onFailure.accept(err);
            drainPending();
            return;
        }
        connectFuture.addListener((ChannelFuture future) -> onConnectComplete(future, onSuccess, onFailure));
    }

    private void onConnectComplete(
            ChannelFuture future,
            Consumer<Channel> onSuccess,
            Consumer<Throwable> onFailure) {
        if (!loop.inEventLoop()) {
            try {
                loop.execute(() -> onConnectComplete(future, onSuccess, onFailure));
            } catch (RejectedExecutionException err) {
                if (future.isSuccess()) {
                    closeQuietly(future.channel());
                }
                Throwable cause = future.cause();
                onFailure.accept(cause != null ? cause : err);
            }
            return;
        }
        if (!future.isSuccess()) {
            inUse = Math.max(0, inUse - 1);
            Throwable cause = future.cause();
            onFailure.accept(cause != null ? cause : new ConnectException("upstream connect failed"));
            drainPending();
            return;
        }
        Channel channel = future.channel();
        if (closed || !channel.isActive()) {
            closeQuietly(channel);
            inUse = Math.max(0, inUse - 1);
            Throwable err = closed
                    ? new IllegalStateException("ChannelPool was closed")
                    : new ConnectException("upstream channel inactive after connect");
            onFailure.accept(err);
            drainPending();
            return;
        }
        if (!invokeChannelAcquired(channel, onFailure)) {
            closeQuietly(channel);
            inUse = Math.max(0, inUse - 1);
            drainPending();
            return;
        }
        onSuccess.accept(channel);
    }

    private void releaseOnLoop(Channel channel, boolean discard) {
        invokeChannelReleased(channel);
        if (closed || discard || !channel.isActive()) {
            closeQuietly(channel);
            inUse = Math.max(0, inUse - 1);
            if (!closed) {
                drainPending();
            }
            return;
        }
        AcquireWaiter waiter = pollLiveWaiter();
        if (waiter != null) {
            waiter.cancelTimeout();
            if (invokeChannelAcquired(channel, waiter.onFailure)) {
                // 直接将连接所有权转交下一个等待者，保持 inUse 不变。
                waiter.onSuccess.accept(channel);
            } else {
                closeQuietly(channel);
                inUse = Math.max(0, inUse - 1);
                drainPending();
            }
            return;
        }
        trimDeadIdleHead();
        idle.offerLast(channel);
        inUse = Math.max(0, inUse - 1);
    }

    private void enqueueWaiter(Consumer<Channel> onSuccess, Consumer<Throwable> onFailure) {
        if (pendingCount >= maxPendingAcquires) {
            onFailure.accept(new IllegalStateException("Too many outstanding acquire operations"));
            return;
        }
        AcquireWaiter waiter = new AcquireWaiter(onSuccess, onFailure);
        pending.offerLast(waiter);
        pendingCount++;
        if (connectTimeoutMillis > 0 && timeoutWheel != null) {
            try {
                waiter.timeout = timeoutWheel.scheduleOnEventLoop(
                        loop,
                        connectTimeoutMillis,
                        TimeUnit.MILLISECONDS,
                        () -> waiter.completed,
                        () -> expireWaiter(waiter));
            } catch (IllegalStateException timerStopped) {
                if (pending.removeLastOccurrence(waiter)) {
                    pendingCount = Math.max(0, pendingCount - 1);
                }
                waiter.completed = true;
                onFailure.accept(new IllegalStateException("ChannelPool was closed", timerStopped));
            }
        }
    }

    private void expireWaiter(AcquireWaiter waiter) {
        if (waiter.completed) {
            return;
        }
        waiter.completed = true;
        if (pending.remove(waiter)) {
            pendingCount = Math.max(0, pendingCount - 1);
        }
        waiter.onFailure.accept(new TimeoutException(
                "Acquire operation took longer than " + connectTimeoutMillis + "ms"));
    }

    private void drainPending() {
        while (!closed && inUse < maxConnections) {
            AcquireWaiter waiter = pollLiveWaiter();
            if (waiter == null) {
                return;
            }
            waiter.cancelTimeout();
            Channel reused = pollActiveIdle();
            if (reused != null) {
                inUse++;
                if (invokeChannelAcquired(reused, waiter.onFailure)) {
                    waiter.onSuccess.accept(reused);
                } else {
                    closeQuietly(reused);
                    inUse = Math.max(0, inUse - 1);
                }
            } else {
                inUse++;
                connectNew(waiter.onSuccess, waiter.onFailure);
            }
        }
    }

    private void closeOnLoop() {
        closed = true;
        AcquireWaiter waiter;
        while ((waiter = pollLiveWaiter()) != null) {
            waiter.cancelTimeout();
            waiter.onFailure.accept(new IllegalStateException("ChannelPool was closed"));
        }
        pending.clear();
        pendingCount = 0;
        Channel channel;
        while ((channel = idle.pollFirst()) != null) {
            closeQuietly(channel);
        }
    }

    private Channel pollActiveIdle() {
        Channel channel;
        while ((channel = idle.pollLast()) != null) {
            if (channel.isActive()) {
                return channel;
            }
            closeQuietly(channel);
        }
        return null;
    }

    /** 归还时顺手清理队头已因空闲超时关闭的旧连接，均摊 O(1) 避免滞留死引用。 */
    private void trimDeadIdleHead() {
        while (!idle.isEmpty() && !idle.peekFirst().isActive()) {
            closeQuietly(idle.pollFirst());
        }
    }

    private AcquireWaiter pollLiveWaiter() {
        AcquireWaiter waiter;
        while ((waiter = pending.pollFirst()) != null) {
            if (!waiter.completed) {
                waiter.completed = true;
                pendingCount = Math.max(0, pendingCount - 1);
                return waiter;
            }
        }
        return null;
    }

    private boolean invokeChannelAcquired(Channel channel, Consumer<Throwable> onFailure) {
        try {
            handler.channelAcquired(channel);
            return true;
        } catch (Exception err) {
            onFailure.accept(err);
            return false;
        }
    }

    private void invokeChannelReleased(Channel channel) {
        try {
            handler.channelReleased(channel);
        } catch (Exception ignored) {
            // 归还清理失败不阻断释放流程。
        }
    }

    private static void closeQuietly(Channel channel) {
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
    }

    private static final class AcquireWaiter {
        final Consumer<Channel> onSuccess;
        final Consumer<Throwable> onFailure;
        volatile boolean completed;
        Timeout timeout;

        AcquireWaiter(Consumer<Channel> onSuccess, Consumer<Throwable> onFailure) {
            this.onSuccess = onSuccess;
            this.onFailure = onFailure;
        }

        void cancelTimeout() {
            Timeout current = timeout;
            if (current != null) {
                timeout = null;
                current.cancel();
            }
        }
    }
}
