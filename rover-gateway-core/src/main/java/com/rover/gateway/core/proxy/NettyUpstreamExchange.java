package com.rover.gateway.core.proxy;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.Timeout;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** 保存一次 Netty 客户端到上游 HTTP/SSE 转发所需的全部状态。 */
final class NettyUpstreamExchange {

    volatile NettyStreamBackpressureHandler backpressureHandler;
    final ChannelHandlerContext clientCtx;
    final EventLoopChannelPool pool;
    final Channel upstream;
    final CompletableFuture<HttpProxyClient.ProxyResult> result;
    final long startNanos;
    final String targetUrl;
    final InboundBodyPipe body;
    final AtomicBoolean done = new AtomicBoolean();
    final AtomicBoolean streamReserved = new AtomicBoolean();
    volatile Timeout timeout;
    volatile Timeout streamIdleTimeout;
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
    /** 自上次 flush 以来压进上游出站缓冲的请求体字节数。 */
    volatile int pendingRequestBytes;
    /** 是否已经向上游写出了末块请求（用于避免 startOutbound 在已完整写出后多余 flush）。 */
    volatile boolean lastRequestWritten;
    /** 响应侧是否有待在 channelReadComplete 合并 flush 的未刷出帧。 */
    boolean pendingResponseFlush;
    /** 是否因上游不可写而暂停了客户端读取。 */
    volatile boolean clientReadPaused;
    /** 是否实际安装了请求体反压 Handler；未安装时 cleanup O(1) 零分配直接返回。 */
    volatile boolean requestBackpressureInstalled;

    NettyUpstreamExchange(
            ChannelHandlerContext clientCtx,
            EventLoopChannelPool pool,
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
        Timeout currentTimeout = timeout;
        if (currentTimeout != null) {
            currentTimeout.cancel();
        }
        Timeout currentIdleTimeout = streamIdleTimeout;
        if (currentIdleTimeout != null) {
            currentIdleTimeout.cancel();
        }
    }
}
