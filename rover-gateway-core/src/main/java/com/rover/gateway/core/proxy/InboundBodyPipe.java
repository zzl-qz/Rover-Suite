package com.rover.gateway.core.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.LastHttpContent;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;

/**
 * 入站 body 管道：chunk 先到就排队，出站连上再往下冲。
 * 同一条连接的读和出站回调不在一个线程，必须同步；
 * 对已完结空体提供无锁快速路径，并延迟分配缓冲队列以降低 GET 热路径开销。
 */
public final class InboundBodyPipe {

    private static final int INITIAL_PENDING_CAPACITY = 4;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final CompletableFuture<byte[]> EMPTY_BYTES_FUTURE =
            CompletableFuture.completedFuture(EMPTY_BYTES);
    private static final Sink DISCARD_SINK = HttpContent::release;

    public interface Sink {
        /** chunk 所有权转给 sink，用完必须 release。 */
        void accept(HttpContent chunk);

        /** 批读结束时触发合并 flush；默认空实现以保持调用方兼容。 */
        default void flush() {
        }
    }

    private final int maxBytes;
    /** 仅在有真实分片需要缓存时懒创建，空体和直通场景零队列分配。 */
    private ArrayDeque<HttpContent> pending;
    private volatile Sink sink;
    /** 保证同一时刻仅有一个线程在锁外向 sink 排空，兼顾严格 FIFO 顺序与零持锁 I/O。 */
    private boolean draining;
    private int received;
    private volatile boolean lastSeen;
    private volatile boolean emptyCompleted;
    private boolean emptyLastPending;
    private volatile boolean aborted;
    private volatile boolean overflow;
    private volatile boolean attached;
    private CompletableFuture<byte[]> bytesFuture;
    private Runnable abortedCallback;

    public InboundBodyPipe(int maxBytes) {
        this(maxBytes, false);
    }

    private InboundBodyPipe(int maxBytes, boolean preCompletedEmpty) {
        this.maxBytes = maxBytes;
        if (preCompletedEmpty) {
            this.emptyLastPending = true;
            this.lastSeen = true;
            this.emptyCompleted = true;
        }
    }

    /** 单测 / JDK 对照：已经握着整包时，当成「最后一个 chunk」塞进去。 */
    public static InboundBodyPipe fromFull(FullHttpRequest request, int maxBytes) {
        ByteBuf content = request.content();
        if (content.readableBytes() == 0 && maxBytes >= 0) {
            return new InboundBodyPipe(maxBytes, true);
        }
        InboundBodyPipe pipe = new InboundBodyPipe(maxBytes);
        HttpContent last = content.readableBytes() == 0
                ? LastHttpContent.EMPTY_LAST_CONTENT
                : new DefaultLastHttpContent(content.retainedDuplicate(), EmptyHttpHeaders.INSTANCE);
        pipe.offer(last);
        return pipe;
    }

    public static InboundBodyPipe empty(int maxBytes) {
        if (maxBytes >= 0) {
            return new InboundBodyPipe(maxBytes, true);
        }
        InboundBodyPipe pipe = new InboundBodyPipe(maxBytes);
        pipe.offer(LastHttpContent.EMPTY_LAST_CONTENT);
        return pipe;
    }

    /** 出站连上后挂上；已经排队的 chunk 在锁外按 FIFO 顺序冲下去，避免持锁期间执行 I/O。 */
    public void attach(Sink newSink) {
        if (aborted) {
            return;
        }
        boolean shouldDrain = false;
        synchronized (this) {
            if (aborted) {
                return;
            }
            this.sink = newSink;
            this.attached = true;
            if (!draining && (emptyLastPending || (pending != null && !pending.isEmpty()))) {
                draining = true;
                shouldDrain = true;
            }
        }
        if (shouldDrain) {
            drainOutsideLock(newSink, null);
        }
    }

    /** 通知已挂载的出站 sink 合并 flush 尚未刷出的请求体缓冲（用于 channelReadComplete）。 */
    public void flushSink() {
        Sink current = sink;
        if (current != null && !aborted) {
            current.flush();
        }
    }

