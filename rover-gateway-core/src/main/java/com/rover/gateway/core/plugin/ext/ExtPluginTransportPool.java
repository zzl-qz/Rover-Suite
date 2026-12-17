package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import com.rover.gateway.core.server.IoTransport;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.epoll.EpollDomainSocketChannel;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueueDomainSocketChannel;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 外部插件 Netty EventLoop 非阻塞长连接池：原生支持 TCP 与 Epoll/KQueue Unix Domain Socket。
 *
 * <p>核心特性：
 * <ul>
 *   <li>优先复用入站请求所在 {@link EventLoop} 的单线程无锁 LIFO 空闲连接栈（{@link ExtPluginEventLoopPool}），
 *       消灭独立阻塞线程池与 2 次跨线程 hop；</li>
 *   <li>Linux Epoll 使用 {@link EpollDomainSocketChannel}、macOS KQueue 使用 {@link KQueueDomainSocketChannel}，
 *       纯 NIO 环境自动平滑回退 JDK 17 {@code UnixDomainSocketAddress} 通道池（{@link ExtPluginJdkUdsTransport}）；</li>
 *   <li>请求帧通过池化 {@link ByteBuf} 单次 {@code writeAndFlush} 直写，响应帧原位流式解码后立即释放，零内存泄漏；</li>
 *   <li>严格超时驱逐脏连接、复用连接静默断开自动重连重试一次、空闲超时自动回收与容量上限保护。</li>
 * </ul>
 */
public final class ExtPluginTransportPool implements AutoCloseable {

    private static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 60;
    private static final int MIN_PENDING_ACQUIRES = 256;
    private static final int PENDING_MULTIPLIER = 32;

    private static final ByteBufFrameDecoder<ExtPluginProtocol.Frame> RAW_FRAME_DECODER = (type, payloadBuf) -> {
        int len = payloadBuf.readableBytes();
        if (len == 0) {
            return new ExtPluginProtocol.Frame(type, ExtPluginProtocol.EMPTY_PAYLOAD);
        }
        byte[] payload = new byte[len];
        payloadBuf.getBytes(payloadBuf.readerIndex(), payload);
        return new ExtPluginProtocol.Frame(type, payload);
    };

    private final ExtPluginEndpoint endpoint;
    private final int maxPoolSize;
    private final int maxPendingAcquires;
    private final int idleTimeoutSeconds;
    private final IoTransport fallbackTransport;
    private final ExtPluginJdkUdsTransport jdkUdsFallback;
    private final EventLoop defaultFallbackLoop;
    private final Class<? extends Channel> defaultChannelClass;
    private final ConcurrentHashMap<EventLoop, ExtPluginEventLoopPool> loopPools = new ConcurrentHashMap<>();
    private final Set<Channel> liveChannels = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger createdCount = new AtomicInteger();

