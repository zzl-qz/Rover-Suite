package com.rover.gateway.core.runtime;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.discovery.ServiceDiscoveryStatus;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.common.spi.plugin.ConfigurablePlugin;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewayConfigActionStore;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.GatewayFilterAssembler;
import com.rover.gateway.core.filter.UpstreamSelector;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.health.ActiveHealthChecker;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.health.InstanceHealthTracker;
import com.rover.gateway.core.loadbalance.LoadBalancerFactory;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.logging.AsyncAccessLogWriter;
import com.rover.gateway.core.metrics.MetricsRegistry;
import com.rover.gateway.core.metrics.MetricsSettings;
import com.rover.gateway.core.plugin.RoutePluginCompiler;
import com.rover.gateway.core.plugin.RoutePluginRegistry;
import com.rover.gateway.core.plugin.RoutePluginSnapshot;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.LongLivedRegistry;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteDiff;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteMatcher;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.trace.OtlpSettings;
import com.rover.gateway.core.trace.OtlpTraceExporter;
import com.rover.gateway.core.trace.TraceBuffer;
import com.rover.gateway.core.trace.TraceSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Gateway 运行时组件容器与门面：持有过滤器链、代理客户端、LB、指标/追踪与配置热更新入口；
 * 路由版本化变更委托给 {@link RouteTableManager}，长连接排空与发现对账委托给 {@link StreamLifecycleCoordinator}。
 */
@Slf4j
@Getter
public class GatewayRuntime {

    /** 最近若干次已应用快照的条数上限（转发自 {@link RouteTableManager#MAX_APPLIED_HISTORY}）。 */
    public static final int MAX_APPLIED_HISTORY = RouteTableManager.MAX_APPLIED_HISTORY;

    private final int port;
    private final String adminToken;
    private final GatewayOptions options;
    private final DiscoverySettings discoverySettings;
    private final DiscoveryType discoveryType;
    private final FilterSettings filterSettings;
    private final int connectTimeoutMillis;
    private final HttpProxyClient proxyClient;
    private final MetricsRegistry metricsRegistry = new MetricsRegistry(new MetricsSettings());
    private final TraceBuffer traceBuffer = new TraceBuffer();
    private final TraceSettings traceSettings = new TraceSettings();
    private final OtlpSettings otlpSettings;
    private final OtlpTraceExporter otlpExporter;
    private final AsyncAccessLogWriter accessLogWriter;
    private final ServiceDiscovery serviceDiscovery;
    private final GatewayFilterAssembler assembler = new GatewayFilterAssembler();
    private final InstanceCircuitBreaker circuitBreaker;
    private final HealthCheckSettings healthCheckSettings;
    private final InstanceHealthTracker healthTracker;
    private final ActiveHealthChecker activeHealthChecker;
    private final GatewayRuntimeConfigManager configManager;
    private final GatewayConfigActionStore configActionStore;
    private final RouteOverlayStore routeOverlayStore;
    private final RouteInstanceIsolationStore instanceIsolationStore;
    private final RoutePluginRegistry pluginRegistry;
    private final RoutePluginCompiler pluginCompiler;
    private final RouteTableManager routeTable;
    private final StreamLifecycleCoordinator streamCoordinator;

    /** 优雅停机摘流标志：置 false 后 /readyz 立即返回 503，供 K8s/LB 先摘除端点。 */
    private final AtomicBoolean acceptingTraffic = new AtomicBoolean(true);
    /** 运行时关闭终态标志：置 true 后 /healthz 与 /readyz 均不再就绪。 */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 当前过滤器链快照，热更新时原子替换。 */
    private final AtomicReference<List<Filter>> filters = new AtomicReference<>(List.of());
    /** 当前路由级插件编译快照，路由或模板热更新时原子替换。 */
    private final AtomicReference<RoutePluginSnapshot> pluginSnapshotRef =
            new AtomicReference<>(RoutePluginSnapshot.empty());
    private final AtomicReference<LoadBalancer> loadBalancer = new AtomicReference<>();
    private final AtomicReference<String> loadBalanceStrategy = new AtomicReference<>(LoadBalancer.ROUND_ROBIN);