    /**
     * 空体请求头已随 FullHttpRequest 发出：仅标记已挂载并丢弃后续空尾块。
     * 对已完结空体走无锁快速路径，避免不必要的 monitor 与队列操作。
     */
    void attachDiscard() {
        if (aborted) {
            return;
        }
        if (emptyCompleted) {
            this.emptyLastPending = false;
            this.attached = true;
            return;
        }
        attach(DISCARD_SINK);
    }

    /** 还没挂到上游、也没 abort，就能换台再发。 */
    public boolean canReplay() {
        return !aborted && !attached;
    }

    /**
     * 收下入站 chunk（所有权转给管道）；{@code sink.accept} 在锁外执行，避免持锁调用上游写导致锁争用。
     * @return false 超限，调用方回 413；chunk 已被释放
     */
    public boolean offer(HttpContent content) {
        if (aborted || lastSeen) {
            content.release();
            return !overflow;
        }
        Sink directSink = null;
        HttpContent directChunk = null;
        Runnable callback = null;
        boolean ok = true;
        synchronized (this) {
            if (aborted || lastSeen) {
                content.release();
                return !overflow;
            }
            if (isEmptyLast(content) && received <= maxBytes) {
                content.release();
                if (sink != null && !draining && (pending == null || pending.isEmpty())) {
                    lastSeen = true;
                    draining = true;
                    directSink = sink;
                    directChunk = LastHttpContent.EMPTY_LAST_CONTENT;
                } else {
                    handleEmptyLastBufferedLocked();
                    if (sink != null && !draining
                            && (emptyLastPending || (pending != null && !pending.isEmpty()))) {
                        draining = true;
                        directSink = sink;
                    }
                }
            } else {
                int size = content.content().readableBytes();
                if (size > maxBytes - received) {
                    content.release();
                    overflow = true;
                    callback = markAborted();
                    ok = false;
                } else {
                    received += size;
                    boolean isLast = content instanceof LastHttpContent;
                    if (isLast) {
                        lastSeen = true;
                    }
                    if (sink != null && !draining && (pending == null || pending.isEmpty())) {
                        draining = true;
                        directSink = sink;
                        directChunk = content;
                    } else {
                        pendingQueue().add(content);
                        if (isLast && bytesFuture != null && sink == null && !attached) {
                            completeBytes();
                        } else if (sink != null && !draining) {
                            draining = true;
                            directSink = sink;
                        }
                    }
                }
            }
        }
        if (directSink != null) {
            drainOutsideLock(directSink, directChunk);
        }
        fireAborted(callback);
        return ok;
    }

    public boolean overflowed() {
        return overflow;
    }

    public boolean isAborted() {
        return aborted;
    }

    /**
     * 入站拆了就通知出站。已经 abort 过的立刻跑，别等第二次。
     * 回调在锁外跑，避免出站 fail 再进 abort 把自己卡死。
     */
    public void whenAborted(Runnable callback) {
        if (aborted) {
            callback.run();
            return;
        }
        boolean runNow;
        synchronized (this) {
            if (aborted) {
                runNow = true;
            } else {
                abortedCallback = callback;
                runNow = false;
            }
        }
        if (runNow) {
            callback.run();
        }
    }

    /** JDK 出站要整段 byte[]；Netty 路径不要调这个。 */
    public CompletableFuture<byte[]> collectBytes() {
        if (emptyCompleted && !aborted && !attached) {
            return EMPTY_BYTES_FUTURE;
        }
        synchronized (this) {
            if (bytesFuture == null) {
                if (emptyCompleted && !aborted && !attached && sink == null) {
                    emptyLastPending = false;
                    bytesFuture = EMPTY_BYTES_FUTURE;
                    return bytesFuture;
                }
                bytesFuture = new CompletableFuture<>();
                if (aborted) {
                    bytesFuture.completeExceptionally(new IllegalStateException("inbound body aborted"));
                } else if (lastSeen && !attached && sink == null) {
                    completeBytes();
                }
            }
            return bytesFuture;
        }
    }