    public ExtPluginTransportPool(ExtPluginEndpoint endpoint, int maxPoolSize) {
        this(endpoint, maxPoolSize, IoTransport.current(), DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    ExtPluginTransportPool(
            ExtPluginEndpoint endpoint,
            int maxPoolSize,
            IoTransport transport,
            int idleTimeoutSeconds) {
        this.endpoint = Checks.isNotNull(endpoint, () -> new IllegalArgumentException("endpoint 不能为空"));
        this.maxPoolSize = Checks.isPositive(maxPoolSize, () -> new IllegalArgumentException("poolSize 必须大于 0"));
        this.maxPendingAcquires = Math.max(MIN_PENDING_ACQUIRES, this.maxPoolSize * PENDING_MULTIPLIER);
        this.idleTimeoutSeconds = Math.max(1, idleTimeoutSeconds);
        this.fallbackTransport = transport == null ? IoTransport.current() : transport;
        boolean nativeUdsSupported = this.fallbackTransport == IoTransport.EPOLL
                || this.fallbackTransport == IoTransport.KQUEUE;

        if (!this.endpoint.isTcp() && !nativeUdsSupported) {
            this.jdkUdsFallback = new ExtPluginJdkUdsTransport(this.endpoint, this.maxPoolSize);
            this.defaultFallbackLoop = null;
            this.defaultChannelClass = null;
        } else {
            this.jdkUdsFallback = null;
            this.defaultFallbackLoop = SharedFallbackLoops.nextEventLoop(this.fallbackTransport);
            this.defaultChannelClass = channelClassFor(this.fallbackTransport, this.endpoint.isTcp());
        }
    }

    /** 响应帧原位流式解码回调：在释放 {@link ByteBuf} 之前直接消费载荷字节。 */
    @FunctionalInterface
    interface ByteBufFrameDecoder<T> {
        T decode(int frameType, ByteBuf payloadBuf) throws IOException;
    }

    /** 同步发送并接收完整 RVRP 帧（主要用于测试与命令行工具，切勿在所属 Netty EventLoop 线程调用）。 */
    public ExtPluginProtocol.Frame exchange(int requestType, byte[] payload, long deadlineNanos) throws IOException {
        ensureOpen();
        ByteBuf requestFrame = ExtPluginProtocol.encodeFrameBuf(PooledByteBufAllocator.DEFAULT, requestType, payload);
        return awaitExchange(
                exchangeFrameAsync(requestFrame, deadlineNanos, null, RAW_FRAME_DECODER),
                deadlineNanos);
    }

    /** 异步发送已编码的池化 {@link ByteBuf} 帧（调用后缓冲所有权移交本池并保证释放）。 */
    <T> CompletableFuture<T> exchangeFrameAsync(
            ByteBuf requestFrame,
            long deadlineNanos,
            EventLoop preferredEventLoop,
            ByteBufFrameDecoder<T> decoder) {
        if (requestFrame == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("requestFrame 不能为空"));
        }
        if (closed.get()) {
            ExtPluginEventLoopPool.releaseQuietly(requestFrame);
            return CompletableFuture.failedFuture(new IOException("外部插件连接池已关闭"));
        }
        if (System.nanoTime() >= deadlineNanos) {
            ExtPluginEventLoopPool.releaseQuietly(requestFrame);
            return CompletableFuture.failedFuture(new SocketTimeoutException("外部插件请求在排队阶段已超时"));
        }
        if (jdkUdsFallback != null) {
            return jdkUdsFallback.exchangeAsync(requestFrame, deadlineNanos, preferredEventLoop, decoder);
        }

        TargetBinding binding = resolveTargetBinding(preferredEventLoop);
        ExtPluginEventLoopPool loopPool = loopPools.computeIfAbsent(
                binding.loop,
                loop -> new ExtPluginEventLoopPool(
                        endpoint,
                        loop,
                        binding.channelClass,
                        maxPoolSize,
                        maxPendingAcquires,
                        idleTimeoutSeconds,
                        liveChannels,
                        closed,
                        createdCount));
        if (closed.get()) {
            ExtPluginEventLoopPool.releaseQuietly(requestFrame);
            return CompletableFuture.failedFuture(new IOException("外部插件连接池已关闭"));
        }

        ExtPluginEventLoopPool.Exchange<T> exchange =
                new ExtPluginEventLoopPool.Exchange<>(requestFrame, deadlineNanos, decoder);
        if (binding.loop.inEventLoop()) {
            loopPool.submit(exchange);
        } else {
            try {
                binding.loop.execute(() -> loopPool.submit(exchange));
            } catch (RejectedExecutionException ex) {
                exchange.fail(new IOException("外部插件 EventLoop 已关闭，拒绝调用", ex));
            }
        }
        return exchange.future;
    }

    /** 兼容 {@link ByteBuffer} 输入的异步帧交换。 */
    <T> CompletableFuture<T> exchangeFrameAsync(
            ByteBuffer requestFrame,
            long deadlineNanos,
            EventLoop preferredEventLoop,
            ByteBufFrameDecoder<T> decoder) {
        if (requestFrame == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("requestFrame 不能为空"));
        }
        ByteBuf buf = Unpooled.wrappedBuffer(requestFrame.duplicate());
        return exchangeFrameAsync(buf, deadlineNanos, preferredEventLoop, decoder);
    }