    /** 在途请求准入闸门（有界并发）：缓存行隔离的分片许可桶，消除全局 AQS state CAS 乒乓且保证精确上限。 */
    private final int processingPermits;
    private final StripedPermitGate processingGate;

    public GatewayRuntime(int port, List<RouteConfig> routes, int connectTimeoutMillis, int requestTimeoutMillis,
            FilterSettings filterSettings, DiscoverySettings discoverySettings, ServiceDiscovery serviceDiscovery,
            GatewayRuntimeConfigManager configManager, String adminToken) {
        this(port, routes, connectTimeoutMillis, requestTimeoutMillis, filterSettings, discoverySettings,
                serviceDiscovery, configManager, adminToken, new RouteOverlayStore());
    }

    public GatewayRuntime(int port, List<RouteConfig> routes, int connectTimeoutMillis, int requestTimeoutMillis,
            FilterSettings filterSettings, DiscoverySettings discoverySettings, ServiceDiscovery serviceDiscovery,
            GatewayRuntimeConfigManager configManager, String adminToken, RouteOverlayStore routeOverlayStore) {
        this(port, routes, connectTimeoutMillis, requestTimeoutMillis, filterSettings, discoverySettings,
                serviceDiscovery, configManager, adminToken, routeOverlayStore, GatewayOptions.fromSystemProperties());
    }

    public GatewayRuntime(int port, List<RouteConfig> routes, int connectTimeoutMillis, int requestTimeoutMillis,
            FilterSettings filterSettings, DiscoverySettings discoverySettings, ServiceDiscovery serviceDiscovery,
            GatewayRuntimeConfigManager configManager, String adminToken, RouteOverlayStore routeOverlayStore,
            GatewayOptions options) {
        this(port, routes, connectTimeoutMillis, requestTimeoutMillis, filterSettings, discoverySettings,
                serviceDiscovery, configManager, adminToken, routeOverlayStore, options,
                HealthCheckSettings.defaults(), OtlpSettings.defaults());
    }

    public GatewayRuntime(int port, List<RouteConfig> routes, int connectTimeoutMillis, int requestTimeoutMillis,
            FilterSettings filterSettings, DiscoverySettings discoverySettings, ServiceDiscovery serviceDiscovery,
            GatewayRuntimeConfigManager configManager, String adminToken, RouteOverlayStore routeOverlayStore,
            GatewayOptions options, HealthCheckSettings healthCheckSettings) {
        this(port, routes, connectTimeoutMillis, requestTimeoutMillis, filterSettings, discoverySettings,
                serviceDiscovery, configManager, adminToken, routeOverlayStore, options,
                healthCheckSettings, OtlpSettings.defaults());
    }

