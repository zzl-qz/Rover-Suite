package com.rover.gateway.core.proxy;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import java.util.List;

/**
 * 单次转发的路由级参数。字段为 null 表示沿用全局默认，这样没配置的路由行为完全不变。
 *
 * @param requestTimeoutMillis     上游请求超时；WebSocket 用作握手超时
 * @param streamIdleTimeoutSeconds SSE / WebSocket 无数据期间的超时；0 表示这条路由不限制
 * @param owner                    长连接的归属，用于路由变更、实例下线时定向排空
 * @param onEstablished            长连接建立成功（SSE 收到事件流响应头 / WebSocket 完成 101 握手）时回调一次。
 *                                 熔断器据此把「握手成功」当成上游健康的信号，而不是等几小时后流结束
 * @param onStreamStarted          事件流（SSE）首包响应头到达时回调一次，用于将延迟口径固定在首包并提前归还在途许可
 * @param responseHeaderOps        插件登记的响应头改写操作列表；无改写时为空列表（热路径零分配）
 * @param rewrittenRequestUri      插件改写后的请求 URI（含可选 query）；未改写时为 null
 * @param requestContext           当前网关请求上下文（用于出站传播 W3C traceparent/tracestate）；可为 null
 */
public record ProxyOptions(
        Integer requestTimeoutMillis,
        Integer streamIdleTimeoutSeconds,
        StreamOwner owner,
        Runnable onEstablished,
        Runnable onStreamStarted,
        List<ResponseHeaderOp> responseHeaderOps,
        String rewrittenRequestUri,
        GatewayRequestContext requestContext) {

    public static final ProxyOptions NONE = new ProxyOptions(null, null, null, null, null, List.of(), null, null);

    public ProxyOptions {
        responseHeaderOps = responseHeaderOps == null || responseHeaderOps.isEmpty()
                ? List.of()
                : responseHeaderOps;
    }

    public ProxyOptions(Integer requestTimeoutMillis, Integer streamIdleTimeoutSeconds, StreamOwner owner) {
        this(requestTimeoutMillis, streamIdleTimeoutSeconds, owner, null, null, List.of(), null, null);
    }

    public ProxyOptions(Integer requestTimeoutMillis, Integer streamIdleTimeoutSeconds, StreamOwner owner,
                        Runnable onEstablished) {
        this(requestTimeoutMillis, streamIdleTimeoutSeconds, owner, onEstablished, null, List.of(), null, null);
    }

    public ProxyOptions(Integer requestTimeoutMillis, Integer streamIdleTimeoutSeconds, StreamOwner owner,
                        Runnable onEstablished, Runnable onStreamStarted) {
        this(requestTimeoutMillis, streamIdleTimeoutSeconds, owner, onEstablished, onStreamStarted,
                List.of(), null, null);
    }

    public ProxyOptions(Integer requestTimeoutMillis, Integer streamIdleTimeoutSeconds, StreamOwner owner,
                        Runnable onEstablished, Runnable onStreamStarted,
                        List<ResponseHeaderOp> responseHeaderOps, String rewrittenRequestUri) {
        this(requestTimeoutMillis, streamIdleTimeoutSeconds, owner, onEstablished, onStreamStarted,
                responseHeaderOps, rewrittenRequestUri, null);
    }

    long requestTimeoutOr(long fallbackMillis) {
        return requestTimeoutMillis == null ? fallbackMillis : requestTimeoutMillis;
    }

    int streamIdleOr(int fallbackSeconds) {
        return streamIdleTimeoutSeconds == null ? fallbackSeconds : streamIdleTimeoutSeconds;
    }

    /** 通知长连接已建立；回调里的异常不能影响数据面。 */
    void established() {
        runSafely(onEstablished);
    }

    /** 通知事件流（SSE）首包已开始；回调里的异常不能影响数据面。 */
    void streamStarted() {
        runSafely(onStreamStarted);
    }

    private static void runSafely(Runnable callback) {
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (RuntimeException ignored) {
            // 观测与许可归还类回调，失败不影响数据面转发
        }
    }

    /**
     * 一条长连接是被哪条路由、哪个目标放行的。
     * serviceName 为空表示静态上游，此时只能按 host:port 判断是否仍然有效。
     * isolationKey 保存选中实例的完整身份，避免握手期间发生隔离后仍然建立连接。
     */
    public record StreamOwner(String routeUid, String routeId, long generation, String serviceName, String group,
                              RouteInstanceIsolationStore.Key isolationKey) {
        public StreamOwner(String routeUid, String routeId, long generation, String serviceName, String group) {
            this(routeUid, routeId, generation, serviceName, group, null);
        }
    }
}