    /** 同步等待异步交换结果并精确还原原始异常类型。 */
    <T> T awaitExchange(CompletableFuture<T> future, long deadlineNanos) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        long waitNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(50L), remainingNanos + TimeUnit.SECONDS.toNanos(1L));
        try {
            return future.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("外部插件调用被中断");
            interrupted.initCause(ex);
            throw interrupted;
        } catch (TimeoutException ex) {
            throw new SocketTimeoutException("等待外部插件响应超时");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("外部插件调用失败: " + (cause == null ? ex.getMessage() : cause.getMessage()), cause);
        }
    }

    /** 当前是否启用了 Netty 原生 DomainSocketChannel（UDS 端点为 true 表示原生 Epoll/KQueue）。 */
    public boolean isUsingNativeUds() {
        return !endpoint.isTcp() && jdkUdsFallback == null;
    }

    /** 当前空闲连接数（用于观测与测试）。 */
    public int idleCount() {
        if (closed.get()) {
            return 0;
        }
        if (jdkUdsFallback != null) {
            return jdkUdsFallback.idleCount();
        }
        int total = 0;
        for (ExtPluginEventLoopPool loopPool : loopPools.values()) {
            total += loopPool.idleSize;
        }
        return total;
    }

    /** 累计新建的连接数（用于验证长连接复用）。 */
    public int totalCreatedConnections() {
        if (jdkUdsFallback != null) {
            return jdkUdsFallback.totalCreatedConnections();
        }
        return createdCount.get();
    }

    /** 当前活跃/存活的底层连接总数。 */
    public int liveConnectionCount() {
        if (closed.get()) {
            return 0;
        }
        if (jdkUdsFallback != null) {
            return jdkUdsFallback.liveConnectionCount();
        }
        return liveChannels.size();
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (jdkUdsFallback != null) {
            jdkUdsFallback.close();
            return;
        }
        for (Channel channel : liveChannels) {
            ExtPluginEventLoopPool.closeQuietly(channel);
        }
        liveChannels.clear();
        for (ExtPluginEventLoopPool loopPool : loopPools.values()) {
            loopPool.close();
        }
        loopPools.clear();
    }

    private void ensureOpen() throws IOException {
        if (closed.get()) {
            throw new IOException("外部插件连接池已关闭");
        }
    }

    private TargetBinding resolveTargetBinding(EventLoop preferred) {
        if (preferred != null && !preferred.isShuttingDown()) {
            EventLoopGroup parent = preferred.parent();
            if (parent instanceof EpollEventLoopGroup) {
                return new TargetBinding(
                        preferred,
                        endpoint.isTcp() ? EpollSocketChannel.class : EpollDomainSocketChannel.class);
            }
            if (parent instanceof KQueueEventLoopGroup) {
                return new TargetBinding(
                        preferred,
                        endpoint.isTcp() ? KQueueSocketChannel.class : KQueueDomainSocketChannel.class);
            }
            if (endpoint.isTcp() && parent instanceof NioEventLoopGroup) {
                return new TargetBinding(preferred, NioSocketChannel.class);
            }
        }
        return new TargetBinding(defaultFallbackLoop, defaultChannelClass);
    }

    private static Class<? extends Channel> channelClassFor(IoTransport transport, boolean tcp) {
        if (tcp) {
            return transport.clientChannelClass();
        }
        return switch (transport) {
            case EPOLL -> EpollDomainSocketChannel.class;
            case KQUEUE -> KQueueDomainSocketChannel.class;
            case NIO -> throw new IllegalStateException("NIO 传输不支持 Netty 原生 DomainSocketChannel");
        };
    }

    private record TargetBinding(EventLoop loop, Class<? extends Channel> channelClass) {
    }

    /** 按传输族懒加载的轻量守护 EventLoopGroup（仅在无兼容入站 EventLoop 时使用）。 */
    private static final class SharedFallbackLoops {

        private static final int THREADS = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        private static final String THREAD_POOL_NAME = "rover-ext-plugin-io";

        private static volatile EventLoopGroup epollGroup;
        private static volatile EventLoopGroup kqueueGroup;
        private static volatile EventLoopGroup nioGroup;

        private SharedFallbackLoops() {
        }

        static EventLoop nextEventLoop(IoTransport transport) {
            return switch (transport) {
                case EPOLL -> epoll().next();
                case KQUEUE -> kqueue().next();
                case NIO -> nio().next();
            };
        }

        private static EventLoopGroup epoll() {
            EventLoopGroup g = epollGroup;
            if (g == null) {
                synchronized (SharedFallbackLoops.class) {
                    g = epollGroup;
                    if (g == null) {
                        g = new EpollEventLoopGroup(THREADS, new DefaultThreadFactory(THREAD_POOL_NAME, true));
                        epollGroup = g;
                    }
                }
            }
            return g;
        }

        private static EventLoopGroup kqueue() {
            EventLoopGroup g = kqueueGroup;
            if (g == null) {
                synchronized (SharedFallbackLoops.class) {
                    g = kqueueGroup;
                    if (g == null) {
                        g = new KQueueEventLoopGroup(THREADS, new DefaultThreadFactory(THREAD_POOL_NAME, true));
                        kqueueGroup = g;
                    }
                }
            }
            return g;
        }

        private static EventLoopGroup nio() {
            EventLoopGroup g = nioGroup;
            if (g == null) {
                synchronized (SharedFallbackLoops.class) {
                    g = nioGroup;
                    if (g == null) {
                        g = new NioEventLoopGroup(THREADS, new DefaultThreadFactory(THREAD_POOL_NAME, true));
                        nioGroup = g;
                    }
                }
            }
            return g;
        }
    }
}