    public GatewayRuntime(int port, List<RouteConfig> routes, int connectTimeoutMillis, int requestTimeoutMillis,
            FilterSettings filterSettings, DiscoverySettings discoverySettings, ServiceDiscovery serviceDiscovery,
            GatewayRuntimeConfigManager configManager, String adminToken, RouteOverlayStore routeOverlayStore,
            GatewayOptions options, HealthCheckSettings healthCheckSettings, OtlpSettings otlpSettings) {
        this.options = options == null ? GatewayOptions.fromSystemProperties() : options;
        this.processingPermits = this.options.maxInflight();
        this.processingGate = new StripedPermitGate(this.processingPermits);
        this.port = port;
        this.adminToken = adminToken;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.discoverySettings = discoverySettings == null ? new DiscoverySettings() : discoverySettings;
        this.discoveryType = this.discoverySettings.getType();
        this.filterSettings = filterSettings == null ? new FilterSettings() : filterSettings;
        this.circuitBreaker = new InstanceCircuitBreaker(this.filterSettings.getCircuitBreaker());
        this.healthCheckSettings = healthCheckSettings == null ? HealthCheckSettings.defaults() : healthCheckSettings;
        this.healthTracker = new InstanceHealthTracker(this.healthCheckSettings);
        this.otlpSettings = otlpSettings == null ? OtlpSettings.defaults() : otlpSettings;
        this.serviceDiscovery = serviceDiscovery;
        this.configManager = configManager;
        this.routeOverlayStore = routeOverlayStore;
        this.configActionStore = new GatewayConfigActionStore(
                routeOverlayStore.getPath(), configManager, this.options.storage());
        try {
            this.instanceIsolationStore = new RouteInstanceIsolationStore(
                    routeOverlayStore.getPath(), this.options.storage());
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Gateway 实例隔离持久存储不可用，拒绝启动以避免忽略已隔离实例", ex);
        }

        // 先用延迟引用把长连接有效性检查绑定给 proxyClient，再初始化 routeTable 与 streamCoordinator。
        AtomicReference<StreamLifecycleCoordinator> coordinatorRef = new AtomicReference<>();
        this.proxyClient = new HttpProxyClient(
                connectTimeoutMillis, requestTimeoutMillis,
                entry -> coordinatorRef.get() == null || coordinatorRef.get().isRouteCurrent(entry),
                this.options);

        String pluginDir = this.filterSettings.getPluginDir();
        this.loadBalancer.set(LoadBalancerFactory.create(LoadBalancer.ROUND_ROBIN, pluginDir));
        this.loadBalanceStrategy.set(LoadBalancer.ROUND_ROBIN);

        this.pluginRegistry = new RoutePluginRegistry(pluginDir);
        for (RoutePluginFactory customPlugin : this.options.customPlugins()) {
            this.pluginRegistry.register(customPlugin);
        }
        this.pluginCompiler = new RoutePluginCompiler(this.pluginRegistry);

        RouteValidator routeValidator = new RouteValidator(this.discoveryType, this.options.proxyOutbound());
        this.routeTable = new RouteTableManager(
                routes, routeOverlayStore, instanceIsolationStore, routeValidator, this::prepareRoutePublish);
        try {
            RoutePluginSnapshot initialSnapshot = this.pluginCompiler.compile(
                    routeTable.getRouteMatcher().listRoutes(), this.options.pluginConfigs());
            this.pluginSnapshotRef.set(initialSnapshot);
        } catch (RuntimeException ex) {
            closeResourcesQuietly();
            throw ex;
        }
        this.streamCoordinator = new StreamLifecycleCoordinator(
                proxyClient,
                routeTable::getRouteMatcher,
                instanceIsolationStore,
                discoveryType,
                serviceDiscovery,
                this.options.streamDrainJitterMillis(),
                this.options.streamReconcileIntervalMillis());
        coordinatorRef.set(this.streamCoordinator);

        wireMetricsSuppliers();
        StaticUpstreamCluster.rebuild(routeTable.getRouteMatcher().listRoutes());
        this.activeHealthChecker = new ActiveHealthChecker(
                this.healthCheckSettings, this.healthTracker, this::collectAllUpstreamInstances);
        try {
            this.otlpExporter = this.otlpSettings.enabled() ? new OtlpTraceExporter(this.otlpSettings) : null;
            GlobalAccessLogSettings accessLog = this.options.accessLogSettings();
            this.accessLogWriter = (accessLog != null && accessLog.isEnabled())
                    ? new AsyncAccessLogWriter(accessLog.toCoreSettings())
                    : null;
        } catch (RuntimeException ex) {
            closeResourcesQuietly();
            throw ex;
        }
        rebuildFilters();
        this.streamCoordinator.start();
        if (this.healthCheckSettings.enabled()) {
            this.activeHealthChecker.start();
        }
    }

