package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 外部插件持久化连接池：支持 Unix Domain Socket 与 TCP 长连接复用。
 *
 * <p>关键设计：
 * <ul>
 *   <li>通过 {@link ArrayBlockingQueue} 缓存空闲连接，并用 {@link Semaphore} 严格限制总连接数上限；</li>
 *   <li>每条连接持有独立非阻塞 {@link SocketChannel} 与 {@link Selector}，以绝对截止时间
 *       {@code deadlineNanos} 精准控制建连、写帧与读帧超时（同时兼容 JDK 17 Unix Socket 与 TCP）；</li>
 *   <li>任何超时、EOF 或协议异常立即关闭并驱逐坏连接；复用空闲连接若在收到响应前遇到对端静默关闭，自动重连重试一次；</li>
 *   <li>{@link #close()} 幂等关闭全部空闲与在途连接，防止热更新/停机泄漏文件描述符。</li>
 * </ul>
 */
public final class ExtPluginTransportPool implements AutoCloseable {

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final ExtPluginEndpoint endpoint;
    private final int maxPoolSize;
    private final ArrayBlockingQueue<PooledConnection> idleConnections;
    private final Semaphore permits;
    private final Set<PooledConnection> liveConnections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger createdCount = new AtomicInteger();

    public ExtPluginTransportPool(ExtPluginEndpoint endpoint, int maxPoolSize) {
        this.endpoint = Checks.isNotNull(endpoint, () -> new IllegalArgumentException("endpoint 不能为空"));
        this.maxPoolSize = Checks.isPositive(maxPoolSize, () -> new IllegalArgumentException("poolSize 必须大于 0"));
        this.idleConnections = new ArrayBlockingQueue<>(maxPoolSize);
        this.permits = new Semaphore(maxPoolSize);
    }

    /**
     * 借用或新建一条连接，完成一次完整的 RVRP 请求-响应帧交换，并在成功后归还连接池。
     *
     * @param requestType   请求消息类型（如 {@link ExtPluginProtocol#TYPE_REQ_CALL}）
     * @param payload       已编码载荷字节
     * @param deadlineNanos 本次调用绝对超时时间（{@link System#nanoTime()} 基准）
     * @return Runner 返回的完整帧
     */
    public ExtPluginProtocol.Frame exchange(int requestType, byte[] payload, long deadlineNanos) throws IOException {
        ensureOpen();
        ByteBuffer requestFrame = ExtPluginProtocol.encodeFrame(requestType, payload);
        acquirePermit(deadlineNanos);
        try {
            ensureOpen();
            PooledConnection borrowed = pollHealthyIdle();
            if (borrowed != null) {
                return exchangeWithStaleRetry(borrowed, requestFrame, deadlineNanos);
            }
            PooledConnection fresh = openConnection(deadlineNanos);
            return exchangeOnConnection(fresh, requestFrame, deadlineNanos);
        } finally {
            permits.release();
        }
    }

    /** 当前空闲连接数（用于观测与测试）。 */
    public int idleCount() {
        return idleConnections.size();
    }

    /** 累计新建的连接数（用于验证长连接复用）。 */
    public int totalCreatedConnections() {
        return createdCount.get();
    }

    /** 当前活跃/存活的底层连接总数。 */
    public int liveConnectionCount() {
        return liveConnections.size();
    }

    public boolean isClosed() {
        return closed.get();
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
    }

    private ExtPluginProtocol.Frame exchangeWithStaleRetry(
            PooledConnection reused,
            ByteBuffer requestFrame,
            long deadlineNanos) throws IOException {
        boolean succeeded = false;
        try {
            ExtPluginProtocol.Frame frame = reused.sendAndReceive(requestFrame.duplicate(), deadlineNanos);
            succeeded = true;
            return frame;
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
            return exchangeOnConnection(fresh, requestFrame.duplicate(), deadlineNanos);
        } catch (RuntimeException ex) {
            evict(reused);
            throw ex;
        } finally {
            if (succeeded) {
                returnOrClose(reused);
            }
        }
    }

    private ExtPluginProtocol.Frame exchangeOnConnection(
            PooledConnection connection,
            ByteBuffer requestFrame,
            long deadlineNanos) throws IOException {
        boolean succeeded = false;
        try {
            ExtPluginProtocol.Frame frame = connection.sendAndReceive(requestFrame, deadlineNanos);
            succeeded = true;
            return frame;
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

    /** 封装单条非阻塞 SocketChannel 与专属 Selector，确保任意阶段超时均可立即中止并释放。 */
    private static final class PooledConnection {

        private final SocketChannel channel;
        private final Selector selector;
        private final SelectionKey key;
        private final ByteBuffer headerBuf = ByteBuffer.allocate(ExtPluginProtocol.HEADER_BYTES);
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile boolean receivedResponseBytes;

        private PooledConnection(SocketChannel channel, Selector selector, SelectionKey key) {
            this.channel = channel;
            this.selector = selector;
            this.key = key;
        }

        static PooledConnection connect(ExtPluginEndpoint endpoint, long deadlineNanos) throws IOException {
            SocketChannel channel = endpoint.openChannel();
            Selector selector = null;
            try {
                selector = Selector.open();
                SelectionKey key = channel.register(selector, 0);
                PooledConnection connection = new PooledConnection(channel, selector, key);
                if (!channel.connect(endpoint.resolveAddress())) {
                    key.interestOps(SelectionKey.OP_CONNECT);
                    while (!channel.finishConnect()) {
                        connection.selectUntilReady(deadlineNanos, "连接外部插件超时: " + endpoint.raw());
                    }
                    key.interestOps(0);
                }
                return connection;
            } catch (IOException | RuntimeException ex) {
                closeResources(channel, selector);
                throw wrapClosedException(ex);
            }
        }

        boolean receivedResponseBytesOnLastCall() {
            return receivedResponseBytes;
        }

        ExtPluginProtocol.Frame sendAndReceive(ByteBuffer requestFrame, long deadlineNanos) throws IOException {
            receivedResponseBytes = false;
            try {
                writeFully(requestFrame, deadlineNanos);
                headerBuf.clear();
                readFully(headerBuf, deadlineNanos, true);
                headerBuf.flip();
                ExtPluginProtocol.FrameHeader header = ExtPluginProtocol.decodeHeader(headerBuf);
                byte[] payload = header.payloadLength() == 0
                        ? ExtPluginProtocol.EMPTY_PAYLOAD
                        : new byte[header.payloadLength()];
                if (payload.length > 0) {
                    readFully(ByteBuffer.wrap(payload), deadlineNanos, false);
                }
                return new ExtPluginProtocol.Frame(header.type(), payload);
            } catch (ClosedChannelException | ClosedSelectorException | CancelledKeyException ex) {
                throw new IOException("外部插件连接已关闭", ex);
            }
        }

        private void writeFully(ByteBuffer buffer, long deadlineNanos) throws IOException {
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
                key.interestOps(SelectionKey.OP_WRITE);
                selectUntilReady(deadlineNanos, "写入外部插件请求帧超时");
                key.interestOps(0);
            }
        }

        private void readFully(ByteBuffer buffer, long deadlineNanos, boolean trackFirstByte) throws IOException {
            while (buffer.hasRemaining()) {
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
                key.interestOps(SelectionKey.OP_READ);
                selectUntilReady(deadlineNanos, "读取外部插件响应帧超时");
                key.interestOps(0);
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
