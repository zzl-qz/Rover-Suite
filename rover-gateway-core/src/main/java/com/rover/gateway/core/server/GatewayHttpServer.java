package com.rover.gateway.core.server;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigKeys;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.security.StrictSecurity;
import com.rover.common.security.TokenAuth;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.discovery.ServiceDiscoveryLoader;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 14:22:00
 * Description: 启动 Gateway HTTP 服务，按发现模式组装过滤器链
 */
@Slf4j
public class GatewayHttpServer {

    /**
     * 停机时排空 SSE / WebSocket 的总时限。各连接在前一半时间内随机错开结束（避免同一刻集体重连），
     * 后一半留给两端应答 Close。
     */
    private static final long STREAM_DRAIN_TIMEOUT_MILLIS = 3_000L;

    /** 监听端口。 */
    @Getter
    private final int port;

    /** 监听地址，默认 0.0.0.0。 */
    private final String bindHost;

    /** 管理口鉴权 token（/_manage/**）；空表示不鉴权。 */
    private final String adminToken;

    /** 是否启用 Admin 管理面与运行时配置 overlay。 */
    private final boolean adminEnabled;

    /** 单请求最大 body 字节数，超过 TooLongFrameException。 */
    private final int maxContentLengthBytes;

    /** CORS 跨域配置，未启用时为默认关闭对象。 */
    private final CorsSettings corsSettings;

    /** true：业务 Handler 挂 EventLoop；false：挂 biz 池。有阻塞插件必须 false。 */
    private final boolean dispatchOnEventLoop;

    /** 运行期传输、连接池与流控强类型配置。 */
    private final GatewayOptions options;

    /** 服务发现客户端，STATIC 时为 NoopServiceDiscovery。 */
    private final ServiceDiscovery serviceDiscovery;

    /** 网关运行时可变状态，含路由、过滤器链、配置管理。 */
    @Getter
    private final GatewayRuntime runtime;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private EventExecutorGroup bizGroup;
    private Channel serverChannel;

    /** 最简构造：仅指定端口，其余用默认值。 */
    public GatewayHttpServer(int port) {
        this(port, List.of(), GatewayDefaults.MAX_REQUEST_BODY_BYTES,
                HttpProxyClient.DEFAULT_CONNECT_TIMEOUT_MILLIS,
                HttpProxyClient.DEFAULT_REQUEST_TIMEOUT_MILLIS,
                new FilterSettings(), DiscoverySettings.staticDefaults());
    }

    /** 指定端口和初始路由表构造。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes) {
        this(port, routes, GatewayDefaults.MAX_REQUEST_BODY_BYTES,
                HttpProxyClient.DEFAULT_CONNECT_TIMEOUT_MILLIS,
                HttpProxyClient.DEFAULT_REQUEST_TIMEOUT_MILLIS,
                new FilterSettings(), DiscoverySettings.staticDefaults());
    }

    /** 指定端口、路由、body 上限和代理超时。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, DiscoverySettings.staticDefaults());
    }

    /** 全参数构造，组装 GatewayRuntime 并加载配置 overlay。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, LoadBalancer.ROUND_ROBIN);
    }

    /** 全参数构造（含负载均衡策略名）。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings,
            String loadBalanceStrategy) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, new CorsSettings());
    }

    /** 全参数构造（含负载均衡策略名和 CORS 配置）。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings,
            String loadBalanceStrategy,
            CorsSettings corsSettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                GatewayDefaults.BIND_HOST, null, true);
    }

    /** 全参数构造（含绑定地址与管理口 token）。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings,
            String loadBalanceStrategy,
            CorsSettings corsSettings,
            String bindHost,
            String adminToken) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                bindHost, adminToken, true,
                true, GatewayDefaults.METRICS_WINDOW_SECONDS,
                true, GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS, GatewayDefaults.TRACE_SAMPLE_RATE,
                GatewayDispatch.onEventLoop());
    }

    /** 全参数构造（可显式关闭 Admin 管理面）。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings,
            String loadBalanceStrategy,
            CorsSettings corsSettings,
            String bindHost,
            String adminToken,
            boolean adminEnabled) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                bindHost, adminToken, adminEnabled,
                true, GatewayDefaults.METRICS_WINDOW_SECONDS,
                true, GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS, GatewayDefaults.TRACE_SAMPLE_RATE,
                GatewayDispatch.onEventLoop());
    }

    /** 推荐使用 Builder 组装 GatewayHttpServer，避免多参数构造器重载。 */
    public static Builder builder(int port) {
        return new Builder(port);
    }