    private void wireMetricsSuppliers() {
        metricsRegistry.setUpstreamInFlightSupplier(proxyClient::getInFlightCount);
        metricsRegistry.setStreamSuppliers(proxyClient::getActiveSseCount, proxyClient::getActiveWebSocketCount);
        metricsRegistry.setStreamRejectSuppliers(
                proxyClient::getStreamRejectedByIpLimit,
                proxyClient::getStreamRejectedByRate,
                proxyClient::getStreamTrackedIps);
        metricsRegistry.setDiscoveryStatusSupplier(() -> serviceDiscovery instanceof ServiceDiscoveryStatus status
                ? status.status() : Map.of("supported", false));
        metricsRegistry.setRouteTargetsSupplier(routeTable::declaredTargetsOf);
    }

    // ------------------------------------------------------------------ 在途准入与快照读取

    public RouteMatcher getRouteMatcher() {
        return routeTable.getRouteMatcher();
    }

    public int getRevision() {
        return routeTable.getRevision();
    }

    public String getAppliedOperationId() {
        return routeTable.getAppliedOperationId();
    }

    public boolean tryAcquireProcessingPermit() {
        return processingGate.tryAcquire();
    }

    public void releaseProcessingPermit() {
        processingGate.release();
    }

    public int maxInflight() {
        return processingPermits;
    }

    public int inflightUsed() {
        return processingGate.used();
    }

    public List<Filter> currentFilters() {
        return filters.get();
    }

    public RoutePluginSnapshot currentPluginSnapshot() {
        return pluginSnapshotRef.get();
    }

    // ------------------------------------------------------------------ Kubernetes 探针与优雅摘流

    /** Liveness 探针口径：只要运行时未进入终态关闭即存活（drain 期间仍返回 true，避免被 kubelet 重启）。 */
    public boolean isLive() {
        return !closed.get();
    }

    /** Readiness 探针口径：仅在接收流量且未关闭时就绪；调用 {@link #beginDrain()} 后立刻返回 false。 */
    public boolean isReady() {
        return acceptingTraffic.get() && !closed.get();
    }

    /** 立即进入优雅摘流态，使 {@code /readyz} 立刻返回 503，供 K8s/LB 摘除端点后再关闭连接。 */
    public void beginDrain() {
        if (acceptingTraffic.compareAndSet(true, false)) {
            log.info("Gateway 已进入优雅摘流态 (drain)，/readyz 将立即返回 503");
        }
    }

    // ------------------------------------------------------------------ 路由版本化变更（委托 RouteTableManager）

    public enum OperationStatus {
        APPLIED, CONFLICT, REJECTED, FAILED, EXPIRED, UNKNOWN
    }

    public record OperationRecord(String operationId, OperationStatus status, int revision, String message,
                                  long atMillis, String requestHash, long expiresAtMillis) {
    }

    public record RouteChangeResult(String status, int revision, String operationId, String message,
                                    List<RouteConfig> routes) {
    }

    public void initializeManagedState() {
        routeTable.initializeManagedState();
    }

    public void withRouteMutationLock(Runnable operation) {
        routeTable.withMutationLock(operation);
    }

    public OperationRecord operationOf(String operationId) {
        return routeTable.operationOf(operationId);
    }

    public void restoreRoutesRevision(int restoredRevision, String operationId) {
        routeTable.restoreRevision(restoredRevision, operationId);
    }

    public List<RouteDiff.Change> previewRoutes(List<RouteConfig> candidate) {
        return routeTable.previewRoutes(candidate);
    }

    public RouteChangeResult applyRoutes(int expectedRevision, String operationId, List<RouteConfig> routes) {
        return routeTable.applyRoutes(expectedRevision, operationId, routes);
    }

    public RouteChangeResult rollback(int expectedRevision, String operationId, int toRevision) {
        return routeTable.rollback(expectedRevision, operationId, toRevision);
    }

    public RouteChangeResult addOrReplaceRoute(int expectedRevision, String operationId, RouteConfig route) {
        return routeTable.addOrReplaceRoute(expectedRevision, operationId, route);
    }

    public RouteChangeResult removeRoute(int expectedRevision, String operationId, String idOrPrefix) {
        return routeTable.removeRoute(expectedRevision, operationId, idOrPrefix);
    }

