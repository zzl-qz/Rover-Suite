package com.rover.gateway.core.config;

import com.rover.common.constants.HttpConstants;

/** Gateway 支持的 JVM 系统属性名。 */
public final class GatewaySystemProperties {

    private GatewaySystemProperties() {
    }

    /** Netty Worker EventLoop 线程数；0 表示按 CPU 核数自动收敛（范围 2~16）。 */
    public static final String WORKER_THREADS = "rover.gateway.workerThreads";
    public static final String BIZ_THREADS = "rover.gateway.bizThreads";
    public static final String MAX_INFLIGHT = "rover.gateway.maxInflight";
    public static final String MAX_CONNECTIONS_PER_EVENT_LOOP =
            "rover.gateway.proxy.maxConnectionsPerEventLoop";
    public static final String MAX_PENDING_ACQUIRES = "rover.gateway.proxy.maxPendingAcquires";
    public static final String INBOUND_IDLE_TIMEOUT_SECONDS = "rover.gateway.server.idleTimeoutSeconds";
    public static final String REQUEST_IDLE_TIMEOUT_SECONDS = "rover.gateway.server.requestIdleTimeoutSeconds";
    public static final String OUTBOUND_IDLE_TIMEOUT_SECONDS = "rover.gateway.proxy.idleTimeoutSeconds";
    public static final String STREAM_IDLE_TIMEOUT_SECONDS = "rover.gateway.proxy.streamIdleTimeoutSeconds";
    public static final String MAX_WEBSOCKET_CONNECTIONS = "rover.gateway.server.maxWebSocketConnections";
    /** 活跃 SSE 流上限，独立于在途请求闸门。 */
    public static final String MAX_SSE_CONNECTIONS = "rover.gateway.server.maxSseConnections";
    /** WebSocket 单帧最大载荷（字节）。超过会以 1009 关闭会话。 */
    public static final String WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES = "rover.gateway.proxy.webSocketMaxFramePayloadBytes";
    /** 长连接排空时各连接随机错开的最大毫秒数；0=不错开。 */
    public static final String STREAM_DRAIN_JITTER_MILLIS = "rover.gateway.proxy.streamDrainJitterMillis";
    /** 长连接与服务发现对账的间隔毫秒数；0=不对账。 */
    public static final String STREAM_RECONCILE_INTERVAL_MILLIS = "rover.gateway.proxy.streamReconcileIntervalMillis";
    /** 每个客户端 IP 的 SSE + WebSocket 并发上限。 */
    public static final String MAX_STREAMS_PER_IP = "rover.gateway.server.maxStreamsPerIp";
    /** 长连接建连速率上限（每秒，全局令牌桶）；0=不限。 */
    public static final String STREAM_CONNECT_RATE_PER_SECOND = "rover.gateway.server.streamConnectRatePerSecond";
    /** 建连令牌桶突发容量；0=速率的 2 倍。 */
    public static final String STREAM_CONNECT_BURST = "rover.gateway.server.streamConnectBurst";
    /** 可信代理 IP / CIDR（逗号分隔）。直连对端在其中时才采信 X-Forwarded-For。 */
    public static final String TRUSTED_PROXIES = "rover.gateway.server.trustedProxies";
    /** 长连接被拒时 Retry-After 的基准秒数；实际值在 [基准, 2×基准] 内随机。 */
    public static final String STREAM_RETRY_AFTER_SECONDS = "rover.gateway.proxy.streamRetryAfterSeconds";
    public static final String DISPATCH_ON_EVENT_LOOP = "rover.gateway.dispatchOnEventLoop";
    public static final String PROXY_OUTBOUND = "rover.gateway.proxy.outbound";
    /** auto / nio / epoll / kqueue。auto=有原生库就用，没有退 NIO。 */
    public static final String IO_TRANSPORT = "rover.gateway.ioTransport";
    /** 出站 HTTPS/WSS 是否跳过证书与主机名校验（仅用于本地自签测试环境）。 */
    public static final String TLS_OUTBOUND_INSECURE_SKIP_VERIFY = "rover.gateway.tls.outboundInsecureSkipVerify";
    /** 出站 HTTPS/WSS 自定义受信任 CA PEM 证书路径。 */
    public static final String TLS_OUTBOUND_TRUST_CERT_PATH = "rover.gateway.tls.outboundTrustCertPath";

    /** netty 与 jdk 出站均已支持 https 上游。 */
    public static boolean allowsHttpsUpstream(String outbound) {
        return outbound == null
                || outbound.isBlank()
                || "netty".equalsIgnoreCase(outbound.trim())
                || "jdk".equalsIgnoreCase(outbound.trim());
    }

    /** 仅 netty 出站支持 HTTP/2（h2/h2c）与 gRPC（grpc/grpcs）上游多路复用透传。 */
    public static boolean allowsHttp2Upstream(String outbound) {
        return outbound == null
                || outbound.isBlank()
                || "netty".equalsIgnoreCase(outbound.trim());
    }

    /** 是否为显式 HTTP/2 或 gRPC 上游协议。 */
    public static boolean isHttp2Scheme(String scheme) {
        return HttpConstants.SCHEME_H2.equalsIgnoreCase(scheme)
                || HttpConstants.SCHEME_H2C.equalsIgnoreCase(scheme)
                || HttpConstants.SCHEME_GRPC.equalsIgnoreCase(scheme)
                || HttpConstants.SCHEME_GRPCS.equalsIgnoreCase(scheme);
    }

    /** 是否需要出站 TLS 握手（https / h2 / grpcs）。 */
    public static boolean isTlsScheme(String scheme) {
        return HttpConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme)
                || HttpConstants.SCHEME_H2.equalsIgnoreCase(scheme)
                || HttpConstants.SCHEME_GRPCS.equalsIgnoreCase(scheme);
    }

    public static boolean currentAllowsHttpsUpstream() {
        return allowsHttpsUpstream(System.getProperty(PROXY_OUTBOUND, "netty"));
    }

    /** scheme 不合法或当前出站不支持时抛 IllegalArgumentException。 */
    public static void requireUpstreamScheme(String scheme, String targetUrl, String outbound) {
        if (HttpConstants.SCHEME_HTTP.equalsIgnoreCase(scheme)) {
            return;
        }
        if (HttpConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme)) {
            if (allowsHttpsUpstream(outbound)) {
                return;
            }
            throw new IllegalArgumentException("当前出站不支持 https 上游 (" + outbound + "): " + targetUrl);
        }
        if (isHttp2Scheme(scheme)) {
            if (allowsHttp2Upstream(outbound)) {
                return;
            }
            throw new IllegalArgumentException(
                    "HTTP/2 与 gRPC 上游仅支持 netty 出站 (" + outbound + "): " + targetUrl);
        }
        throw new IllegalArgumentException("targetUrl 只支持 http/https/h2/h2c/grpc/grpcs: " + targetUrl);
    }

    public static void requireUpstreamScheme(String scheme, String targetUrl) {
        requireUpstreamScheme(scheme, targetUrl, System.getProperty(PROXY_OUTBOUND, "netty"));
    }
}