    private GatewayHttpServer(Builder builder) {
        this.port = builder.port;
        this.bindHost = builder.bindHost == null || builder.bindHost.isBlank()
                ? GatewayDefaults.BIND_HOST : builder.bindHost.trim();
        this.adminToken = builder.adminToken;
        this.adminEnabled = builder.adminEnabled;
        this.maxContentLengthBytes = builder.maxContentLengthBytes;
        this.corsSettings = builder.corsSettings == null ? new CorsSettings() : builder.corsSettings;
        this.options = builder.options == null ? GatewayOptions.fromSystemProperties() : builder.options;
        this.dispatchOnEventLoop = builder.dispatchOnEventLoop != null
                ? builder.dispatchOnEventLoop : this.options.dispatchOnEventLoop();
        DiscoverySettings settings = builder.discoverySettings == null
                ? DiscoverySettings.staticDefaults() : builder.discoverySettings;
        this.serviceDiscovery = ServiceDiscoveryLoader.load(settings);

        String lbStrategy = builder.loadBalanceStrategy == null || builder.loadBalanceStrategy.isBlank()
                ? LoadBalancer.ROUND_ROBIN
                : builder.loadBalanceStrategy.trim();
        GatewayRuntimeConfigManager configManager = seedRuntimeConfig(builder, lbStrategy);
        this.runtime = new GatewayRuntime(
                this.port,
                builder.routes,
                builder.connectTimeoutMillis,
                builder.requestTimeoutMillis,
                builder.filterSettings,
                settings,
                serviceDiscovery,
                configManager,
                this.adminToken,
                new RouteOverlayStore(RouteOverlayStore.DEFAULT_PATH, this.options.storage()),
                this.options);
        // 插件在 Runtime 构造期间注册自己的配置，随后再读取 overlay 才能恢复插件已保存的值。
        if (this.adminEnabled) {
            configManager.loadOverlayIfPresent();
        } else {
            log.info("Admin 管理面已关闭，跳过 Gateway 运行时配置覆盖文件");
        }
        configManager.getApplier().bind(runtime);
        // 把 overlay/当前值真正打进运行时（超时、过滤器、LB 与已装配插件）。
        configManager.reapplyAll();
    }