    public RouteChangeResult adjustTargetWeight(int expectedRevision, String operationId,
                                                String routeKey, String serviceName, String group, int weight) {
        return routeTable.adjustTargetWeight(expectedRevision, operationId, routeKey, serviceName, group, weight, "", 0);
    }

    public RouteChangeResult adjustTargetWeight(int expectedRevision, String operationId,
                                                String routeKey, String serviceName, String group, int weight,
                                                String expectedResourceUid, long expectedGeneration) {
        return routeTable.adjustTargetWeight(expectedRevision, operationId, routeKey, serviceName, group, weight,
                expectedResourceUid, expectedGeneration);
    }

    /** 原子热更新单条路由的插件编排配置（走同一乐观锁、幂等回执、预编译校验与历史回滚协议）。 */
    public RouteChangeResult updateRoutePlugins(
            int expectedRevision,
            String operationId,
            String routeKey,
            String pluginConfigId,
            Map<String, Map<String, Object>> plugins) {
        return routeTable.updateRoutePlugins(expectedRevision, operationId, routeKey, pluginConfigId, plugins);
    }

    /** 原子热更新可复用命名插件组合模板；任一路由与新模板编译失败则抛异常且不触碰在线快照。 */
    public void applyPluginConfigs(Map<String, Map<String, Map<String, Object>>> pluginConfigs) {
        routeTable.withMutationLock(() -> {
            List<RouteConfig> currentRoutes = routeTable.getRouteMatcher().listRoutes();
            RoutePluginSnapshot nextSnapshot = pluginCompiler.compile(currentRoutes, pluginConfigs);
            RoutePluginSnapshot previous = pluginSnapshotRef.getAndSet(nextSnapshot);
            if (previous != null && previous != nextSnapshot) {
                previous.closeAll();
            }
            log.info("可复用插件组合模板已热更新: templateCount={}, routeCount={}",
                    nextSnapshot.pluginConfigs().size(), currentRoutes.size());
        });
    }

    /** 路由落盘前预编译插件快照并组装新过滤器链；落盘成功后原子切换并释放旧快照，落盘失败则释放候选快照。 */
    private RouteTableManager.PreparedPublish prepareRoutePublish(
            RouteMatcher nextMatcher, List<RouteConfig> normalized) {
        RoutePluginSnapshot nextSnapshot = pluginCompiler.compile(
                normalized, pluginSnapshotRef.get().pluginConfigs());
        List<Filter> nextFilters;
        try {
            nextFilters = assembleFilters(nextMatcher);
        } catch (RuntimeException | Error ex) {
            nextSnapshot.closeAll();
            throw ex;
        }
        return new RouteTableManager.PreparedPublish() {
            @Override
            public void commit() {
                RoutePluginSnapshot previous = pluginSnapshotRef.getAndSet(nextSnapshot);
                StaticUpstreamCluster.rebuild(normalized);
                configManager.replacePluginConfigs(configurablePlugins(nextFilters));
                filters.set(nextFilters);
                drainStreams("路由已变更", entry -> !streamCoordinator.isRouteCurrent(entry));
                watchServices(normalized);
                if (previous != null && previous != nextSnapshot) {
                    previous.closeAll();
                }
            }

            @Override
            public void abort() {
                nextSnapshot.closeAll();
            }
        };
    }

    // ------------------------------------------------------------------ 运行时配置热更新

    public void applyFilterEnabled(boolean enabled) {
        filterSettings.setEnabled(enabled);
        rebuildFilters();
    }

    public void applyRateLimitEnabled(boolean enabled) {
        updateRateLimit(() -> filterSettings.getRateLimit().setEnabled(enabled));
    }

    public void applyRateLimitAlgorithm(String algorithm) {
        updateRateLimit(() -> filterSettings.getRateLimit().setAlgorithm(algorithm));
    }

    public void applyRateLimitKey(String key) {
        updateRateLimit(() -> filterSettings.getRateLimit().setKey(key));
    }

