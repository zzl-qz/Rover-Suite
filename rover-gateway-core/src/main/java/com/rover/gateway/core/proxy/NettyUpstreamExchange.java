package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.pool.ChannelPool;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** 保存一次 Netty 客户端到上游 HTTP/SSE 转发所需的全部状态。 */
final class NettyUpstreamExchange {

    volatile NettyStreamBackpressureHandler backpressureHandler;
    final ChannelHandlerContext clientCtx;
    final ChannelPool pool;
    final Channel upstream;
    final CompletableFuture<HttpProxyClient.ProxyResult> result;
    final long startNanos;
    final String targetUrl;
    final InboundBodyPipe body;
    final AtomicBoolean done = new AtomicBoolean();
    final AtomicBoolean streamReserved = new AtomicBoolean();
    volatile ScheduledFuture<?> timeout;
    volatile ScheduledFuture<?> streamIdleTimeout;
    volatile int statusCode = 502;
    volatile boolean keepAlive = true;
    volatile boolean eventStream;
    volatile ProxyOptions options = ProxyOptions.NONE;
    /** 单 IP / 建连速率准入是否已在连上游前做过（Accept 明确要事件流的请求）。 */
    volatile boolean admitted;
    /** 持有的单 IP 准入名额；在流结束或被拒时于回写响应前释放，确保指标即时归零。 */
    volatile StreamAdmission.Permit permit;
    /** 入站请求头，准入时取 X-Forwarded-For 用。 */
    volatile HttpRequest inbound;
    /** 本次交换生效的 SSE 空闲超时（路由级覆盖后的值）。 */
    volatile int streamIdleSeconds;
    /** 事件流响应头到达时的耗时，用作该次请求的延迟口径。 */
    volatile long firstByteMillis;
    volatile LongLivedRegistry.Registration registration;
    int received;

    NettyUpstreamExchange(
            ChannelHandlerContext clientCtx,
            ChannelPool pool,
            Channel upstream,
            CompletableFuture<HttpProxyClient.ProxyResult> result,
            long startNanos,
            String targetUrl,
            InboundBodyPipe body) {
        this.clientCtx = clientCtx;
        this.pool = pool;
        this.upstream = upstream;
        this.result = result;
        this.startNanos = startNanos;
        this.targetUrl = targetUrl;
        this.body = body;
    }

    /** 在请求或流结束后取消尚未触发的请求超时与流空闲超时任务。 */
    void cancelTimeouts() {
        ScheduledFuture<?> currentTimeout = timeout;
        if (currentTimeout != null) {
            currentTimeout.cancel(false);
        }
        ScheduledFuture<?> currentIdleTimeout = streamIdleTimeout;
        if (currentIdleTimeout != null) {
            currentIdleTimeout.cancel(false);
        }
    }
}
