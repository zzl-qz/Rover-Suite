package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单个 WebSocket 双向中继会话的状态与生命周期管理（优雅排空、活跃计时、幂等关闭与名额回收）。
 */
final class WebSocketRelaySession {

    static final long CLOSE_HANDSHAKE_TIMEOUT_SECONDS = 5L;
    /** RFC 6455 状态码 1001 Going Away：网关停机时通知两端。 */
    private static final int CLOSE_GOING_AWAY = 1001;

    private final WebSocketProxyClient ownerClient;
    private final Channel upstream;
    private final Channel downstream;
    private final Slot slotReleased;
    /** 本会话生效的空闲超时（路由级覆盖后的值），0 表示不限制。 */
    final int idleSeconds;
    final AtomicBoolean closeFrameRelayed = new AtomicBoolean();
    final AtomicBoolean draining = new AtomicBoolean();
    final AtomicInteger drainAcks = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** 客户端侧握手完成、编码器就位之后才能写 Close 帧。 */
    volatile boolean established;
    volatile LongLivedRegistry.Registration registration;
    // 任一方向有帧就算会话活跃：只推送或只上传的连接，另一侧的 channel 本来就读不到数据。
    private volatile long lastActivityNanos = System.nanoTime();

    WebSocketRelaySession(
            WebSocketProxyClient ownerClient,
            Channel upstream,
            Channel downstream,
            Slot slotReleased,
            int idleSeconds) {
        this.ownerClient = ownerClient;
        this.upstream = upstream;
        this.downstream = downstream;
        this.slotReleased = slotReleased;
        this.idleSeconds = idleSeconds;
    }

    /** 停机、实例下线、路由撤销时给两端各发一个 Close 1001，之后收到两端应答（或超时）再关。 */
    void sendGoingAway() {
        if (closed.get() || !draining.compareAndSet(false, true)) {
            return;
        }
        if (!established) {
            close();
            return;
        }
        closeFrameRelayed.set(true);
        for (Channel channel : new Channel[] {downstream, upstream}) {
            if (channel.isActive()) {
                channel.writeAndFlush(new CloseWebSocketFrame(CLOSE_GOING_AWAY, "gateway draining"));
            }
        }
        // 对端不回 Close 也不能一直挂着：到点强制回收。
        try {
            downstream.eventLoop().schedule(this::close, CLOSE_HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (RuntimeException eventLoopTerminated) {
            close();
        }
    }

    void touch() {
        lastActivityNanos = System.nanoTime();
    }

    boolean idleLongerThan(long timeoutSeconds) {
        return System.nanoTime() - lastActivityNanos >= TimeUnit.SECONDS.toNanos(timeoutSeconds);
    }

    void watchChannelClosures() {
        upstream.closeFuture().addListener(ignored -> close());
        downstream.closeFuture().addListener(ignored -> close());
    }

    void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ownerClient.removeSession(this);
        LongLivedRegistry.Registration registered = registration;
        if (registered != null) {
            registered.release();
        }
        upstream.close();
        downstream.close();
        ownerClient.releaseReservation(slotReleased);
    }

    /** 一个 WebSocket 会话占的两种名额（总量 + 单 IP）；置位即表示已归还，保证只还一次。 */
    static final class Slot extends AtomicBoolean {
        final StreamAdmission.Permit permit;

        Slot(StreamAdmission.Permit permit) {
            this.permit = permit;
        }
    }
}