    public void applyRateLimitPermitsPerSecond(long permitsPerSecond) {
        updateRateLimit(() -> filterSettings.getRateLimit().setPermitsPerSecond(permitsPerSecond));
    }

    public void applyRateLimitBurst(long burst) {
        updateRateLimit(() -> filterSettings.getRateLimit().setBurst(burst));
    }

    public void applyRateLimitLimit(long limit) {
        updateRateLimit(() -> filterSettings.getRateLimit().setLimit(limit));
    }

    public void applyRateLimitWindowSeconds(int windowSeconds) {
        updateRateLimit(() -> filterSettings.getRateLimit().setWindowSeconds(windowSeconds));
    }

    public void applyCircuitBreakerEnabled(boolean enabled) {
        filterSettings.getCircuitBreaker().setEnabled(enabled);
        rebuildFilters();
        logCircuitBreaker("开关");
    }

    public void applyCircuitBreakerFailureThreshold(int failureThreshold) {
        filterSettings.getCircuitBreaker().setFailureThreshold(failureThreshold);
        logCircuitBreaker("连续失败阈值");
    }

    public void applyCircuitBreakerOpenSeconds(int openSeconds) {
        filterSettings.getCircuitBreaker().setOpenSeconds(openSeconds);
        logCircuitBreaker("打开秒数");
    }

    public void applyCircuitBreakerRecovery(String recovery) {
        filterSettings.getCircuitBreaker().setRecovery(recovery);
        logCircuitBreaker("恢复策略");
    }

    public void applyRetryEnabled(boolean enabled) {
        filterSettings.getRetry().setEnabled(enabled);
        log.info("内置换台重试已热更新: enabled={}", enabled);
    }

    public void applyRequestTimeoutMillis(long timeoutMillis) {
        proxyClient.setRequestTimeoutMillis(timeoutMillis);
    }

    public void applyMetricsEnabled(boolean enabled) {
        metricsRegistry.getSettings().setEnabled(enabled);
        log.info("指标采集开关已切换: enabled={}", enabled);
    }

    public void applyMetricsWindowSeconds(int windowSeconds) {
        Checks.isPositive(windowSeconds, () -> new IllegalArgumentException("metrics.windowSeconds 必须大于 0"));
        metricsRegistry.getSettings().setWindowSeconds(windowSeconds);
        log.info("指标窗口时长已切换: windowSeconds={}", windowSeconds);
    }

    public void applyTraceEnabled(boolean enabled) {
        traceSettings.setEnabled(enabled);
        log.info("链路时间线开关已切换: enabled={}", enabled);
    }

    public void applyTraceSlowThresholdMillis(long thresholdMillis) {
        Checks.isTrue(thresholdMillis > 0, () -> new IllegalArgumentException("trace.slowThresholdMillis 必须大于 0"));
        traceSettings.setSlowThresholdMillis(thresholdMillis);
        log.info("链路时间线慢请求阈值已切换: slowThresholdMillis={}", thresholdMillis);
    }

    public void applyTraceSampleRate(double sampleRate) {
        Checks.isTrue(sampleRate >= 0 && sampleRate <= 1,
                () -> new IllegalArgumentException("trace.sampleRate 必须在 0~1 之间"));
        traceSettings.setSampleRate(sampleRate);
        log.info("链路时间线采样率已切换: sampleRate={}", sampleRate);
    }

    public void applyLoadBalanceStrategy(String strategy) {
        String normalized = strategy == null || strategy.isBlank() ? LoadBalancer.ROUND_ROBIN : strategy.trim();
        LoadBalancer next = LoadBalancerFactory.create(normalized, filterSettings.getPluginDir());
        loadBalanceStrategy.set(next.name() == null ? normalized : next.name());
        loadBalancer.set(next);
        rebuildFilters();
        log.info("负载均衡策略已切换: {}", loadBalanceStrategy.get());
    }

    // ------------------------------------------------------------------ 长连接排空（委托 StreamLifecycleCoordinator）

    public void drainLongLivedConnections(long timeoutMillis) {
        beginDrain();
        streamCoordinator.drainAll(timeoutMillis);
    }

