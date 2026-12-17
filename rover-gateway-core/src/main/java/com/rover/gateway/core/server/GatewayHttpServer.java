package com.rover.gateway.core.server;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.security.StrictSecurity;
import com.rover.common.security.TokenAuth;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.ServiceDiscoveryLoader;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.manage.GatewayManageApi;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.sync.ConfigSyncBus;
import com.rover.gateway.core.tls.GatewayAlpnHandler;
import com.rover.gateway.core.tls.OutboundTlsSupport;
import com.rover.gateway.core.tls.SniCertRegistry;
import com.rover.gateway.core.tls.TlsContextFactory;
import com.rover.gateway.core.tls.TlsSettings;
import com.rover.gateway.core.trace.OtlpSettings;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.unix.UnixChannelOption;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 14:22:00
 * Description: 启动 Gateway HTTP 服务，按发现模式组装过滤器链
 */
@Slf4j
public class GatewayHttpServer implements AutoCloseable {

    /**
     * 停机时排空 SSE / WebSocket 的总时限。各连接在前一半时间内随机错开结束（避免同一刻集体重连），
     * 后一半留给两端应答 Close。
     */
    private static final long STREAM_DRAIN_TIMEOUT_MILLIS = 3_000L;

    /** 自动推断 Worker EventLoop 线程数的上下限：避免高核数机器按 Netty 默认 2*CPU 过度抢占。 */
    static final int MIN_AUTO_WORKER_THREADS = 2;
    static final int MAX_AUTO_WORKER_THREADS = 16;

    /** TCP / HTTP 入站高性能网络参数常量（避免魔法数字）。 */
    static final int SERVER_SO_BACKLOG = 4096;
    static final int HTTP_MAX_INITIAL_LINE_LENGTH = 4096;
    static final int HTTP_MAX_HEADER_SIZE = 8192;
    static final int HTTP_MAX_CHUNK_SIZE = 65_536;
    static final int RECV_BUF_MIN_BYTES = 2048;
    static final int RECV_BUF_INITIAL_BYTES = 16_384;
    static final int RECV_BUF_MAX_BYTES = 65_536;
    static final int WRITE_WATER_MARK_LOW_BYTES = 64 * 1024;
    static final int WRITE_WATER_MARK_HIGH_BYTES = 256 * 1024;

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

    /** true：过滤器链直接跑在 EventLoop；false：仅将过滤器链/管理 API 投递到 bizGroup，body 仍留 EventLoop。 */
    private final boolean dispatchOnEventLoop;

    /** 运行期传输、连接池与流控强类型配置。 */
    private final GatewayOptions options;

    /** 服务发现客户端，STATIC 时为 NoopServiceDiscovery。 */
    private final ServiceDiscovery serviceDiscovery;

    /** 网关运行时可变状态，含路由、过滤器链、配置管理。 */
    @Getter
    private final GatewayRuntime runtime;

    /** 服务端级共享管理口 API 实例，避免每条 TCP 连接 / HTTP/2 流重复创建。 */
    private final GatewayManageApi manageApi;

    /** 入站多域名 SNI 证书注册表；未启用入站 TLS 时为 null（零开销明文管道）。 */
    private final SniCertRegistry sniCertRegistry;

