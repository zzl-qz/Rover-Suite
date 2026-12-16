package com.rover.gateway.core.config;

import com.rover.common.constants.NetworkConstants;
import com.rover.common.constants.GatewayConstants;
import com.rover.common.constants.ProtocolConstants;

/** Gateway 启动与运行时默认值的单一来源。 */
public final class GatewayDefaults {

    private GatewayDefaults() {
    }

    public static final int HTTP_PORT = GatewayConstants.DEFAULT_PORT;
    public static final String BIND_HOST = GatewayConstants.DEFAULT_BIND_HOST;
    public static final int MAX_REQUEST_BODY_BYTES = ProtocolConstants.MAX_BODY_LENGTH;
    public static final int MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;
    public static final int CONNECT_TIMEOUT_MILLIS = 3_000;
    public static final int REQUEST_TIMEOUT_MILLIS = 30_000;
    /** 每个 EventLoop、每个后端 host:port 各一个池，池内最多这么多条连接。 */
    public static final int MAX_CONNECTIONS_PER_EVENT_LOOP = 64;
    /** 单个池满了以后，最多排队等连接的请求数。 */
    public static final int MAX_PENDING_ACQUIRES = 256;
    /** 入站 Keep-Alive 读空闲超时（秒）。闲着且没在处理请求才关。 */
    public static final int INBOUND_IDLE_TIMEOUT_SECONDS = 60;
    /** 请求没收齐时，客户端多久不送字节就关连接（秒）。 */
    public static final int REQUEST_IDLE_TIMEOUT_SECONDS = 30;
    /** 出站池里闲连接读空闲超时（秒）。池里暖着、没在转发才踢。 */
    public static final int OUTBOUND_IDLE_TIMEOUT_SECONDS = 60;
    /** SSE 无数据期间的超时；0 表示不限制。 */
    public static final int STREAM_IDLE_TIMEOUT_SECONDS = 60;
    public static final long RECONCILE_INTERVAL_MILLIS = 30_000L;
    /** 排空长连接时的随机延迟上限，防止重连风暴。 */
    public static final long STREAM_DRAIN_JITTER_MILLIS = 1_000L;
    /** 长连接与服务发现对账的间隔。 */
    public static final long STREAM_RECONCILE_INTERVAL_MILLIS = 15_000L;
    /** 每个客户端 IP 的长连接并发上限；NAT / 公司出口会让多人共用 IP，所以默认放宽。 */
    public static final int MAX_STREAMS_PER_IP = 256;
    /** 长连接被拒时 Retry-After 的基准秒数。 */
    public static final int STREAM_RETRY_AFTER_SECONDS = 5;
    public static final int METRICS_WINDOW_SECONDS = 300;
    public static final long TRACE_SLOW_THRESHOLD_MILLIS = 100L;
    public static final double TRACE_SAMPLE_RATE = 0D;
    public static final long CORS_MAX_AGE_SECONDS = 1_800L;

    public static final int MIN_BIZ_THREADS = 4;

    /** 业务线程池默认大小：CPU 核数，下限 4。 */
    public static int defaultBizThreads() {
        return Math.max(MIN_BIZ_THREADS, Runtime.getRuntime().availableProcessors());
    }

    /** 在途闸门默认：CPU×8，下限 64。 */
    public static int defaultMaxInflight() {
        return Math.max(64, Runtime.getRuntime().availableProcessors() * 8);
    }

    /** WebSocket 活跃会话默认与入站在途闸门一致。 */
    public static int defaultMaxWebSocketConnections() {
        return defaultMaxInflight();
    }

    /** WebSocket 单帧载荷默认上限，与 Spring Cloud Gateway 一样可配置，这里取 1 MiB。 */
    public static final int WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES = 1_048_576;

    /**
     * SSE 活跃流默认上限。长连接和请求并发分开计数（Envoy 的 max_connections 默认 1024），
     * 取 max(1024, CPU×128)。
     */
    public static int defaultMaxSseConnections() {
        return Math.max(1024, Runtime.getRuntime().availableProcessors() * 128);
    }

    /** 没填或填 0/负数时用默认。YAML 里 0 表示「跟出厂走」。 */
    public static int positiveOrDefault(int raw, int defaultValue) {
        return raw <= 0 ? defaultValue : raw;
    }

    /** 读 -D 覆盖；没设或设了 0 就用 defaultValue。 */
    public static int intPropertyOrDefault(String key, int defaultValue) {
        return positiveOrDefault(Integer.getInteger(key, 0), defaultValue);
    }
}
