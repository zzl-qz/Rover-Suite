package com.rover.gateway.bootstrap.config;

import com.rover.common.constants.NameserverConstants;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import com.rover.common.plugin.PluginSpiLoader;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.server.CorsSettings;
import com.rover.gateway.core.tls.TlsSettings;
import com.rover.gateway.core.trace.OtlpSettings;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /** YAML > -D > 默认 0（按 CPU 自动收敛至 [2, 16]）。 */
    public int getWorkerThreadsOrDefault() {
        int yaml = gatewayProperties().getServer().getWorkerThreads();
        if (yaml > 0) {
            return yaml;
        }
        return Math.max(0, Integer.getInteger(GatewaySystemProperties.WORKER_THREADS, 0));
    }

    /** YAML > -D > 默认 false（仅 Epoll/KQueue 生效）。 */
    public boolean isReusePortOrDefault() {
        Boolean yaml = gatewayProperties().getServer().getReusePort();
        if (yaml != null) {
            return yaml;
        }
        return Boolean.parseBoolean(System.getProperty(GatewayOptions.REUSE_PORT_PROPERTY, "false"));
    }

    /** YAML > -D > 默认 0（关闭；正数在 Epoll/KQueue 上启用 TCP_FASTOPEN）。 */
    public int getTcpFastOpenOrDefault() {
        int yaml = gatewayProperties().getServer().getTcpFastOpen();
        if (yaml > 0) {
            return yaml;
        }
        return Math.max(0, Integer.getInteger(GatewayOptions.TCP_FAST_OPEN_PROPERTY, 0));
    }

    /**
     * 按 {@code YAML > -D > 默认值} 合并生成不可变运行期配置，不再向全局 {@code System.properties} 回写。
     */
    public GatewayOptions toGatewayOptions() {
        return GatewayConfigMapper.toGatewayOptions(this);
    }

    /**
     * 解析 Gateway 持久化存储配置。
     * 未显式配置时默认返回 null（由各存储默认在 overlay 同目录创建内置 SQLite 单文件）。
     */
    public DatabaseConfig toStorageConfig() {
        StorageProperties storage = gatewayProperties().getStorage();
        if (storage == null) {
            return null;
        }
        boolean hasType = storage.getType() != null && !storage.getType().isBlank();
        boolean hasUrl = storage.getUrl() != null && !storage.getUrl().isBlank();
        boolean hasPath = storage.getPath() != null && !storage.getPath().isBlank();
        if (!hasType && !hasUrl && !hasPath) {
            return null;
        }
        DatabaseType resolvedType = !hasType && hasUrl
                ? DatabaseType.detectFromJdbcUrl(storage.getUrl())
                : DatabaseType.from(storage.getType());
        if (resolvedType.isEmbedded() && !hasUrl && !hasPath) {
            // 仅指定 type=sqlite / type=h2 而未指定路径时，沿用默认 overlay 目录（通过非空占位路径触发 deriveSibling）
            String fallbackPath = com.rover.gateway.core.route.RouteOverlayStore.DEFAULT_PATH.toString();
            return DatabaseConfig.resolve(resolvedType.name(), fallbackPath, null,
                    storage.getUsername(), storage.getPassword(), storage.getMaxPoolSize());
        }
        return DatabaseConfig.resolve(storage.getType(), storage.getPath(), storage.getUrl(),
                storage.getUsername(), storage.getPassword(), storage.getMaxPoolSize());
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

    /** 把配置的可复用插件组合（pluginConfigs）转换为防御性深拷贝副本。 */
    public Map<String, Map<String, Map<String, Object>>> toPluginConfigs() {
        return GatewayConfigMapper.toPluginConfigs(this);
    }

    public DiscoverySettings toDiscoverySettings() {
        return GatewayConfigMapper.toDiscoverySettings(this);
    }

    /** 把 yml 的 tls 配置转为 core 的不可变 TlsSettings。 */
    public TlsSettings toTlsSettings() {
        return GatewayConfigMapper.toTlsSettings(this);
    }

    /** 把 yml 的 healthCheck 配置转为 core 的不可变 HealthCheckSettings。 */
    public HealthCheckSettings toHealthCheckSettings() {
        return GatewayConfigMapper.toHealthCheckSettings(this);
    }

    /** 把 yml 的 otlp 配置转为 core 的不可变 OtlpSettings。 */
    public OtlpSettings toOtlpSettings() {
        return GatewayConfigMapper.toOtlpSettings(this);
    }

    /** 把 yml 与 -D 合并后的全局异步访问日志配置转为不可变 GlobalAccessLogSettings。 */
    public GlobalAccessLogSettings toAccessLogSettings() {
        return GatewayConfigMapper.toAccessLogSettings(this);
    }

    /** 把 yml 与 -D 合并后的多节点配置同步配置转为不可变 GlobalSyncSettings。 */
    public GlobalSyncSettings toSyncSettings() {
        return GatewayConfigMapper.toSyncSettings(this);
    }

    GatewayProperties gatewayProperties() {
        if (rover == null) {
            rover = new RoverProperties();
        }
        GatewayProperties gateway = fill(rover::getGateway, rover::setGateway, GatewayProperties::new);
        fill(gateway::getServer, gateway::setServer, ServerProperties::new);
        fill(gateway::getProxy, gateway::setProxy, ProxyProperties::new);
        fill(gateway::getFilters, gateway::setFilters, FilterProperties::new);
        fill(gateway::getRateLimit, gateway::setRateLimit, RateLimitProperties::new);
        fill(gateway::getCircuitBreaker, gateway::setCircuitBreaker, CircuitBreakerProperties::new);
        fill(gateway::getRetry, gateway::setRetry, RetryProperties::new);
        DiscoveryProperties discovery = fill(gateway::getDiscovery, gateway::setDiscovery, DiscoveryProperties::new);
        fill(discovery::getNameserver, discovery::setNameserver, NameserverProperties::new);
        fill(discovery::getNacos, discovery::setNacos, NacosProperties::new);
        fill(gateway::getMetrics, gateway::setMetrics, MetricsProperties::new);
        fill(gateway::getTrace, gateway::setTrace, TraceProperties::new);
        fill(gateway::getTls, gateway::setTls, TlsProperties::new);
        fill(gateway::getHealthCheck, gateway::setHealthCheck, HealthCheckProperties::new);
        fill(gateway::getOtlp, gateway::setOtlp, OtlpProperties::new);
        fill(gateway::getAccessLog, gateway::setAccessLog, AccessLogProperties::new);
        fill(gateway::getSync, gateway::setSync, SyncProperties::new);
        fill(gateway::getStorage, gateway::setStorage, StorageProperties::new);
        fill(gateway::getPluginConfigs, gateway::setPluginConfigs, LinkedHashMap::new);
        return gateway;
    }

    /** YAML 绑定可能把嵌套对象留成 null，读取前补上和字段初始值相同的默认对象。 */
    private static <T> T fill(java.util.function.Supplier<T> get, java.util.function.Consumer<T> set,
                              java.util.function.Supplier<T> factory) {
        T value = get.get();
        if (value != null) {
            return value;
        }
        value = factory.get();
        set.accept(value);
        return value;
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
        private TlsProperties tls = new TlsProperties();
        private HealthCheckProperties healthCheck = new HealthCheckProperties();
        private OtlpProperties otlp = new OtlpProperties();
        private AccessLogProperties accessLog = new AccessLogProperties();
        private SyncProperties sync = new SyncProperties();
        private StorageProperties storage = new StorageProperties();
        /** 可复用命名插件组合（模板）：key 为组合 ID，value 为 插件名 -> 插件参数表。 */
        private Map<String, Map<String, Map<String, Object>>> pluginConfigs = new LinkedHashMap<>();
        private List<RouteProperties> routes = new ArrayList<>();
    }

    @Data
    public static class StorageProperties {
        /** 数据库类型：sqlite（默认内置）| mysql | postgresql | h2。 */
        private String type;
        /** 嵌入式数据库（sqlite / h2）基础文件路径；留空默认落在 routes.overlay.json 同目录。 */
        private String path;
        /** 外置数据库（mysql / postgresql）完整 JDBC URL。 */
        private String url;
        private String username;
        private String password;
        /** 连接池大小；<=0 按数据库类型取默认值（嵌入式 1，外置 10）。 */
        private int maxPoolSize;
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
    public static class TlsProperties {
        private boolean enabled = false;
        private String certPath;
        private String keyPath;
        private String keyPassword;
        private boolean http2Enabled = true;
        private Map<String, SniCertProperties> sniCerts = new LinkedHashMap<>();
        private List<String> protocols = new ArrayList<>();
        /** 入站 mTLS 客户端认证模式：NONE（默认）/ OPTIONAL / REQUIRE（大小写不敏感）。 */
        private String clientAuth = "NONE";
        /** 入站 mTLS 校验客户端证书所用的 CA PEM 路径；留空则使用系统默认 CA 信任库。 */
        private String trustCertPath;
        /** 是否向后端透传经 mTLS 验真的客户端证书身份头；未显式配置时在 clientAuth != NONE 下默认开启。 */
        private Boolean forwardClientCertHeaders;
        private boolean outboundInsecureSkipVerify = false;
        private String outboundTrustCertPath;
        /** 出站 mTLS 向后端出示的客户端证书 PEM 路径（须与 outboundKeyPath 成对配置）。 */
        private String outboundCertPath;
        /** 出站 mTLS 向后端出示的客户端私钥 PEM 路径（须与 outboundCertPath 成对配置）。 */
        private String outboundKeyPath;
        /** 出站 mTLS 客户端私钥口令（可选）。 */
        private String outboundKeyPassword;
    }

    @Data
    public static class SniCertProperties {
        private String certPath;
        private String keyPath;
        private String keyPassword;
    }

    @Data
    public static class HealthCheckProperties {
        private boolean enabled = HealthCheckSettings.DEFAULT_ENABLED;
        /** tcp | http */
        private String type = HealthCheckSettings.DEFAULT_TYPE.name().toLowerCase();
        private String httpPath = HealthCheckSettings.DEFAULT_HTTP_PATH;
        private long intervalMillis = HealthCheckSettings.DEFAULT_INTERVAL_MILLIS;
        private int timeoutMillis = HealthCheckSettings.DEFAULT_TIMEOUT_MILLIS;
        private int unhealthyThreshold = HealthCheckSettings.DEFAULT_UNHEALTHY_THRESHOLD;
        private int healthyThreshold = HealthCheckSettings.DEFAULT_HEALTHY_THRESHOLD;
        private List<Integer> expectedStatuses = new ArrayList<>();
    }

    @Data
    public static class OtlpProperties {
        private boolean enabled = OtlpSettings.DEFAULT_ENABLED;
        private String endpoint = OtlpSettings.DEFAULT_ENDPOINT;
        private String serviceName = OtlpSettings.DEFAULT_SERVICE_NAME;
        private Map<String, String> headers = new LinkedHashMap<>();
        private int batchSize = OtlpSettings.DEFAULT_BATCH_SIZE;
        private long flushIntervalMillis = OtlpSettings.DEFAULT_FLUSH_INTERVAL_MILLIS;
        private int queueCapacity = OtlpSettings.DEFAULT_QUEUE_CAPACITY;
        private long timeoutMillis = OtlpSettings.DEFAULT_TIMEOUT_MILLIS;
    }

    @Data
    public static class AccessLogProperties {
        private Boolean enabled;
        private String sink;
        private String filePath;
        private Integer maxFileSizeMb;
        private Integer maxBackups;
        private String httpEndpoint;
        private Boolean alwaysLogErrors;
        private Long slowThresholdMs;
        private Double sampleRate;
        private Integer maxQueueSize;
        private Integer batchSize;
        private Integer flushIntervalMs;
        private List<String> includeHeaders = new ArrayList<>();
        private List<String> redactHeaders = new ArrayList<>();

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }
    }

    @Data
    public static class SyncProperties {
        private Boolean enabled;
        /** redis | postgresql | polling */
        private String type;
        private String nodeId;
        private String channel;
        private String redisHost;
        private Integer redisPort;
        private String redisPassword;
        private Integer redisDatabase;
        private String pgUrl;
        private String pgUsername;
        private String pgPassword;
        private Long pollIntervalMs;

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }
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
        /** Netty Worker EventLoop 线程数。0=自动收敛 min(max(2, CPU), 16)，允许 0~256，也可 -Drover.gateway.workerThreads */
        private int workerThreads;
        /** 是否启用内核 SO_REUSEPORT（Linux Epoll / macOS KQueue 生效），默认 false；也可 -Drover.gateway.server.reusePort */
        private Boolean reusePort;
        /** TCP_FASTOPEN 队列长度；0=关闭，正数（如 256）在支持的原生传输下启用，也可 -Drover.gateway.server.tcpFastOpen */
        private int tcpFastOpen;

        public boolean isReusePort() {
            return Boolean.TRUE.equals(reusePort);
        }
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
        /** 可选：匹配的 Host 列表（精确 api.example.com 或通配 *.example.com）。 */
        private List<String> hosts = new ArrayList<>();
        /** 可选：匹配的 HTTP 方法列表（GET/POST/PUT/DELETE/PATCH/HEAD/OPTIONS 等）。 */
        private List<String> methods = new ArrayList<>();
        /** 可选：显式路由优先级，值越大越优先；不写默认 0。 */
        private Integer priority;
        /** 可选：请求头/查询参数匹配条件列表（全部满足才命中）。 */
        private List<RouteConditionProperties> conditions = new ArrayList<>();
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
        /** 可选：引用的可复用插件组合 ID（对应 rover.gateway.pluginConfigs 下的键）。 */
        private String pluginConfigId;
        /** 路由级插件编排配置：key 为插件名，value 为该插件参数表；与 pluginConfigId 合并时以内联配置优先。 */
        private Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();
    }

    /** 路由的多维匹配条件（YAML 绑定形态，对应 {@link com.rover.gateway.core.route.RouteCondition}）。 */
    @Data
    public static class RouteConditionProperties {
        /** 条件来源：header 或 query。 */
        private String source;
        /** 请求头名或查询参数名。 */
        private String name;
        /** 操作符：== / != / ~= / in / exists。 */
        private String operator;
        /** 单值或正则表达式（用于 == / != / ~=）。 */
        private String value;
        /** 候选值集合（用于 in）。 */
        private List<String> values = new ArrayList<>();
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
