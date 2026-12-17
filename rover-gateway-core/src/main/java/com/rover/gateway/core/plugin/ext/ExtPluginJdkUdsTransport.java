package com.rover.gateway.core.plugin.ext;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoop;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 无原生 Epoll/KQueue 传输（纯 NIO 环境）下的 JDK 17 {@code UnixDomainSocketAddress} 平滑回退通道池。
 *
 * <p>仅当端点为 {@code unix://} 且当前环境不可用原生 Epoll/KQueue 时才会被实例化；
 * Linux Epoll 与 macOS KQueue 环境完全走 Netty 原生 DomainSocketChannel，不创建本回退池与线程。</p>
 */
final class ExtPluginJdkUdsTransport implements AutoCloseable {

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final int READ_BUFFER_BYTES = 4096;
    private static final int MIN_QUEUE_CAPACITY = 256;
    private static final int QUEUE_MULTIPLIER = 16;
    private static final long WORKER_KEEP_ALIVE_SECONDS = 60L;
    private static final AtomicInteger POOL_SEQUENCE = new AtomicInteger();

    private final ExtPluginEndpoint endpoint;
    private final int maxPoolSize;
    private final ArrayBlockingQueue<PooledConnection> idleConnections;
    private final Semaphore permits;
    private final Set<PooledConnection> liveConnections = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger createdCount = new AtomicInteger();

    ExtPluginJdkUdsTransport(ExtPluginEndpoint endpoint, int maxPoolSize) {
        this.endpoint = endpoint;
        this.maxPoolSize = maxPoolSize;
        this.idleConnections = new ArrayBlockingQueue<>(maxPoolSize);
        this.permits = new Semaphore(maxPoolSize);
        this.executor = createFallbackExecutor(maxPoolSize);
    }

    <T> CompletableFuture<T> exchangeAsync(
            ByteBuf requestFrame,
            long deadlineNanos,
            EventLoop preferredEventLoop,
            ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) {
        byte[] requestBytes;
        try {
            requestBytes = new byte[requestFrame.readableBytes()];
            requestFrame.getBytes(requestFrame.readerIndex(), requestBytes);
        } finally {
            if (requestFrame.refCnt() > 0) {
                requestFrame.release();
            }
        }
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("外部插件连接池已关闭"));
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        ByteBuffer requestBuffer = ByteBuffer.wrap(requestBytes);
        try {
            executor.execute(() -> {
                try {
                    T result = exchangeBlocking(requestBuffer, deadlineNanos, decoder);
                    completeOnPreferredLoop(future, result, null, preferredEventLoop);
                } catch (Throwable ex) {
                    completeOnPreferredLoop(future, null, ex, preferredEventLoop);
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(new IOException("外部插件 UDS 回退队列饱和，拒绝调用", ex));
        }
        return future;
    }

    int idleCount() {
        return closed.get() ? 0 : idleConnections.size();
    }

    int totalCreatedConnections() {
        return createdCount.get();
    }

    int liveConnectionCount() {
        return closed.get() ? 0 : liveConnections.size();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        PooledConnection idle;
        while ((idle = idleConnections.poll()) != null) {
            evict(idle);
        }
        for (PooledConnection active : liveConnections) {
            evict(active);
        }
        liveConnections.clear();
        executor.shutdownNow();
    }

    private <T> T exchangeBlocking(
            ByteBuffer requestFrame,
            long deadlineNanos,
            ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) throws IOException {
        ensureOpen();
        acquirePermit(deadlineNanos);
        try {
            ensureOpen();
            PooledConnection borrowed = pollHealthyIdle();
            if (borrowed != null) {
                return exchangeWithStaleRetry(borrowed, requestFrame, deadlineNanos, decoder);
            }
            PooledConnection fresh = openConnection(deadlineNanos);
            return exchangeOnConnection(fresh, requestFrame, deadlineNanos, decoder);
        } finally {
            permits.release();
        }
    }

    private <T> T exchangeWithStaleRetry(
            PooledConnection reused,
            ByteBuffer requestFrame,
            long deadlineNanos,
            ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) throws IOException {
        boolean succeeded = false;
        try {
            T result = reused.sendAndReceive(requestFrame.duplicate(), deadlineNanos, decoder);
            succeeded = true;
            return result;
        } catch (InterruptedIOException | ExtPluginProtocolException ex) {
            evict(reused);
            throw ex;
        } catch (IOException ex) {
            boolean receivedAnyBytes = reused.receivedResponseBytesOnLastCall();
            evict(reused);
            if (receivedAnyBytes || closed.get() || System.nanoTime() >= deadlineNanos) {
                throw ex;
            }
            PooledConnection fresh = openConnection(deadlineNanos);
            return exchangeOnConnection(fresh, requestFrame.duplicate(), deadlineNanos, decoder);
        } catch (RuntimeException ex) {
            evict(reused);
            throw ex;
        } finally {
            if (succeeded) {
                returnOrClose(reused);
            }
        }
    }

    private <T> T exchangeOnConnection(
            PooledConnection connection,
            ByteBuffer requestFrame,
            long deadlineNanos,
            ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) throws IOException {
        boolean succeeded = false;
        try {
            T result = connection.sendAndReceive(requestFrame, deadlineNanos, decoder);
            succeeded = true;
            return result;
        } catch (IOException | RuntimeException ex) {
            evict(connection);
            throw ex;
        } finally {
            if (succeeded) {
                returnOrClose(connection);
            }
        }
    }

    private void acquirePermit(long deadlineNanos) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new SocketTimeoutException("等待外部插件连接池许可超时");
        }
        try {
            if (!permits.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS)) {
                throw new SocketTimeoutException("外部插件连接池耗尽（poolSize=" + maxPoolSize + "）");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("等待外部插件连接池许可被中断");
            interrupted.initCause(ex);
            throw interrupted;
        }
    }

    private PooledConnection pollHealthyIdle() {
        while (true) {
            PooledConnection candidate = idleConnections.poll();
            if (candidate == null) {
                return null;
            }
            if (candidate.isOpen()) {
                return candidate;
            }
            evict(candidate);
        }
    }

    private PooledConnection openConnection(long deadlineNanos) throws IOException {
        ensureOpen();
        PooledConnection connection = PooledConnection.connect(endpoint, deadlineNanos);
        liveConnections.add(connection);
        createdCount.incrementAndGet();
        if (closed.get()) {
            evict(connection);
            throw new IOException("外部插件连接池已关闭");
        }
        return connection;
    }

    private void returnOrClose(PooledConnection connection) {
        if (closed.get() || !connection.isOpen() || !idleConnections.offer(connection)) {
            evict(connection);
        }
    }

    private void evict(PooledConnection connection) {
        liveConnections.remove(connection);
        connection.closeQuietly();
    }

    private void ensureOpen() throws IOException {
        if (closed.get()) {
            throw new IOException("外部插件连接池已关闭");
        }
    }

    private static <T> void completeOnPreferredLoop(
            CompletableFuture<T> future,
            T value,
            Throwable error,
            EventLoop preferredEventLoop) {
        if (preferredEventLoop != null && !preferredEventLoop.inEventLoop()) {
            try {
                preferredEventLoop.execute(() -> finishFuture(future, value, error));
                return;
            } catch (RejectedExecutionException ignored) {
                // 回退当前线程完成，避免丢弃响应
            }
        }
        finishFuture(future, value, error);
    }

    private static <T> void finishFuture(CompletableFuture<T> future, T value, Throwable error) {
        if (error != null) {
            future.completeExceptionally(error);
        } else {
            future.complete(value);
        }
    }

    private static ExecutorService createFallbackExecutor(int poolSize) {
        int id = POOL_SEQUENCE.incrementAndGet();
        int queueCapacity = Math.max(MIN_QUEUE_CAPACITY, poolSize * QUEUE_MULTIPLIER);
        ThreadFactory factory = new DaemonThreadFactory("rover-ext-plugin-uds-" + id + "-");
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger seq = new AtomicInteger();

        private DaemonThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }

    private static final class PooledConnection {

        private final SocketChannel channel;
        private final Selector selector;
        private final SelectionKey key;
        private final ByteBuffer readBuf = ByteBuffer.allocate(READ_BUFFER_BYTES);
        private final AtomicBoolean closed = new AtomicBoolean();
        private int currentInterestOps;
        private volatile boolean receivedResponseBytes;

        private PooledConnection(SocketChannel channel, Selector selector, SelectionKey key, int initialOps) {
            this.channel = channel;
            this.selector = selector;
            this.key = key;
            this.currentInterestOps = initialOps;
        }

        static PooledConnection connect(ExtPluginEndpoint endpoint, long deadlineNanos) throws IOException {
            SocketChannel channel = endpoint.openChannel();
            Selector selector = null;
            try {
                selector = Selector.open();
                SelectionKey key = channel.register(selector, 0);
                PooledConnection connection = new PooledConnection(channel, selector, key, 0);
                if (!channel.connect(endpoint.resolveAddress())) {
                    connection.setInterestOps(SelectionKey.OP_CONNECT);
                    while (!channel.finishConnect()) {
                        connection.selectUntilReady(deadlineNanos, "连接外部插件超时: " + endpoint.raw());
                    }
                }
                connection.setInterestOps(SelectionKey.OP_READ);
                return connection;
            } catch (IOException | RuntimeException ex) {
                closeResources(channel, selector);
                throw wrapClosedException(ex);
            }
        }

        boolean receivedResponseBytesOnLastCall() {
            return receivedResponseBytes;
        }

        <T> T sendAndReceive(
                ByteBuffer requestFrame,
                long deadlineNanos,
                ExtPluginTransportPool.ByteBufFrameDecoder<T> decoder) throws IOException {
            receivedResponseBytes = false;
            try {
                writeFully(requestFrame, deadlineNanos);
                readBuf.clear();
                readAtLeast(readBuf, ExtPluginProtocol.HEADER_BYTES, deadlineNanos, true);
                byte[] rawRead = readBuf.array();
                ExtPluginProtocol.FrameHeader header = ExtPluginProtocol.decodeHeader(rawRead, 0);
                int payloadLength = header.payloadLength();
                int totalFrameBytes = ExtPluginProtocol.HEADER_BYTES + payloadLength;

                if (totalFrameBytes <= readBuf.capacity()) {
                    if (readBuf.position() < totalFrameBytes) {
                        readAtLeast(readBuf, totalFrameBytes, deadlineNanos, false);
                    }
                    if (readBuf.position() > totalFrameBytes) {
                        throw new ExtPluginProtocolException(
                                "收到超出 RVRP 帧声明长度的多余字节: " + readBuf.position() + " > " + totalFrameBytes);
                    }
                    ByteBuf payloadView = Unpooled.wrappedBuffer(rawRead, ExtPluginProtocol.HEADER_BYTES, payloadLength);
                    try {
                        return decoder.decode(header.type(), payloadView);
                    } finally {
                        payloadView.release();
                    }
                }

                byte[] payload = new byte[payloadLength];
                int alreadyRead = readBuf.position() - ExtPluginProtocol.HEADER_BYTES;
                if (alreadyRead > payloadLength) {
                    throw new ExtPluginProtocolException(
                            "收到超出 RVRP 帧声明长度的多余字节: " + alreadyRead + " > " + payloadLength);
                }
                if (alreadyRead > 0) {
                    System.arraycopy(rawRead, ExtPluginProtocol.HEADER_BYTES, payload, 0, alreadyRead);
                }
                if (alreadyRead < payloadLength) {
                    readFully(ByteBuffer.wrap(payload, alreadyRead, payloadLength - alreadyRead), deadlineNanos);
                }
                ByteBuf payloadView = Unpooled.wrappedBuffer(payload, 0, payloadLength);
                try {
                    return decoder.decode(header.type(), payloadView);
                } finally {
                    payloadView.release();
                }
            } catch (ClosedChannelException | ClosedSelectorException | CancelledKeyException ex) {
                throw new IOException("外部插件连接已关闭", ex);
            }
        }

        private void writeFully(ByteBuffer buffer, long deadlineNanos) throws IOException {
            boolean switchedToWrite = false;
            try {
                while (buffer.hasRemaining()) {
                    if (System.nanoTime() >= deadlineNanos) {
                        throw new SocketTimeoutException("写入外部插件请求帧超时");
                    }
                    int written = channel.write(buffer);
                    if (written > 0) {
                        continue;
                    }
                    if (written < 0) {
                        throw new EOFException("写入外部插件请求帧时连接已关闭");
                    }
                    if (!switchedToWrite) {
                        setInterestOps(SelectionKey.OP_WRITE);
                        switchedToWrite = true;
                    }
                    selectUntilReady(deadlineNanos, "写入外部插件请求帧超时");
                }
            } finally {
                if (switchedToWrite && key.isValid()) {
                    setInterestOps(SelectionKey.OP_READ);
                }
            }
        }

        private void readAtLeast(
                ByteBuffer buffer,
                int targetPosition,
                long deadlineNanos,
                boolean trackFirstByte) throws IOException {
            while (buffer.position() < targetPosition) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw new SocketTimeoutException("读取外部插件响应帧超时");
                }
                int read = channel.read(buffer);
                if (read < 0) {
                    throw new EOFException("读取外部插件响应帧时对端提前关闭连接");
                }
                if (read > 0) {
                    if (trackFirstByte) {
                        receivedResponseBytes = true;
                    }
                    continue;
                }
                setInterestOps(SelectionKey.OP_READ);
                selectUntilReady(deadlineNanos, "读取外部插件响应帧超时");
            }
        }

        private void readFully(ByteBuffer buffer, long deadlineNanos) throws IOException {
            while (buffer.hasRemaining()) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw new SocketTimeoutException("读取外部插件响应帧超时");
                }
                int read = channel.read(buffer);
                if (read < 0) {
                    throw new EOFException("读取外部插件响应帧时对端提前关闭连接");
                }
                if (read > 0) {
                    continue;
                }
                setInterestOps(SelectionKey.OP_READ);
                selectUntilReady(deadlineNanos, "读取外部插件响应帧超时");
            }
        }

        private void setInterestOps(int ops) {
            if (currentInterestOps != ops) {
                key.interestOps(ops);
                currentInterestOps = ops;
            }
        }

        private void selectUntilReady(long deadlineNanos, String timeoutMessage) throws IOException {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                throw new SocketTimeoutException(timeoutMessage);
            }
            long waitMillis = Math.max(1L, (remainingNanos + NANOS_PER_MILLI - 1L) / NANOS_PER_MILLI);
            selector.selectedKeys().clear();
            int ready = selector.select(waitMillis);
            if (closed.get()) {
                throw new IOException("外部插件连接已关闭");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("外部插件 I/O 被中断");
            }
            if (ready == 0 && System.nanoTime() >= deadlineNanos) {
                throw new SocketTimeoutException(timeoutMessage);
            }
        }

        boolean isOpen() {
            return !closed.get() && channel.isOpen() && selector.isOpen();
        }

        void closeQuietly() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                selector.wakeup();
            } catch (RuntimeException ignored) {
                // 忽略已关闭 Selector 的唤醒异常
            }
            closeResources(channel, selector);
        }

        private static void closeResources(SocketChannel channel, Selector selector) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // 尽力释放文件描述符
                }
            }
            if (selector != null) {
                try {
                    selector.close();
                } catch (IOException ignored) {
                    // 尽力释放 Selector 资源
                }
            }
        }

        private static IOException wrapClosedException(Throwable ex) {
            if (ex instanceof IOException io) {
                return io;
            }
            if (ex instanceof ClosedSelectorException || ex instanceof CancelledKeyException) {
                return new IOException("外部插件连接已关闭", ex);
            }
            if (ex instanceof RuntimeException runtime) {
                throw runtime;
            }
            return new IOException("外部插件连接失败", ex);
        }
    }
}
