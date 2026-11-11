package com.rover.gateway.bootstrap.config;

import com.rover.common.constants.NameserverConstants;
import com.rover.common.plugin.PluginSpiLoader;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.server.CorsSettings;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;

/**
 * Author: Daylight
 * Created: 2026-08-08 15:13:00
 * Description: Gateway 启动配置（端口、发现模式、路由等）
 */
@Data
public class GatewayConfig {


    private RoverProperties rover = new RoverProperties();

    public int getPortOrDefault() {
        return gatewayProperties().getPort();
    }

    public String getBindHostOrDefault() {
        String bindHost = gatewayProperties().getServer().getBindHost();
        return bindHost == null || bindHost.isBlank() ? GatewayDefaults.BIND_HOST : bindHost.trim();
    }

    public String getAdminTokenOrDefault() {
        return gatewayProperties().getAdminToken();
    }

    /** 是否启用 Admin 管理面；关闭时只使用 YAML 启动配置。 */
    public boolean isAdminEnabled() {
        return gatewayProperties().isAdminEnabled();
    }

    public int getMaxContentLengthBytesOrDefault() {
        return gatewayProperties().getServer().getMaxContentLengthBytes();
    }

    public int getConnectTimeoutMillisOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getConnectTimeoutMillis(),
                GatewayDefaults.CONNECT_TIMEOUT_MILLIS);
    }

    public int getRequestTimeoutMillisOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getRequestTimeoutMillis(),
                GatewayDefaults.REQUEST_TIMEOUT_MILLIS);
    }

    public int getMaxConnectionsPerEventLoopOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getMaxConnectionsPerEventLoop(),
                GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP);
    }

    public int getMaxPendingAcquiresOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getMaxPendingAcquires(),
                GatewayDefaults.MAX_PENDING_ACQUIRES);
    }

    /** YAML > -D > CPU 默认。 */
    public int getMaxInflightOrDefault() {
        int yaml = gatewayProperties().getServer().getMaxInflight();
        if (yaml > 0) {
            return yaml;
        }
        return GatewayDefaults.intPropertyOrDefault(
                GatewaySystemProperties.MAX_INFLIGHT, GatewayDefaults.defaultMaxInflight());
    }

    public int getInboundIdleTimeoutSecondsOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getServer().getIdleTimeoutSeconds(),
                GatewayDefaults.INBOUND_IDLE_TIMEOUT_SECONDS);
    }

    public int getOutboundIdleTimeoutSecondsOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getIdleTimeoutSeconds(),
                GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS);
    }

    public int getRequestIdleTimeoutSecondsOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getServer().getRequestIdleTimeoutSeconds(),
                GatewayDefaults.REQUEST_IDLE_TIMEOUT_SECONDS);
    }

    public int getMaxWebSocketConnectionsOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getServer().getMaxWebSocketConnections(),
                GatewayDefaults.defaultMaxWebSocketConnections());
    }

    public int getStreamIdleTimeoutSecondsOrDefault() {
        return GatewayDefaults.positiveOrDefault(
                gatewayProperties().getProxy().getStreamIdleTimeoutSeconds(),
                GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                        GatewayDefaults.STREAM_IDLE_TIMEOUT_SECONDS));
    }

    /** 用户在 YAML 里填了正数，才写进 -D，给连接池、闸门、空闲超时和半截请求超时读。 */
    public void exportPositiveOverrides() {
        putIfPositive(GatewaySystemProperties.MAX_INFLIGHT, gatewayProperties().getServer().getMaxInflight());
        putIfPositive(
                GatewaySystemProperties.MAX_CONNECTIONS_PER_EVENT_LOOP,
                gatewayProperties().getProxy().getMaxConnectionsPerEventLoop());
        putIfPositive(
                GatewaySystemProperties.MAX_PENDING_ACQUIRES,
                gatewayProperties().getProxy().getMaxPendingAcquires());
        putIfPositive(
                GatewaySystemProperties.INBOUND_IDLE_TIMEOUT_SECONDS,
                gatewayProperties().getServer().getIdleTimeoutSeconds());
        putIfPositive(
                GatewaySystemProperties.REQUEST_IDLE_TIMEOUT_SECONDS,
                gatewayProperties().getServer().getRequestIdleTimeoutSeconds());
        putIfPositive(
                GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS,
                gatewayProperties().getServer().getMaxWebSocketConnections());
        putIfPositive(
                GatewaySystemProperties.OUTBOUND_IDLE_TIMEOUT_SECONDS,
                gatewayProperties().getProxy().getIdleTimeoutSeconds());
        putIfPositive(
                GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS,
                gatewayProperties().getProxy().getStreamIdleTimeoutSeconds());
        putIfPositive(
                GatewaySystemProperties.MAX_SSE_CONNECTIONS,
                gatewayProperties().getServer().getMaxSseConnections());
        putIfPositive(
                GatewaySystemProperties.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES,
                gatewayProperties().getProxy().getWebSocketMaxFramePayloadBytes());
        putIfPositive(
                GatewaySystemProperties.MAX_STREAMS_PER_IP,
                gatewayProperties().getServer().getMaxStreamsPerIp());
        putIfPositive(
                GatewaySystemProperties.STREAM_CONNECT_RATE_PER_SECOND,
                gatewayProperties().getServer().getStreamConnectRatePerSecond());
        putIfPositive(
                GatewaySystemProperties.STREAM_CONNECT_BURST,
                gatewayProperties().getServer().getStreamConnectBurst());
        putIfPositive(
                GatewaySystemProperties.STREAM_RETRY_AFTER_SECONDS,
                gatewayProperties().getProxy().getStreamRetryAfterSeconds());
        List<String> trusted = gatewayProperties().getServer().getTrustedProxies();
        if (trusted != null && !trusted.isEmpty()) {
            System.setProperty(GatewaySystemProperties.TRUSTED_PROXIES, String.join(",", trusted));
        }
    }

    private static void putIfPositive(String key, int value) {
        if (value > 0) {
            System.setProperty(key, Integer.toString(value));
        }
    }

    public String getProxyOutboundOrDefault() {
        String outbound = gatewayProperties().getProxy().getOutbound();
        return outbound == null || outbound.isBlank() ? "netty" : outbound.trim();
    }

    public DiscoveryType getDiscoveryType() {
        return DiscoveryType.from(gatewayProperties().getDiscovery().getType());
    }

    public boolean isMetricsEnabled() {
        return gatewayProperties().getMetrics().isEnabled();
    }

    public int getMetricsWindowSecondsOrDefault() {
        int window = gatewayProperties().getMetrics().getWindowSeconds();
        return window <= 0 ? GatewayDefaults.METRICS_WINDOW_SECONDS : window;
    }

    public boolean isTraceEnabled() {
        return gatewayProperties().getTrace().isEnabled();
    }

    public long getTraceSlowThresholdMillisOrDefault() {
        long threshold = gatewayProperties().getTrace().getSlowThresholdMillis();
        return threshold <= 0 ? GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS : threshold;
    }

    public double getTraceSampleRateOrDefault() {
        return gatewayProperties().getTrace().getSampleRate();
    }

    public boolean isDispatchOnEventLoop() {
        return gatewayProperties().getServer().isDispatchOnEventLoop();
    }

    public String getIoTransportOrDefault() {
        String raw = gatewayProperties().getServer().getIoTransport();
        return raw == null || raw.isBlank() ? "auto" : raw.trim();
    }

    public String getLoadBalanceStrategyOrDefault() {
        LoadBalanceProperties lb = gatewayProperties().getLoadbalance();
        if (lb == null || lb.getStrategy() == null || lb.getStrategy().isBlank()) {
            return LoadBalancer.ROUND_ROBIN;
        }
        return lb.getStrategy().trim();
    }

    /** 把 yml 的 cors 配置转成 core 的 CorsSettings。 */
    public CorsSettings toCorsSettings() {
        return GatewayConfigMapper.toCorsSettings(this);
    }

    public FilterSettings toFilterSettings() {
        return GatewayConfigMapper.toFilterSettings(this);
    }

    public void validate() {
        GatewayConfigValidator.validate(this);
    }

    /** 把配置的路由封装成 RouteConfig 集合。 */
    public List<RouteConfig> toRouteConfigs() {
        return GatewayConfigMapper.toRouteConfigs(this);
    }

    public DiscoverySettings toDiscoverySettings() {
        return GatewayConfigMapper.toDiscoverySettings(this);
    }

    GatewayProperties gatewayProperties() {
        if (rover == null) {
            rover = new RoverProperties();
        }
        if (rover.getGateway() == null) {
            rover.setGateway(new GatewayProperties());
        }
        GatewayProperties gateway = rover.getGateway();
        if (gateway.getServer() == null) {
            gateway.setServer(new ServerProperties());
        }
        if (gateway.getProxy() == null) {
            gateway.setProxy(new ProxyProperties());
        }
        if (gateway.getFilters() == null) {
            gateway.setFilters(new FilterProperties());
        }
        if (gateway.getRateLimit() == null) {
            gateway.setRateLimit(new RateLimitProperties());
        }
        if (gateway.getCircuitBreaker() == null) {
            gateway.setCircuitBreaker(new CircuitBreakerProperties());
        }
        if (gateway.getRetry() == null) {
            gateway.setRetry(new RetryProperties());
        }
        if (gateway.getDiscovery() == null) {
            gateway.setDiscovery(new DiscoveryProperties());
        }
        if (gateway.getDiscovery().getNameserver() == null) {
            gateway.getDiscovery().setNameserver(new NameserverProperties());
        }
        if (gateway.getDiscovery().getNacos() == null) {
            gateway.getDiscovery().setNacos(new NacosProperties());
        }
        if (gateway.getMetrics() == null) {
            gateway.setMetrics(new MetricsProperties());
        }
        if (gateway.getTrace() == null) {
            gateway.setTrace(new TraceProperties());
        }
        return gateway;
    }

    String resolveStripPrefix(RouteProperties route) {
        if (route.getStripPrefix() != null) {
            return route.getStripPrefix();
        }
        if (gatewayProperties().getRewrite() == null) {
            return null;
        }
        return gatewayProperties().getRewrite().getStripPrefix();
    }

    @Data
    public static class RoverProperties {
        private GatewayProperties gateway = new GatewayProperties();
    }

    @Data
    public static class GatewayProperties {
        private int port = GatewayDefaults.HTTP_PORT;
        /** 是否开放 Admin 管理面及其运行时覆盖，默认开启以保持兼容。 */
        private boolean adminEnabled = true;
        /** 管理口鉴权 token（/_manage/** 校验）；空表示不鉴权 */
        private String adminToken;
        private ServerProperties server = new ServerProperties();
        private ProxyProperties proxy = new ProxyProperties();
        private FilterProperties filters = new FilterProperties();
        private RateLimitProperties rateLimit = new RateLimitProperties();
        private CircuitBreakerProperties circuitBreaker = new CircuitBreakerProperties();
        private RetryProperties retry = new RetryProperties();
        private LoadBalanceProperties loadbalance = new LoadBalanceProperties();
        private RewriteProperties rewrite = new RewriteProperties();
        private CorsProperties cors = new CorsProperties();
        private DiscoveryProperties discovery = new DiscoveryProperties();
        private MetricsProperties metrics = new MetricsProperties();
        private TraceProperties trace = new TraceProperties();
        private List<RouteProperties> routes = new ArrayList<>();
    }

    @Data
    public static class MetricsProperties {
        private boolean enabled = true;
        private int windowSeconds = GatewayDefaults.METRICS_WINDOW_SECONDS;
    }

    @Data
    public static class TraceProperties {
        private boolean enabled = true;
        private long slowThresholdMillis = GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS;
        private double sampleRate = GatewayDefaults.TRACE_SAMPLE_RATE;
    }

    @Data
    public static class LoadBalanceProperties {
        /** round_robin / random / weighted_round_robin / ip_hash / least_connections / 自定义 */
        private String strategy = LoadBalancer.ROUND_ROBIN;
    }

    @Data
    public static class DiscoveryProperties {
        /** static | nameserver | nacos */
        private String type = DiscoveryType.STATIC.name();
        private NameserverProperties nameserver = new NameserverProperties();
        private NacosProperties nacos = new NacosProperties();
    }

    @Data
    public static class NameserverProperties {
        private String address = NameserverConstants.DEFAULT_ADDRESS;
        private long reconcileIntervalMs = GatewayDefaults.RECONCILE_INTERVAL_MILLIS;
        /** 连接 Nameserver 订阅/查询时携带的协议 token；空表示不鉴权 */
        private String token;
    }

    @Data
    public static class NacosProperties {
        /** Nacos 服务端地址，例如 127.0.0.1:8848；也支持 Nacos SDK 的地址列表格式。 */
        private String serverAddr = "127.0.0.1:8848";
        /** Nacos 命名空间；留空使用 public 命名空间。 */
        private String namespace;
        /** Nacos 登录用户名；不启用鉴权时留空。 */
        private String username;
        /** Nacos 登录密码；不启用鉴权时留空。 */
        private String password;
        /** Nacos Naming 请求超时时间，单位为毫秒。 */
        private long timeoutMs = 3000;
    }

    @Data
    public static class FilterProperties {
        private boolean enabled = true;
        private String pluginDir = PluginSpiLoader.DEFAULT_DIR;
        private List<String> classes = new ArrayList<>();
        /** 是否装配访问日志过滤器；true 时打 debug，false 时不装 */
        private boolean accessLog = true;
    }

    @Data
    public static class RateLimitProperties {
        private boolean enabled = false;
        private String algorithm = RateLimitSettings.TOKEN_BUCKET;
        private String key = RateLimitSettings.PATH;
        private long permitsPerSecond = 1000;
        private long burst = 2000;
        private long limit = 1000;
        private int windowSeconds = 1;
    }

    @Data
    public static class CircuitBreakerProperties {
        private boolean enabled = false;
        private int failureThreshold = 5;
        private int openSeconds = 10;
        private String recovery = CircuitBreakerSettings.ALL;
    }

    @Data
    public static class RetryProperties {
        private boolean enabled = false;
    }

    @Data
    public static class ServerProperties {
        private int maxContentLengthBytes = GatewayDefaults.MAX_REQUEST_BODY_BYTES;
        /** 监听地址，默认 0.0.0.0；可收紧到本机/内网 */
        private String bindHost = GatewayDefaults.BIND_HOST;
        /**
         * 默认 false：Handler 走业务线程池，跟 EventLoop 收发包分开。
         * true 少一次 hop，但会占 I/O 线程；有阻塞插件必须保持 false。
         */
        private boolean dispatchOnEventLoop = false;
        /** auto / nio / epoll / kqueue。auto 有原生库就用。 */
        private String ioTransport = "auto";
        /** 在途闸门。0=默认 max(64, CPU×8)，也可 -Drover.gateway.maxInflight */
        private int maxInflight;
        /** 入站读空闲超时（秒）。0=默认 60 */
        private int idleTimeoutSeconds;
        /** 请求没收齐时，客户端多久不送字节就关连接（秒）。0=默认 30 */
        private int requestIdleTimeoutSeconds;
        /** 活跃 WebSocket 会话上限。0=默认 max(64, CPU×8) */
        private int maxWebSocketConnections;
        /** 活跃 SSE 流上限，和在途闸门分开计数。0=默认 max(1024, CPU×128) */
        private int maxSseConnections;
        /** 每个客户端 IP 的 SSE + WebSocket 并发上限。0=默认 256 */
        private int maxStreamsPerIp;
        /** 长连接建连速率上限（每秒，全局）。0=不限 */
        private int streamConnectRatePerSecond;
        /** 建连令牌桶突发容量。0=速率的 2 倍 */
        private int streamConnectBurst;
        /** 可信代理 IP / CIDR。直连对端在其中时才采信 X-Forwarded-For 取真实客户端 IP；默认空=只认直连地址 */
        private List<String> trustedProxies = new ArrayList<>();
    }

    @Data
    public static class ProxyProperties {
        private int connectTimeoutMillis = GatewayDefaults.CONNECT_TIMEOUT_MILLIS;
        private int requestTimeoutMillis = GatewayDefaults.REQUEST_TIMEOUT_MILLIS;
        /** netty=出站走 Netty；jdk=第一版 JDK HttpClient，留给对照和回滚 */
        private String outbound = "netty";
        /** 每条 EventLoop、每个后端一个池。0=默认 64 */
        private int maxConnectionsPerEventLoop;
        /** 池满后排队数。0=默认 256 */
        private int maxPendingAcquires;
        /** 出站池闲连接读空闲超时（秒）。0=默认 60 */
        private int idleTimeoutSeconds;
        /** SSE/WS 无数据期间的超时（秒）。0=默认 60 */
        private int streamIdleTimeoutSeconds;
        /** WebSocket 单帧载荷上限（字节），超限以 1009 关闭。0=默认 1048576 */
        private int webSocketMaxFramePayloadBytes;
        /** 长连接被拒时 Retry-After 基准秒数，实际在 [基准, 2×基准] 随机。0=默认 5 */
        private int streamRetryAfterSeconds;
    }

    @Data
    public static class RewriteProperties {
        private String stripPrefix;
    }

    @Data
    public static class CorsProperties {
        private boolean enabled = false;
        private List<String> allowedOrigins = new ArrayList<>();
        private List<String> allowedMethods = new ArrayList<>();
        private List<String> allowedHeaders = new ArrayList<>();
        private long maxAgeSeconds = GatewayDefaults.CORS_MAX_AGE_SECONDS;
        private boolean credentials = false;
    }

    @Data
    public static class RouteProperties {
        private String id;
        private String businessPrefix;
        private String targetUrl;
        /** 静态多上游，元素可写 http://host:port|weight */
        private List<String> targetUrls = new ArrayList<>();
        /** 动态多版本目标（同服务不同 group + 权重）；与 targetUrl/targetUrls 互斥 */
        private List<RouteTargetProperties> targets = new ArrayList<>();
        /** 灰度粘性键所在的请求头；为空时退到客户端 IP */
        private String stickyHeader;
        private String stripPrefix;
        /** 本路由的上游请求超时（毫秒）；不写沿用 proxy.requestTimeoutMillis */
        private Integer requestTimeoutMillis;
        /** 本路由 SSE/WS 无数据期间的超时（秒）；不写沿用 proxy.streamIdleTimeoutSeconds，0=不限制 */
        private Integer streamIdleTimeoutSeconds;
    }

    /** 路由的一个版本目标：注册中心里的某个服务 + 分组，以及它在该路由上的权重。 */
    @Data
    public static class RouteTargetProperties {
        private String serviceName;
        /** 版本分组；为空表示默认分组 */
        private String group;
        /** 权重，0 表示这个版本暂不接流 */
        private int weight = RouteTarget.DEFAULT_WEIGHT;
    }
}