    public void abort() {
        if (aborted) {
            return;
        }
        Runnable callback;
        synchronized (this) {
            callback = markAborted();
        }
        fireAborted(callback);
    }

    private void handleEmptyLastBufferedLocked() {
        if (pending == null && received == 0) {
            if (bytesFuture != null && !attached) {
                bytesFuture.complete(EMPTY_BYTES);
            } else if (sink != DISCARD_SINK) {
                // 即使已挂接真实 sink 但正处于 draining（如前一个 0 字节分片在排空），仍需保留末块避免丢流结束信号。
                emptyLastPending = true;
            }
            lastSeen = true;
            emptyCompleted = true;
            return;
        }
        lastSeen = true;
        pendingQueue().add(LastHttpContent.EMPTY_LAST_CONTENT);
        if (bytesFuture != null && sink == null && !attached) {
            completeBytes();
        }
    }

    private static boolean isEmptyLast(HttpContent content) {
        return content instanceof LastHttpContent last
                && content.content().readableBytes() == 0
                && last.trailingHeaders().isEmpty();
    }

    private ArrayDeque<HttpContent> pendingQueue() {
        if (pending == null) {
            pending = new ArrayDeque<>(INITIAL_PENDING_CAPACITY);
        }
        return pending;
    }

    /** 刚标上 aborted 才把回调交出去；已经 abort 过的不再触发。 */
    private Runnable markAborted() {
        if (aborted) {
            releasePending();
            return null;
        }
        sink = null;
        emptyLastPending = false;
        releasePending();
        if (bytesFuture != null && !bytesFuture.isDone()) {
            bytesFuture.completeExceptionally(new IllegalStateException("inbound body aborted"));
        }
        Runnable callback = abortedCallback;
        abortedCallback = null;
        // 最后发布 aborted=true，保证无锁读取方看到已清理完的状态。
        aborted = true;
        return callback;
    }

    private static void fireAborted(Runnable callback) {
        if (callback != null) {
            callback.run();
        }
    }

    /** 在锁外循环向 sink 排空所有已到达的分片，保证单写者 FIFO 顺序且不阻塞入站生产方。 */
    private void drainOutsideLock(Sink initialSink, HttpContent firstChunk) {
        Sink currentSink = initialSink;
        HttpContent next = firstChunk;
        try {
            while (true) {
                if (next != null) {
                    HttpContent toDeliver = next;
                    next = null;
                    currentSink.accept(toDeliver);
                }
                synchronized (this) {
                    if (aborted || sink == null) {
                        draining = false;
                        return;
                    }
                    currentSink = sink;
                    if (emptyLastPending) {
                        emptyLastPending = false;
                        next = LastHttpContent.EMPTY_LAST_CONTENT;
                        continue;
                    }
                    if (pending != null && !pending.isEmpty()) {
                        next = pending.poll();
                        continue;
                    }
                    draining = false;
                    return;
                }
            }
        } catch (Throwable err) {
            synchronized (this) {
                draining = false;
            }
            throw err;
        }
    }

    private void completeBytes() {
        if (emptyLastPending && (pending == null || pending.isEmpty())) {
            emptyLastPending = false;
            bytesFuture.complete(EMPTY_BYTES);
            return;
        }
        if (pending == null || pending.isEmpty()) {
            bytesFuture.complete(EMPTY_BYTES);
            return;
        }
        int total = 0;
        for (HttpContent chunk : pending) {
            total += chunk.content().readableBytes();
        }
        byte[] out = total == 0 ? EMPTY_BYTES : new byte[total];
        int pos = 0;
        HttpContent chunk;
        while ((chunk = pending.poll()) != null) {
            ByteBuf buf = chunk.content();
            int n = buf.readableBytes();
            if (n > 0) {
                buf.getBytes(buf.readerIndex(), out, pos, n);
                pos += n;
            }
            chunk.release();
        }
        bytesFuture.complete(out);
    }

    private void releasePending() {
        if (pending == null) {
            return;
        }
        HttpContent chunk;
        while ((chunk = pending.poll()) != null) {
            chunk.release();
        }
    }
}
