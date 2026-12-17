package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 外部多语言插件异步 RPC 客户端：将全部阻塞 Socket 通信隔离在有界守护线程池中，
 * 绝不阻塞 Netty EventLoop 线程，并严格遵循单次调用超时与连接池资源回收。
 */
public final class ExtPluginClient implements AutoCloseable {

    private static final int MIN_QUEUE_CAPACITY = 256;
    private static final int QUEUE_MULTIPLIER = 16;
    private static final long WORKER_KEEP_ALIVE_SECONDS = 60L;
    private static final AtomicInteger CLIENT_SEQUENCE = new AtomicInteger();

    private static final ExtPluginTransportPool.FrameHandler<ExtPluginResponse> RESPONSE_DECODER =
            (type, buffer, offset, length) -> {
                if (type == ExtPluginProtocol.TYPE_RESP_CALL) {
                    return ExtPluginProtocol.decodeResponse(buffer, offset, length);
                }
                if (type == ExtPluginProtocol.TYPE_ERROR) {
                    throw new ExtPluginProtocolException(
                            "外部插件 Runner 返回错误: " + ExtPluginProtocol.decodeErrorMessage(buffer, offset, length));
                }
                throw new ExtPluginProtocolException("收到非预期的 RVRP 响应消息类型: " + type);
            };

    private static final ExtPluginTransportPool.FrameHandler<Boolean> PONG_DECODER =
            (type, buffer, offset, length) -> type == ExtPluginProtocol.TYPE_PONG;

    private final ExtPluginEndpoint endpoint;
    private final int timeoutMillis;
    private final ExtPluginTransportPool pool;
    private final ExecutorService ioExecutor;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ExtPluginClient(ExtPluginEndpoint endpoint, int timeoutMillis, int poolSize) {
        this.endpoint = Checks.isNotNull(endpoint, () -> new IllegalArgumentException("endpoint 不能为空"));
        this.timeoutMillis = Checks.isPositive(
                timeoutMillis, () -> new IllegalArgumentException("timeoutMillis 必须大于 0"));
        int validPoolSize = Checks.isPositive(
                poolSize, () -> new IllegalArgumentException("poolSize 必须大于 0"));
        this.pool = new ExtPluginTransportPool(endpoint, validPoolSize);
        this.ioExecutor = createBoundedDaemonExecutor(validPoolSize);
    }

    /** 异步调用外部 Runner，永远在有界守护工作线程执行 Socket I/O，不阻塞调用方 EventLoop。 */
    public CompletableFuture<ExtPluginResponse> callAsync(ExtPluginRequest request) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("外部插件客户端已关闭"));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CompletableFuture<ExtPluginResponse> future = new CompletableFuture<>();
        try {
            ioExecutor.execute(() -> {
                try {
                    future.complete(callWithDeadline(request, deadlineNanos));
                } catch (Throwable ex) {
                    future.completeExceptionally(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(new IOException("外部插件 I/O 队列饱和，拒绝调用", ex));
        }
        return future;
    }

    /**
     * 异步发送已预编码的完整 RVRP 请求帧（含 10B 帧头），供热路径插件跳过中间请求对象与二次拷贝。
     */
    public CompletableFuture<ExtPluginResponse> callAsyncFrame(ByteBuffer requestFrame) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("外部插件客户端已关闭"));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CompletableFuture<ExtPluginResponse> future = new CompletableFuture<>();
        try {
            ioExecutor.execute(() -> {
                try {
                    future.complete(callFrameWithDeadline(requestFrame, deadlineNanos));
                } catch (Throwable ex) {
                    future.completeExceptionally(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(new IOException("外部插件 I/O 队列饱和，拒绝调用", ex));
        }
        return future;
    }

    /** 同步调用外部 Runner（主要用于测试与命令行工具，切勿在 Netty EventLoop 直接调用）。 */
    public ExtPluginResponse call(ExtPluginRequest request) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        return callWithDeadline(request, deadlineNanos);
    }

    /** 发送 PING 探活帧并校验 Runner 返回 PONG。 */
    public CompletableFuture<Boolean> pingAsync() {
        if (closed.get()) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        try {
            ioExecutor.execute(() -> {
                try {
                    ByteBuffer pingFrame = ExtPluginProtocol.encodeFrame(
                            ExtPluginProtocol.TYPE_PING,
                            ExtPluginProtocol.EMPTY_PAYLOAD);
                    future.complete(pool.exchangeFrame(pingFrame, deadlineNanos, PONG_DECODER));
                } catch (Throwable ex) {
                    future.complete(Boolean.FALSE);
                }
            });
        } catch (RejectedExecutionException ex) {
            future.complete(Boolean.FALSE);
        }
        return future;
    }

    public ExtPluginEndpoint endpoint() {
        return endpoint;
    }

    public int timeoutMillis() {
        return timeoutMillis;
    }

    public ExtPluginTransportPool transportPool() {
        return pool;
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        pool.close();
        ioExecutor.shutdownNow();
    }

    private ExtPluginResponse callWithDeadline(ExtPluginRequest request, long deadlineNanos) throws IOException {
        if (closed.get()) {
            throw new IOException("外部插件客户端已关闭");
        }
        if (System.nanoTime() >= deadlineNanos) {
            throw new SocketTimeoutException("外部插件请求在排队阶段已超时");
        }
        ByteBuffer requestFrame = ExtPluginProtocol.encodeRequestFrame(request);
        return pool.exchangeFrame(requestFrame, deadlineNanos, RESPONSE_DECODER);
    }

    private ExtPluginResponse callFrameWithDeadline(ByteBuffer requestFrame, long deadlineNanos) throws IOException {
        if (closed.get()) {
            throw new IOException("外部插件客户端已关闭");
        }
        if (System.nanoTime() >= deadlineNanos) {
            throw new SocketTimeoutException("外部插件请求在排队阶段已超时");
        }
        return pool.exchangeFrame(requestFrame, deadlineNanos, RESPONSE_DECODER);
    }

    private static ExecutorService createBoundedDaemonExecutor(int poolSize) {
        int clientId = CLIENT_SEQUENCE.incrementAndGet();
        int queueCapacity = Math.max(MIN_QUEUE_CAPACITY, poolSize * QUEUE_MULTIPLIER);
        ThreadFactory factory = new DaemonThreadFactory("rover-ext-plugin-" + clientId + "-");
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class DaemonThreadFactory implements ThreadFactory {

        private final String prefix;
        private final AtomicInteger threadNum = new AtomicInteger();

        private DaemonThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + threadNum.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
