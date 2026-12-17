package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import com.rover.gateway.core.server.IoTransport;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.EventLoop;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 外部多语言插件异步 RPC 客户端：基于 Netty EventLoop 原生非阻塞通道池（TCP / Epoll &amp; KQueue UDS），
 * 优先复用入站 {@link EventLoop} 实现 0 线程切换与零拷贝池化 {@link ByteBuf} 帧收发，
 * 彻底消除独立阻塞线程池与跨线程 hop。
 */
public final class ExtPluginClient implements AutoCloseable {

    private static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 60;

    private static final ExtPluginTransportPool.ByteBufFrameDecoder<ExtPluginResponse> RESPONSE_DECODER =
            (type, payloadBuf) -> {
                if (type == ExtPluginProtocol.TYPE_RESP_CALL) {
                    return ExtPluginProtocol.decodeResponse(payloadBuf);
                }
                if (type == ExtPluginProtocol.TYPE_ERROR) {
                    throw new ExtPluginProtocolException(
                            "外部插件 Runner 返回错误: " + ExtPluginProtocol.decodeErrorMessage(payloadBuf));
                }
                throw new ExtPluginProtocolException("收到非预期的 RVRP 响应消息类型: " + type);
            };

    private static final ExtPluginTransportPool.ByteBufFrameDecoder<Boolean> PONG_DECODER =
            (type, payloadBuf) -> type == ExtPluginProtocol.TYPE_PONG;

    private final ExtPluginEndpoint endpoint;
    private final int timeoutMillis;
    private final ExtPluginTransportPool pool;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ExtPluginClient(ExtPluginEndpoint endpoint, int timeoutMillis, int poolSize) {
        this(endpoint, timeoutMillis, poolSize, IoTransport.current());
    }

    ExtPluginClient(ExtPluginEndpoint endpoint, int timeoutMillis, int poolSize, IoTransport transport) {
        this.endpoint = Checks.isNotNull(endpoint, () -> new IllegalArgumentException("endpoint 不能为空"));
        this.timeoutMillis = Checks.isPositive(
                timeoutMillis, () -> new IllegalArgumentException("timeoutMillis 必须大于 0"));
        int validPoolSize = Checks.isPositive(
                poolSize, () -> new IllegalArgumentException("poolSize 必须大于 0"));
        this.pool = new ExtPluginTransportPool(endpoint, validPoolSize, transport, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    /** 异步调用外部 Runner（无入站 EventLoop 时使用轻量共享 Netty EventLoop 执行非阻塞 I/O）。 */
    public CompletableFuture<ExtPluginResponse> callAsync(ExtPluginRequest request) {
        return callAsync(request, null);
    }

    /** 异步调用外部 Runner，优先在调用方传入的入站 {@link EventLoop} 上执行非阻塞 I/O（0 线程切换）。 */
    public CompletableFuture<ExtPluginResponse> callAsync(ExtPluginRequest request, EventLoop preferredEventLoop) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("外部插件客户端已关闭"));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ByteBuf requestFrame;
        try {
            requestFrame = ExtPluginProtocol.encodeRequestFrameBuf(PooledByteBufAllocator.DEFAULT, request);
        } catch (ExtPluginProtocolException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        return pool.exchangeFrameAsync(requestFrame, deadlineNanos, preferredEventLoop, RESPONSE_DECODER);
    }

    /** 异步发送已预编码的池化 {@link ByteBuf} 请求帧（含 10B 帧头）；调用后缓冲所有权归属本客户端并保证释放。 */
    public CompletableFuture<ExtPluginResponse> callAsyncFrame(ByteBuf requestFrame, EventLoop preferredEventLoop) {
        if (requestFrame == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("requestFrame 不能为空"));
        }
        if (closed.get()) {
            if (requestFrame.refCnt() > 0) {
                requestFrame.release();
            }
            return CompletableFuture.failedFuture(new IOException("外部插件客户端已关闭"));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        return pool.exchangeFrameAsync(requestFrame, deadlineNanos, preferredEventLoop, RESPONSE_DECODER);
    }

    /** 异步发送已预编码的完整 RVRP 请求帧（兼容 {@link ByteBuffer} 调用方）。 */
    public CompletableFuture<ExtPluginResponse> callAsyncFrame(ByteBuffer requestFrame) {
        return callAsyncFrame(requestFrame, null);
    }

    /** 异步发送已预编码的完整 RVRP 请求帧，并指定优先复用的入站 {@link EventLoop}。 */
    public CompletableFuture<ExtPluginResponse> callAsyncFrame(ByteBuffer requestFrame, EventLoop preferredEventLoop) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IOException("外部插件客户端已关闭"));
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        return pool.exchangeFrameAsync(requestFrame, deadlineNanos, preferredEventLoop, RESPONSE_DECODER);
    }

    /** 同步调用外部 Runner（主要用于测试与命令行工具，切勿在所属 Netty EventLoop 直接调用）。 */
    public ExtPluginResponse call(ExtPluginRequest request) throws IOException {
        if (closed.get()) {
            throw new IOException("外部插件客户端已关闭");
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ByteBuf requestFrame = ExtPluginProtocol.encodeRequestFrameBuf(PooledByteBufAllocator.DEFAULT, request);
        return pool.awaitExchange(
                pool.exchangeFrameAsync(requestFrame, deadlineNanos, null, RESPONSE_DECODER),
                deadlineNanos);
    }

    /** 发送 PING 探活帧并校验 Runner 返回 PONG。 */
    public CompletableFuture<Boolean> pingAsync() {
        return pingAsync(null);
    }

    /** 发送 PING 探活帧并校验 Runner 返回 PONG，优先复用指定 {@link EventLoop}。 */
    public CompletableFuture<Boolean> pingAsync(EventLoop preferredEventLoop) {
        if (closed.get()) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ByteBuf pingFrame;
        try {
            pingFrame = ExtPluginProtocol.encodeFrameBuf(
                    PooledByteBufAllocator.DEFAULT,
                    ExtPluginProtocol.TYPE_PING,
                    ExtPluginProtocol.EMPTY_PAYLOAD);
        } catch (ExtPluginProtocolException ex) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return pool.exchangeFrameAsync(pingFrame, deadlineNanos, preferredEventLoop, PONG_DECODER)
                .handle((ok, err) -> err == null && Boolean.TRUE.equals(ok));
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
    }
}