    public int drainStreams(String reason, Predicate<LongLivedRegistry.Entry> filter) {
        return streamCoordinator.drain(reason, filter);
    }

    public List<LongLivedRegistry.Entry> streamEntries() {
        return streamCoordinator.entries();
    }

    public int drainStreamsOfIsolatedInstance(String routeUid, long generation, String host, int port) {
        return streamCoordinator.drainIsolatedInstance(routeUid, generation, host, port);
    }

    /** 释放运行时持有的定时任务、健康检查器、插件资源、持久存储连接池和出站连接池。 */
    public void close() {
        beginDrain();
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeResources(true);
    }

    private void closeResourcesQuietly() {
        beginDrain();
        closed.set(true);
        closeResources(false);
    }

    private void closeResources(boolean stopRuntimeServices) {
        if (activeHealthChecker != null) {
            activeHealthChecker.close();
        }
        if (otlpExporter != null) {
            otlpExporter.close();
        }
        if (stopRuntimeServices) {
            streamCoordinator.stop();
        }
        RoutePluginSnapshot activePlugins = pluginSnapshotRef.getAndSet(RoutePluginSnapshot.empty());
        if (activePlugins != null) {
            activePlugins.closeAll();
        }
        pluginRegistry.close();
        assembler.close();
        if (stopRuntimeServices) {
            LoadBalancerFactory.shutdown();
        }
        proxyClient.close();
        if (accessLogWriter != null) {
            accessLogWriter.close();
        }
        routeOverlayStore.operations().close();
        instanceIsolationStore.close();
        configActionStore.close();
    }

    // ------------------------------------------------------------------ 内部辅助

    private synchronized void updateRateLimit(Runnable update) {
        update.run();
        rebuildFilters();
        RateLimitSettings settings = filterSettings.getRateLimit();
        log.info("内置限流已热更新: enabled={}, algorithm={}, key={}",
                settings.isEnabled(), settings.getAlgorithm(), settings.getKey());
    }

    private void logCircuitBreaker(String changed) {
        CircuitBreakerSettings settings = filterSettings.getCircuitBreaker();
        log.info("内置熔断已热更新({}): enabled={}, failureThreshold={}, openSeconds={}, recovery={}",
                changed, settings.isEnabled(), settings.getFailureThreshold(),
                settings.getOpenSeconds(), settings.getRecovery());
    }

    private List<Filter> assembleFilters(RouteMatcher matcher) {
        return UpstreamSelector.withHealthTracker(healthTracker, () -> assembler.assemble(
                filterSettings,
                new GatewayFilterAssembler.Dependencies(
                        matcher,
                        proxyClient,
                        discoveryType,
                        serviceDiscovery,
                        loadBalancer.get(),
                        metricsRegistry,
                        filterSettings.getCircuitBreaker().isEnabled() ? circuitBreaker : null,
                        instanceIsolationStore,
                        pluginSnapshotRef::get,
                        accessLogWriter)));
    }

