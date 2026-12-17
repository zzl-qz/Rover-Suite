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
import java.util.Arrays;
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
 *   <li>每条连接持有独立非阻塞 {@link SocketChannel}、专属 {@link Selector} 与 4 KiB 复用读缓冲，
 *       稳态下保持 {@link SelectionKey#OP_READ} 消除冗余 {@code epoll_ctl}，单次 {@code read()} 即可
 *       同时读入 10B 帧头与完整短载荷并直接原位流式解码；</li>
 *   <li>任何超时、EOF 或协议异常立即关闭并驱逐坏连接；复用空闲连接若在收到响应前遇到对端静默关闭，自动重连重试一次；</li>
 *   <li>{@link #close()} 幂等关闭全部空闲与在途连接，防止热更新/停机泄漏文件描述符。</li>
 * </ul>
 */
public final class ExtPluginTransportPool implements AutoCloseable {

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final int READ_BUFFER_BYTES = 4096;

    private static final FrameHandler<ExtPluginProtocol.Frame> RAW_FRAME_HANDLER = (type, buffer, offset, length) -> {
        byte[] payload = length == 0
                ? ExtPluginProtocol.EMPTY_PAYLOAD
                : Arrays.copyOfRange(buffer, offset, offset + length);
        return new ExtPluginProtocol.Frame(type, payload);
    };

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

    /** 响应帧原位解码回调：在连接归还前直接消费读缓冲切片，避免额外 payload 数组拷贝。 */
    @FunctionalInterface
    interface FrameHandler<T> {
        T handle(int frameType, byte[] buffer, int offset, int length) throws IOException;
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
        return exchangeFrame(requestFrame, deadlineNanos, RAW_FRAME_HANDLER);
    }

    /** 直接发送已含 10B 帧头的请求缓冲，并在复用读缓冲上原位解码响应。 */
    <T> T exchangeFrame(ByteBuffer requestFrame, long deadlineNanos, FrameHandler<T> handler) throws IOException {
        ensureOpen();
        acquirePermit(deadlineNanos);
        try {
            ensureOpen();
            PooledConnection borrowed = pollHealthyIdle();
            if (borrowed != null) {
                return exchangeWithStaleRetry(borrowed, requestFrame, deadlineNanos, handler);
            }
            PooledConnection fresh = openConnection(deadlineNanos);
            return exchangeOnConnection(fresh, requestFrame, deadlineNanos, handler);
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

    private <T> T exchangeWithStaleRetry(
            PooledConnection reused,
            ByteBuffer requestFrame,
            long deadlineNanos,
            FrameHandler<T> handler) throws IOException {
        boolean succeeded = false;
        try {
            T result = reused.sendAndReceive(requestFrame.duplicate(), deadlineNanos, handler);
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
            return exchangeOnConnection(fresh, requestFrame.duplicate(), deadlineNanos, handler);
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
            FrameHandler<T> handler) throws IOException {
        boolean succeeded = false;
        try {
            T result = connection.sendAndReceive(requestFrame, deadlineNanos, handler);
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

    /** 封装单条非阻塞 SocketChannel、专属 Selector 与 4 KiB 复用读缓冲，确保超时可控且消除冗余系统调用。 */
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
                // 稳态长连接长期保持 OP_READ，避免每次 RPC 反复调用 interestOps 触发 epoll_ctl。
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

        <T> T sendAndReceive(ByteBuffer requestFrame, long deadlineNanos, FrameHandler<T> handler) throws IOException {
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
                    return handler.handle(header.type(), rawRead, ExtPluginProtocol.HEADER_BYTES, payloadLength);
                }

                // 超过 4 KiB 的大响应载荷路径：先搬移已读入的前缀，再补读剩余字节。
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
                return handler.handle(header.type(), payload, 0, payloadLength);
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