    private static GatewayRuntimeConfigManager seedRuntimeConfig(Builder builder, String lbStrategy) {
        FilterSettings filterSettings = builder.filterSettings;
        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager();
        configManager.seed(GatewayRuntimeConfigKeys.FILTER_ENABLED, String.valueOf(
                filterSettings == null || filterSettings.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.REQUEST_TIMEOUT_MILLIS,
                String.valueOf(builder.requestTimeoutMillis));
        configManager.seed(GatewayRuntimeConfigKeys.LOAD_BALANCE_STRATEGY, lbStrategy);
        RateLimitSettings rateLimit = filterSettings == null ? new RateLimitSettings() : filterSettings.getRateLimit();
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_ENABLED, String.valueOf(rateLimit.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_ALGORITHM, rateLimit.getAlgorithm());
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_KEY, rateLimit.getKey());
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_PERMITS_PER_SECOND,
                String.valueOf(rateLimit.getPermitsPerSecond()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_BURST, String.valueOf(rateLimit.getBurst()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_LIMIT, String.valueOf(rateLimit.getLimit()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_WINDOW_SECONDS,
                String.valueOf(rateLimit.getWindowSeconds()));
        CircuitBreakerSettings circuitBreaker = filterSettings == null
                ? new CircuitBreakerSettings()
                : filterSettings.getCircuitBreaker();
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_ENABLED,
                String.valueOf(circuitBreaker.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_FAILURE_THRESHOLD,
                String.valueOf(circuitBreaker.getFailureThreshold()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_OPEN_SECONDS,
                String.valueOf(circuitBreaker.getOpenSeconds()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_RECOVERY, circuitBreaker.getRecovery());
        configManager.seed(GatewayRuntimeConfigKeys.RETRY_ENABLED,
                String.valueOf(filterSettings != null && filterSettings.getRetry().isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.METRICS_ENABLED, String.valueOf(builder.metricsEnabled));
        configManager.seed(GatewayRuntimeConfigKeys.METRICS_WINDOW_SECONDS,
                String.valueOf(builder.metricsWindowSeconds));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_ENABLED, String.valueOf(builder.traceEnabled));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_SLOW_THRESHOLD_MILLIS,
                String.valueOf(builder.traceSlowThresholdMillis));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_SAMPLE_RATE, String.valueOf(builder.traceSampleRate));
        return configManager;
    }

    /** 全参数构造（含 YAML 观测开关与 EventLoop 分发；新代码推荐使用 {@link #builder(int)}）。 */
    public GatewayHttpServer(
            int port,
            List<RouteConfig> routes,
            int maxContentLengthBytes,
            int connectTimeoutMillis,
            int requestTimeoutMillis,
            FilterSettings filterSettings,
            DiscoverySettings discoverySettings,
            String loadBalanceStrategy,
            CorsSettings corsSettings,
            String bindHost,
            String adminToken,
            boolean adminEnabled,
            boolean metricsEnabled,
            int metricsWindowSeconds,
            boolean traceEnabled,
            long traceSlowThresholdMillis,
            double traceSampleRate,
            boolean dispatchOnEventLoop) {
        this(builder(port)
                .routes(routes)
                .maxContentLengthBytes(maxContentLengthBytes)
                .connectTimeoutMillis(connectTimeoutMillis)
                .requestTimeoutMillis(requestTimeoutMillis)
                .filterSettings(filterSettings)
                .discoverySettings(discoverySettings)
                .loadBalanceStrategy(loadBalanceStrategy)
                .corsSettings(corsSettings)
                .bindHost(bindHost)
                .adminToken(adminToken)
                .adminEnabled(adminEnabled)
                .metricsEnabled(metricsEnabled)
                .metricsWindowSeconds(metricsWindowSeconds)
                .traceEnabled(traceEnabled)
                .traceSlowThresholdMillis(traceSlowThresholdMillis)
                .traceSampleRate(traceSampleRate)
                .dispatchOnEventLoop(dispatchOnEventLoop));
    }

    /**
     * 用启动时读到的 overlay 版本元信息对齐运行时版本号。
     *
     * @param revision    已确认版本号
     * @param operationId 产生该版本的操作 ID，可为空
     */
    public void restoreRoutesRevision(int revision, String operationId) {
        runtime.restoreRoutesRevision(revision, operationId);
    }

    public void initializeManagedState() { runtime.initializeManagedState(); }

    /**
     * 启动服务发现、Netty 服务端并开始监听。
     */
    public void start() {
        serviceDiscovery.start();

        IoTransport io = IoTransport.resolve(options.ioTransport());
        bossGroup = io.newGroup(1);
        workerGroup = io.newGroup(0);
        if (!dispatchOnEventLoop) {
            bizGroup = new DefaultEventExecutorGroup(options.bizThreads());
        }
        int inboundIdleSeconds = options.inboundIdleTimeoutSeconds();
        int requestIdleSeconds = options.requestIdleTimeoutSeconds();

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(io.serverChannelClass())
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            var pipeline = ch.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new IdleStateHandler(inboundIdleSeconds, 0, 0, TimeUnit.SECONDS))
                                    .addLast("inboundIdleCloser", new InboundIdleCloser())
                                    .addLast(new HttpServerKeepAliveHandler())
                                    .addLast(new CorsHandler(corsSettings));
                            GatewayHttpServerHandler handler = new GatewayHttpServerHandler(
                                    runtime, adminEnabled, maxContentLengthBytes);
                            if (dispatchOnEventLoop) {
                                // 轻路径：别再 hop 到 biz 池。插件禁止阻塞 EventLoop。
                                pipeline.addLast(handler);
                            } else {
                                pipeline.addLast(bizGroup, handler);
                            }
                        }
                    });

            serverChannel = bootstrap.bind(bindHost, port).sync().channel();
            warnIfAdminTokenBlank();
            log.info("Rover Gateway HTTP server listening on {}:{}, ioTransport={}, discovery={}, adminEnabled={}, dispatchOnEventLoop={}, inboundIdleTimeoutSeconds={}, requestIdleTimeoutSeconds={}, managePrefix={}",
                    bindHost, port, io.name().toLowerCase(), runtime.getDiscoveryType(), adminEnabled,
                    dispatchOnEventLoop,
                    inboundIdleSeconds,
                    requestIdleSeconds,
                    adminEnabled ? ManageApiPaths.PREFIX : "disabled");
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            shutdown();
            throw new IllegalStateException("启动 Gateway HTTP 服务被中断", err);
        } catch (RuntimeException err) {
            shutdown();
            throw err;
        }
    }

    /**
     * 管理面开启且 token 为空：默认 WARN；严格安全模式直接启动失败。
     * 开启：环境变量 ROVER_STRICT_SECURITY=true 或 -Drover.strictSecurity=true
     */
    private void warnIfAdminTokenBlank() {
        if (!adminEnabled || !TokenAuth.isBlank(adminToken)) {
            return;
        }
        String message = "管理口 adminToken 为空，/_manage/** 不鉴权；当前 bindHost=" + bindHost
                + "。若对公网或局域网暴露，等同可改路由/配置。生产请设置 adminToken，或收紧 bindHost。"
                + "正式环境可设 ROVER_STRICT_SECURITY=true 强制拒绝空 token 启动。";
        if (StrictSecurity.enabled()) {
            throw new IllegalStateException(message);
        }
        log.warn(message);
    }

    /** 关闭 Netty 通道、线程池和服务发现客户端。 */
    public void shutdown() {
        // 先停止接新连接，再排空长连接，最后才关事件循环（和 Envoy/Nginx 的 drain 顺序一致）。
        if (serverChannel != null) {
            serverChannel.close();
        }
        try {
            runtime.drainLongLivedConnections(STREAM_DRAIN_TIMEOUT_MILLIS);
        } catch (Exception ex) {
            log.warn("排空长连接失败", ex);
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
        if (bizGroup != null) {
            bizGroup.shutdownGracefully();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
        try {
            serviceDiscovery.close();
        } catch (Exception ex) {
            log.warn("关闭服务发现失败", ex);
        }
        runtime.close();
    }

    /** 具名建造器：替代多参数构造器重载，让启动装配一眼读懂。 */
    public static final class Builder {
        private final int port;
        private List<RouteConfig> routes = List.of();
        private int maxContentLengthBytes = GatewayDefaults.MAX_REQUEST_BODY_BYTES;
        private int connectTimeoutMillis = HttpProxyClient.DEFAULT_CONNECT_TIMEOUT_MILLIS;
        private int requestTimeoutMillis = HttpProxyClient.DEFAULT_REQUEST_TIMEOUT_MILLIS;
        private FilterSettings filterSettings = new FilterSettings();
        private DiscoverySettings discoverySettings = DiscoverySettings.staticDefaults();
        private String loadBalanceStrategy = LoadBalancer.ROUND_ROBIN;
        private CorsSettings corsSettings = new CorsSettings();
        private String bindHost = GatewayDefaults.BIND_HOST;
        private String adminToken;
        private boolean adminEnabled = true;
        private boolean metricsEnabled = true;
        private int metricsWindowSeconds = GatewayDefaults.METRICS_WINDOW_SECONDS;
        private boolean traceEnabled = true;
        private long traceSlowThresholdMillis = GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS;
        private double traceSampleRate = GatewayDefaults.TRACE_SAMPLE_RATE;
        private Boolean dispatchOnEventLoop;
        private GatewayOptions options;

        private Builder(int port) {
            this.port = port;
        }

        public Builder routes(List<RouteConfig> value) { this.routes = value == null ? List.of() : value; return this; }
        public Builder maxContentLengthBytes(int value) { this.maxContentLengthBytes = value; return this; }
        public Builder connectTimeoutMillis(int value) { this.connectTimeoutMillis = value; return this; }
        public Builder requestTimeoutMillis(int value) { this.requestTimeoutMillis = value; return this; }
        public Builder filterSettings(FilterSettings value) { this.filterSettings = value; return this; }
        public Builder discoverySettings(DiscoverySettings value) { this.discoverySettings = value; return this; }
        public Builder loadBalanceStrategy(String value) { this.loadBalanceStrategy = value; return this; }
        public Builder corsSettings(CorsSettings value) { this.corsSettings = value; return this; }
        public Builder bindHost(String value) { this.bindHost = value; return this; }
        public Builder adminToken(String value) { this.adminToken = value; return this; }
        public Builder adminEnabled(boolean value) { this.adminEnabled = value; return this; }
        public Builder metricsEnabled(boolean value) { this.metricsEnabled = value; return this; }
        public Builder metricsWindowSeconds(int value) { this.metricsWindowSeconds = value; return this; }
        public Builder traceEnabled(boolean value) { this.traceEnabled = value; return this; }
        public Builder traceSlowThresholdMillis(long value) { this.traceSlowThresholdMillis = value; return this; }
        public Builder traceSampleRate(double value) { this.traceSampleRate = value; return this; }
        public Builder dispatchOnEventLoop(boolean value) { this.dispatchOnEventLoop = value; return this; }
        public Builder options(GatewayOptions value) { this.options = value; return this; }

        public GatewayHttpServer build() {
            return new GatewayHttpServer(this);
        }
    }
}