    /** 出站 HTTPS/WSS 客户端 TLS 上下文句柄（支持随 reloadTls 原子热更新）。 */
    private final OutboundTlsSupport.Holder outboundTlsHolder;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private EventExecutorGroup bizGroup;
    private Channel serverChannel;
    @Getter
    private volatile ConfigSyncBus configSyncBus;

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
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, DiscoverySettings.staticDefaults());
    }

    /** 全参数构造，组装 GatewayRuntime 并加载配置 overlay。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings,
            DiscoverySettings discoverySettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, LoadBalancer.ROUND_ROBIN);
    }

    /** 全参数构造（含负载均衡策略名）。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings,
            DiscoverySettings discoverySettings, String loadBalanceStrategy) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, new CorsSettings());
    }

    /** 全参数构造（含负载均衡策略名和 CORS 配置）。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings,
            DiscoverySettings discoverySettings, String loadBalanceStrategy, CorsSettings corsSettings) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                GatewayDefaults.BIND_HOST, null, true);
    }

    /** 全参数构造（含绑定地址与管理口 token）。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings,
            DiscoverySettings discoverySettings, String loadBalanceStrategy, CorsSettings corsSettings,
            String bindHost, String adminToken) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                bindHost, adminToken, true, true, GatewayDefaults.METRICS_WINDOW_SECONDS,
                true, GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS, GatewayDefaults.TRACE_SAMPLE_RATE,
                GatewayDispatch.onEventLoop());
    }

    /** 全参数构造（可显式关闭 Admin 管理面）。 */
    public GatewayHttpServer(int port, List<RouteConfig> routes, int maxContentLengthBytes,
            int connectTimeoutMillis, int requestTimeoutMillis, FilterSettings filterSettings,
            DiscoverySettings discoverySettings, String loadBalanceStrategy, CorsSettings corsSettings,
            String bindHost, String adminToken, boolean adminEnabled) {
        this(port, routes, maxContentLengthBytes, connectTimeoutMillis, requestTimeoutMillis,
                filterSettings, discoverySettings, loadBalanceStrategy, corsSettings,
                bindHost, adminToken, adminEnabled, true, GatewayDefaults.METRICS_WINDOW_SECONDS,
                true, GatewayDefaults.TRACE_SLOW_THRESHOLD_MILLIS, GatewayDefaults.TRACE_SAMPLE_RATE,
                GatewayDispatch.onEventLoop());
    }

    /** 全参数构造（含 YAML 观测开关与 EventLoop 分发；新代码推荐使用 {@link #builder(int)}）。 */
    public GatewayHttpServer(
            int port, List<RouteConfig> routes, int maxContentLengthBytes, int connectTimeoutMillis,
            int requestTimeoutMillis, FilterSettings filterSettings, DiscoverySettings discoverySettings,
            String loadBalanceStrategy, CorsSettings corsSettings, String bindHost, String adminToken,
            boolean adminEnabled, boolean metricsEnabled, int metricsWindowSeconds, boolean traceEnabled,
            long traceSlowThresholdMillis, double traceSampleRate, boolean dispatchOnEventLoop) {
        this(builder(port).routes(routes).maxContentLengthBytes(maxContentLengthBytes)
                .connectTimeoutMillis(connectTimeoutMillis).requestTimeoutMillis(requestTimeoutMillis)
                .filterSettings(filterSettings).discoverySettings(discoverySettings)
                .loadBalanceStrategy(loadBalanceStrategy).corsSettings(corsSettings).bindHost(bindHost)
                .adminToken(adminToken).adminEnabled(adminEnabled).metricsEnabled(metricsEnabled)
                .metricsWindowSeconds(metricsWindowSeconds).traceEnabled(traceEnabled)
                .traceSlowThresholdMillis(traceSlowThresholdMillis).traceSampleRate(traceSampleRate)
                .dispatchOnEventLoop(dispatchOnEventLoop));
    }

    /** 推荐使用 Builder 组装 GatewayHttpServer，避免多参数构造器重载。 */
    public static Builder builder(int port) {
        return new Builder(port);
    }

    private GatewayHttpServer(Builder builder) {
        this.port = builder.port;
        this.bindHost = builder.bindHost == null || builder.bindHost.isBlank()
                ? GatewayDefaults.BIND_HOST
                : builder.bindHost.trim();
        this.adminToken = builder.adminToken;
        this.adminEnabled = builder.adminEnabled;
        this.maxContentLengthBytes = builder.maxContentLengthBytes;
        this.corsSettings = builder.corsSettings == null ? new CorsSettings() : builder.corsSettings;
        GatewayOptions baseOptions = builder.options == null
                ? GatewayOptions.fromSystemProperties()
                : builder.options;
        this.options = mergeBuilderPluginOptions(baseOptions, builder);
        this.dispatchOnEventLoop = builder.dispatchOnEventLoop != null
                ? builder.dispatchOnEventLoop
                : this.options.dispatchOnEventLoop();
        DiscoverySettings settings = builder.discoverySettings == null
                ? DiscoverySettings.staticDefaults()
                : builder.discoverySettings;
        this.serviceDiscovery = ServiceDiscoveryLoader.load(settings);

        String lbStrategy = builder.loadBalanceStrategy == null || builder.loadBalanceStrategy.isBlank()
                ? LoadBalancer.ROUND_ROBIN
                : builder.loadBalanceStrategy.trim();
        GatewayRuntimeConfigManager configManager = GatewayRuntimeConfigSeeder.seed(
                builder.filterSettings,
                builder.requestTimeoutMillis,
                lbStrategy,
                builder.metricsEnabled,
                builder.metricsWindowSeconds,
                builder.traceEnabled,
                builder.traceSlowThresholdMillis,
                builder.traceSampleRate);
        TlsSettings effectiveTls = builder.tlsSettings == null
                ? TlsSettings.outboundFromSystemProperties()
                : builder.tlsSettings;
        this.sniCertRegistry = effectiveTls.enabled() ? new SniCertRegistry(effectiveTls) : null;
        this.outboundTlsHolder = OutboundTlsSupport.createHolder(effectiveTls);

        Path overlayPath = builder.routeOverlayPath == null
                ? RouteOverlayStore.DEFAULT_PATH
                : builder.routeOverlayPath;
        this.runtime = OutboundTlsSupport.withHolder(this.outboundTlsHolder, () -> new GatewayRuntime(
                this.port,
                builder.routes,
                builder.connectTimeoutMillis,
                builder.requestTimeoutMillis,
                builder.filterSettings,
                settings,
                serviceDiscovery,
                configManager,
                this.adminToken,
                new RouteOverlayStore(overlayPath, this.options.storage()),
                this.options,
                builder.healthCheckSettings,
                builder.otlpSettings));
        // 插件在 Runtime 构造期间注册自己的配置，随后再读取 overlay 才能恢复插件已保存的值。
        if (this.adminEnabled) {
            configManager.loadOverlayIfPresent();
        } else {
            log.info("Admin 管理面已关闭，跳过 Gateway 运行时配置覆盖文件");
        }
        configManager.getApplier().bind(runtime);
        // 把 overlay/当前值真正打进运行时（超时、过滤器、LB 与已装配插件）。
        configManager.reapplyAll();
        this.manageApi = this.adminEnabled ? new GatewayManageApi(this.runtime) : null;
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

    public void initializeManagedState() {
        runtime.initializeManagedState();
    }

    /** 是否已启用入站 TLS（HTTPS / HTTP/2 ALPN）。 */
    public boolean isTlsEnabled() {
        return sniCertRegistry != null;
    }

    /** 当前生效的入站 TLS 配置；未启用入站 TLS 时返回 null。 */
    public TlsSettings getTlsSettings() {
        return sniCertRegistry == null ? null : sniCertRegistry.currentSettings();
    }

    /**
     * 零停机热重载 TLS/SNI 证书与出站信任配置：
     * 新配置中任一证书编译失败都会直接抛异常，已生效的旧证书映射不受影响。
     */
    public void reloadTls(TlsSettings newSettings) {
        Checks.isNotNull(newSettings, () -> new IllegalArgumentException("TlsSettings 不能为空"));
        if (sniCertRegistry != null) {
            sniCertRegistry.reload(newSettings);
            outboundTlsHolder.reload(newSettings);
            return;
        }
        Checks.isTrue(!newSettings.enabled(),
                () -> new IllegalStateException("当前 Gateway 未启用入站 TLS，无法热开启入站监听"));
        outboundTlsHolder.reload(newSettings);
    }

    /** 按配置解析 Worker EventLoop 线程数：>0 使用显式值，==0 自动收敛至 [2, 16]。 */
    static int resolveWorkerThreads(int configured) {
        return resolveWorkerThreads(configured, Runtime.getRuntime().availableProcessors());
    }

    static int resolveWorkerThreads(int configured, int availableProcessors) {
        if (configured > 0) {
            return configured;
        }
        return Math.min(Math.max(MIN_AUTO_WORKER_THREADS, availableProcessors), MAX_AUTO_WORKER_THREADS);
    }

    /** 按实际传输族安全应用 SO_REUSEPORT 与 TCP_FASTOPEN；NIO 不支持时仅打 INFO 提示并忽略。 */
    static void applyNativeServerOptions(ServerBootstrap bootstrap, IoTransport io, GatewayOptions opts) {
        if (opts.reusePort()) {
            switch (io) {
                case EPOLL -> bootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
                case KQUEUE -> bootstrap.option(UnixChannelOption.SO_REUSEPORT, true);
                case NIO -> log.info("server.reusePort=true 在 NIO 传输下不支持，已自动忽略（仅 Epoll/KQueue 生效）");
            }
        }
        int tcpFastOpen = opts.tcpFastOpen();
        if (tcpFastOpen > 0) {
            if (io == IoTransport.EPOLL || io == IoTransport.KQUEUE) {
                bootstrap.option(ChannelOption.TCP_FASTOPEN, tcpFastOpen);
            } else {
                log.info("server.tcpFastOpen={} 在 NIO 传输下不支持，已自动忽略（仅 Epoll/KQueue 生效）",
                        tcpFastOpen);
            }
        }
    }

    /** 启动服务发现、Netty 服务端并开始监听。 */
    public void start() {
        serviceDiscovery.start();

        IoTransport io = IoTransport.resolve(options.ioTransport());
        int workerThreads = resolveWorkerThreads(options.workerThreads());
        bossGroup = io.newGroup(1);
        workerGroup = io.newGroup(workerThreads);
        if (!dispatchOnEventLoop) {
            bizGroup = new DefaultEventExecutorGroup(options.bizThreads());
        }
        int inboundIdleSeconds = options.inboundIdleTimeoutSeconds();
        int requestIdleSeconds = options.requestIdleTimeoutSeconds();

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(io.serverChannelClass())
                    .option(ChannelOption.SO_BACKLOG, SERVER_SO_BACKLOG)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.RCVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(
                            RECV_BUF_MIN_BYTES, RECV_BUF_INITIAL_BYTES, RECV_BUF_MAX_BYTES))
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(
                            WRITE_WATER_MARK_LOW_BYTES, WRITE_WATER_MARK_HIGH_BYTES))
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            initChildPipeline(ch, inboundIdleSeconds);
                        }
                    });
            applyNativeServerOptions(bootstrap, io, options);

            serverChannel = bootstrap.bind(bindHost, port).sync().channel();
            startConfigSyncBus();
            warnIfAdminTokenBlank();
            log.info("Rover Gateway {} server listening on {}:{}, ioTransport={}, workerThreads={}, "
                            + "reusePort={}, tcpFastOpen={}, discovery={}, tlsEnabled={}, sslProvider={}, "
                            + "clientAuth={}, http2Enabled={}, adminEnabled={}, dispatchOnEventLoop={}, "
                            + "inboundIdleTimeoutSeconds={}, requestIdleTimeoutSeconds={}, managePrefix={}",
                    isTlsEnabled() ? "HTTPS" : "HTTP", bindHost, port, io.name().toLowerCase(),
                    workerThreads, options.reusePort(), options.tcpFastOpen(), runtime.getDiscoveryType(),
                    isTlsEnabled(), TlsContextFactory.activeSslProviderName(),
                    isTlsEnabled() ? sniCertRegistry.currentSettings().clientAuth() : "NONE",
                    isTlsEnabled() && sniCertRegistry.currentSettings().http2Enabled(),
                    adminEnabled, dispatchOnEventLoop, inboundIdleSeconds, requestIdleSeconds,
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
        stopConfigSyncBus();
        runtime.close();
    }

    @Override
    public void close() {
        shutdown();
    }

    private void startConfigSyncBus() {
        GlobalSyncSettings sync = options.syncSettings();
        if (sync == null || !sync.isEnabled()) {
            return;
        }
        RouteOverlayStore overlayStore = runtime.getRouteOverlayStore();
        ConfigSyncBus bus = sync.createBus(options.storage(), () -> {
            RouteOverlayStore.AppliedState state = overlayStore.loadOrNull();
            return state == null ? -1L : state.revision();
        });
        this.configSyncBus = bus;
        runtime.getRouteTable().attachConfigSyncBus(bus);
        bus.start();
        log.info("已启动并挂载多节点配置同步总线: mode={}, nodeId={}", sync.resolvedMode(), bus.nodeId());
    }

    private void stopConfigSyncBus() {
        ConfigSyncBus bus = this.configSyncBus;
        this.configSyncBus = null;
        if (bus == null) {
            return;
        }
        try {
            runtime.getRouteTable().detachConfigSyncBus();
        } catch (Exception ex) {
            log.warn("卸载配置同步总线失败", ex);
        }
        try {
            bus.close();
        } catch (Exception ex) {
            log.warn("关闭配置同步总线失败", ex);
        }
    }

    private void initChildPipeline(SocketChannel ch, int inboundIdleSeconds) {
        if (sniCertRegistry == null) {
            ch.pipeline().addLast("h2cDetector", new Http2CleartextDetector(
                    pipeline -> configureHttp1Pipeline(pipeline, inboundIdleSeconds),
                    this::configureHttp2StreamPipeline));
            return;
        }
        if (sniCertRegistry.currentSettings().sniCerts().isEmpty()) {
            SslContext defaultSslContext = sniCertRegistry.mapping().map(null);
            ch.pipeline().addLast("ssl", defaultSslContext.newHandler(ch.alloc()));
        } else {
            ch.pipeline().addLast("sni", sniCertRegistry.newSniHandler());
        }
        ch.pipeline().addLast("alpn", new GatewayAlpnHandler(
                pipeline -> configureHttp1Pipeline(pipeline, inboundIdleSeconds),
                this::configureHttp2StreamPipeline));
    }

    private void configureHttp1Pipeline(ChannelPipeline pipeline, int inboundIdleSeconds) {
        pipeline.addLast(new HttpServerCodec(
                        HTTP_MAX_INITIAL_LINE_LENGTH, HTTP_MAX_HEADER_SIZE, HTTP_MAX_CHUNK_SIZE))
                .addLast(new IdleStateHandler(inboundIdleSeconds, 0, 0, TimeUnit.SECONDS))
                .addLast("inboundIdleCloser", new InboundIdleCloser())
                .addLast(new HttpServerKeepAliveHandler());
        if (corsSettings.isEnabled()) {
            pipeline.addLast(new CorsHandler(corsSettings));
        }
        addBusinessHandler(pipeline);
    }

    private void configureHttp2StreamPipeline(Channel streamChannel) {
        ChannelPipeline pipeline = streamChannel.pipeline();
        if (corsSettings.isEnabled()) {
            pipeline.addLast(new CorsHandler(corsSettings));
        }
        addBusinessHandler(pipeline);
    }

    private void addBusinessHandler(ChannelPipeline pipeline) {
        // Handler 始终挂在原生 EventLoop，消灭 H2 短命流销毁管线锁与大包 body 跨线程队列；
        // EL=false 时由 Handler 仅将过滤器链/管理 API 入口投递到 bizGroup，完整保留阻塞隔离。
        pipeline.addLast(new GatewayHttpServerHandler(
                runtime, manageApi, maxContentLengthBytes, dispatchOnEventLoop ? null : bizGroup, sniCertRegistry));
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

    private static GatewayOptions mergeBuilderPluginOptions(GatewayOptions base, Builder builder) {
        if (builder.customPlugins.isEmpty() && builder.pluginConfigs == null) {
            return base;
        }
        GatewayOptions.Builder merged = base.toBuilder();
        if (builder.pluginConfigs != null) {
            merged.pluginConfigs(builder.pluginConfigs);
        }
        for (RoutePluginFactory factory : builder.customPlugins) {
            merged.registerPlugin(factory);
        }
        return merged.build();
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
        private TlsSettings tlsSettings;
        private HealthCheckSettings healthCheckSettings;
        private OtlpSettings otlpSettings;
        private Path routeOverlayPath;
        private final List<RoutePluginFactory> customPlugins = new ArrayList<>();
        private Map<String, Map<String, Map<String, Object>>> pluginConfigs;

        private Builder(int port) {
            this.port = port;
        }

        public Builder routes(List<RouteConfig> value) {
            this.routes = value == null ? List.of() : value;
            return this;
        }

        public Builder maxContentLengthBytes(int value) {
            this.maxContentLengthBytes = value;
            return this;
        }

        public Builder connectTimeoutMillis(int value) {
            this.connectTimeoutMillis = value;
            return this;
        }

        public Builder requestTimeoutMillis(int value) {
            this.requestTimeoutMillis = value;
            return this;
        }

        public Builder filterSettings(FilterSettings value) {
            this.filterSettings = value;
            return this;
        }

        public Builder discoverySettings(DiscoverySettings value) {
            this.discoverySettings = value;
            return this;
        }

        public Builder loadBalanceStrategy(String value) {
            this.loadBalanceStrategy = value;
            return this;
        }

        public Builder corsSettings(CorsSettings value) {
            this.corsSettings = value;
            return this;
        }

        public Builder bindHost(String value) {
            this.bindHost = value;
            return this;
        }

        public Builder adminToken(String value) {
            this.adminToken = value;
            return this;
        }

        public Builder adminEnabled(boolean value) {
            this.adminEnabled = value;
            return this;
        }

        public Builder metricsEnabled(boolean value) {
            this.metricsEnabled = value;
            return this;
        }

        public Builder metricsWindowSeconds(int value) {
            this.metricsWindowSeconds = value;
            return this;
        }

        public Builder traceEnabled(boolean value) {
            this.traceEnabled = value;
            return this;
        }

        public Builder traceSlowThresholdMillis(long value) {
            this.traceSlowThresholdMillis = value;
            return this;
        }

        public Builder traceSampleRate(double value) {
            this.traceSampleRate = value;
            return this;
        }

        public Builder dispatchOnEventLoop(boolean value) {
            this.dispatchOnEventLoop = value;
            return this;
        }

        public Builder options(GatewayOptions value) {
            this.options = value;
            return this;
        }

        /** 配置入站 TLS/SNI/HTTP2 与出站 HTTPS/WSS 信任策略（未设置或未启用时保持零开销明文 HTTP）。 */
        public Builder tls(TlsSettings value) {
            this.tlsSettings = value;
            return this;
        }

        /** 配置主动上游健康检查（TCP/HTTP 周期探活，默认关闭）。 */
        public Builder healthCheck(HealthCheckSettings value) {
            this.healthCheckSettings = value;
            return this;
        }

        /** 配置轻量异步 OTLP/HTTP JSON Trace 导出器（默认关闭）。 */
        public Builder otlp(OtlpSettings value) {
            this.otlpSettings = value;
            return this;
        }

        /** 自定义路由 overlay 与本地嵌入式状态库基础路径（嵌入式运行或集成测试用于隔离磁盘状态）。 */
        public Builder routeOverlayPath(Path value) {
            this.routeOverlayPath = value;
            return this;
        }

        /** 编程式注册自定义路由插件工厂（同名覆盖内置或 SPI 插件）。 */
        public Builder registerPlugin(RoutePluginFactory factory) {
            Checks.isNotNull(factory, () -> new IllegalArgumentException("插件工厂不能为空"));
            this.customPlugins.add(factory);
            return this;
        }

        /** 一行式注册自定义路由插件。 */
        public Builder registerPlugin(
                String name,
                int priority,
                Function<Map<String, Object>, RoutePlugin> creator) {
            return registerPlugin(RoutePluginFactory.of(name, priority, creator));
        }

        /** 设置可复用命名插件组合模板（供路由通过 pluginConfigId 引用）。 */
        public Builder pluginConfigs(Map<String, Map<String, Map<String, Object>>> value) {
            this.pluginConfigs = value == null ? Map.of() : value;
            return this;
        }

        public GatewayHttpServer build() {
            return new GatewayHttpServer(this);
        }
    }
}