    /** 收集当前所有静态与服务发现路由下的上游实例，供主动健康检查器去重探测。 */
    private List<ServiceInstance> collectAllUpstreamInstances() {
        List<RouteConfig> routes = routeTable.getRouteMatcher().listRoutes();
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }
        List<ServiceInstance> collected = new ArrayList<>();
        for (RouteConfig route : routes) {
            if (route == null) {
                continue;
            }
            if (discoveryType.usesServiceDiscovery() && serviceDiscovery != null
                    && route.getTargets() != null && !route.getTargets().isEmpty()) {
                for (RouteTarget target : route.getTargets()) {
                    List<ServiceInstance> discovered =
                            serviceDiscovery.getInstances(target.serviceName(), target.group());
                    if (discovered != null) {
                        collected.addAll(discovered);
                    }
                }
            } else {
                List<ServiceInstance> staticInstances = StaticUpstreamCluster.instancesOf(route);
                if (staticInstances != null) {
                    collected.addAll(staticInstances);
                }
            }
        }
        return collected;
    }

    private void rebuildFilters() {
        List<Filter> assembled = assembleFilters(routeTable.getRouteMatcher());
        configManager.replacePluginConfigs(configurablePlugins(assembled));
        filters.set(assembled);
    }

    private List<ConfigurablePlugin> configurablePlugins(List<Filter> assembled) {
        List<ConfigurablePlugin> plugins = new ArrayList<>();
        for (Filter filter : assembled) {
            if (filter instanceof ConfigurablePlugin configurable) {
                plugins.add(configurable);
            }
        }
        LoadBalancer current = loadBalancer.get();
        if (current instanceof ConfigurablePlugin configurable) {
            plugins.add(configurable);
        }
        return plugins;
    }

    private void watchServices(List<RouteConfig> routes) {
        if (!discoveryType.usesServiceDiscovery() || serviceDiscovery == null) {
            return;
        }
        for (RouteConfig route : routes) {
            if (route.getTargets() == null) {
                continue;
            }
            for (RouteTarget target : route.getTargets()) {
                serviceDiscovery.ensureWatch(target.serviceName(), target.group());
            }
        }
    }

    /** 缓存行隔离（128B 步长）的分片并发闸门：本地分片优先 CAS，耗尽跨分片窃取，总和恒等于 maxPermits - inflight。 */
    static final class StripedPermitGate {
        private static final int CACHE_LINE_LONGS = 16;
        private static final int MAX_SHARDS = 8;
        private static final int MIN_PERMITS_PER_SHARD = 4;

        private final int maxPermits;
        private final int shardCount;
        private final int shardMask;
        private final int shardCap;
        private final AtomicLongArray shards;

        StripedPermitGate(int maxPermits) {
            this.maxPermits = Math.max(0, maxPermits);
            int targetShards = Math.min(MAX_SHARDS, Math.max(1, Runtime.getRuntime().availableProcessors() * 2));
            int bounded = this.maxPermits < MIN_PERMITS_PER_SHARD * 2
                    ? 1 : Integer.highestOneBit(Math.min(targetShards, this.maxPermits / MIN_PERMITS_PER_SHARD));
            this.shardCount = Math.max(1, bounded);
            this.shardMask = this.shardCount - 1;
            this.shardCap = Math.max(2, (this.maxPermits / this.shardCount) * 2);
            this.shards = new AtomicLongArray(this.shardCount * CACHE_LINE_LONGS);
            int base = this.maxPermits / this.shardCount;
            int rem = this.maxPermits % this.shardCount;
            for (int i = 0; i < this.shardCount; i++) {
                this.shards.set(i * CACHE_LINE_LONGS, base + (i < rem ? 1 : 0));
            }
        }

        boolean tryAcquire() {
            int home = (int) (Thread.currentThread().getId() & shardMask);
            for (int i = 0; i < shardCount; i++) {
                int slot = ((home + i) & shardMask) * CACHE_LINE_LONGS;
                for (long avail = shards.get(slot); avail > 0L; avail = shards.get(slot)) {
                    if (shards.compareAndSet(slot, avail, avail - 1L)) {
                        return true;
                    }
                }
            }
            return false;
        }

        void release() {
            int home = (int) (Thread.currentThread().getId() & shardMask);
            int homeSlot = home * CACHE_LINE_LONGS;
            if (shardCount == 1 || shards.get(homeSlot) < shardCap) {
                shards.getAndIncrement(homeSlot);
                return;
            }
            for (int i = 1; i < shardCount; i++) {
                int slot = ((home + i) & shardMask) * CACHE_LINE_LONGS;
                if (shards.get(slot) < shardCap) {
                    shards.getAndIncrement(slot);
                    return;
                }
            }
            shards.getAndIncrement(homeSlot);
        }

        int used() {
            long available = 0L;
            for (int i = 0; i < shardCount; i++) {
                available += shards.get(i * CACHE_LINE_LONGS);
            }
            return (int) Math.max(0L, maxPermits - available);
        }
    }
}
