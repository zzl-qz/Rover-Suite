package com.rover.gateway.bootstrap.config;

import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.util.Checks;
import com.rover.common.util.HostPort;
import com.rover.gateway.bootstrap.config.GatewayConfig.FilterProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.GatewayProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NameserverProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NacosProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.CircuitBreakerProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.HealthCheckProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.OtlpProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RateLimitProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteConditionProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteTargetProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.TlsProperties;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.route.RouteCondition;
import com.rover.gateway.core.route.RoutePathPattern;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.sync.ConfigSyncSettings;
import com.rover.gateway.core.tls.TlsSettings;
import java.util.regex.Pattern;

import java.math.BigInteger;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gateway YAML 校验：端口、超时、过滤/限流、插件组合、发现地址、路由前缀与上游。
 * GatewayConfig 仍暴露 validate()，逻辑集中在这里。
 */
final class GatewayConfigValidator {

    private static final String NAMESERVER_ADDRESS_CONFIG = "discovery.nameserver.address";
    private static final int MAX_WORKER_THREADS = 256;
    private static final int MAX_TCP_FAST_OPEN = 65_535;
    private static final BigInteger MIN_INT_VALUE = BigInteger.valueOf(Integer.MIN_VALUE);
    private static final BigInteger MAX_INT_VALUE = BigInteger.valueOf(Integer.MAX_VALUE);
    private static final Pattern PG_CHANNEL_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");

    private GatewayConfigValidator() {
    }

    static void validate(GatewayConfig config) {
        GatewayProperties gateway = config.gatewayProperties();
        validatePort(gateway.getPort());
        validatePositive("server.maxContentLengthBytes", config.getMaxContentLengthBytesOrDefault());
        validateNotNegative("proxy.connectTimeoutMillis", gateway.getProxy().getConnectTimeoutMillis());
        validateNotNegative("proxy.requestTimeoutMillis", gateway.getProxy().getRequestTimeoutMillis());
        validateNotNegative("proxy.maxConnectionsPerEventLoop", gateway.getProxy().getMaxConnectionsPerEventLoop());
        validateNotNegative("proxy.maxPendingAcquires", gateway.getProxy().getMaxPendingAcquires());
        validateWorkerThreads(gateway.getServer().getWorkerThreads());
        validateTcpFastOpen(gateway.getServer().getTcpFastOpen());
        validateNotNegative("server.maxInflight", gateway.getServer().getMaxInflight());
        validateNotNegative("server.idleTimeoutSeconds", gateway.getServer().getIdleTimeoutSeconds());
        validateNotNegative("server.maxWebSocketConnections", gateway.getServer().getMaxWebSocketConnections());
        validateNotNegative("server.maxSseConnections", gateway.getServer().getMaxSseConnections());
        validateNotNegative("proxy.webSocketMaxFramePayloadBytes",
                gateway.getProxy().getWebSocketMaxFramePayloadBytes());
        validateNotNegative("server.maxStreamsPerIp", gateway.getServer().getMaxStreamsPerIp());
        validateNotNegative("server.streamConnectRatePerSecond", gateway.getServer().getStreamConnectRatePerSecond());
        validateNotNegative("server.streamConnectBurst", gateway.getServer().getStreamConnectBurst());
        validateNotNegative("proxy.streamRetryAfterSeconds", gateway.getProxy().getStreamRetryAfterSeconds());
        try {
            com.rover.gateway.core.proxy.HttpProxyClient.validateTrustedProxies(
                    gateway.getServer().getTrustedProxies());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("server.trustedProxies: " + invalid.getMessage(), invalid);
        }
        validateNotNegative("server.requestIdleTimeoutSeconds", gateway.getServer().getRequestIdleTimeoutSeconds());
        validateNotNegative("proxy.idleTimeoutSeconds", gateway.getProxy().getIdleTimeoutSeconds());
        validateNotNegative("proxy.streamIdleTimeoutSeconds", gateway.getProxy().getStreamIdleTimeoutSeconds());
        validatePositive("proxy.connectTimeoutMillis", config.getConnectTimeoutMillisOrDefault());
        validatePositive("proxy.requestTimeoutMillis", config.getRequestTimeoutMillisOrDefault());
        validateProxyOutbound(config.getProxyOutboundOrDefault());
        validateIoTransport(config.getIoTransportOrDefault());
        validateFilterSettings(gateway.getFilters());
        validateRateLimit(gateway.getRateLimit());
        validateCircuitBreaker(gateway.getCircuitBreaker());
        validateObservability(config);
        validateTls(config, gateway.getTls());
        validateHealthCheck(gateway.getHealthCheck());
        validateOtlp(gateway.getOtlp());
        validateStorage(config);
        validateAccessLog(config);
        validateSync(config);
        Set<String> validPluginConfigIds = validatePluginConfigs(gateway.getPluginConfigs());

        DiscoveryType discoveryType = config.getDiscoveryType();
        if (discoveryType == DiscoveryType.NAMESERVER) {
            validateNameserverAddress(gateway.getDiscovery().getNameserver());
        } else if (discoveryType == DiscoveryType.NACOS) {
            validateNacos(gateway.getDiscovery().getNacos());
        }

        List<RouteProperties> routes = gateway.getRoutes();
        if (routes == null || routes.isEmpty()) {
            return;
        }

        Set<String> businessPrefixes = new HashSet<>();
        for (RouteProperties route : routes) {
            validateRoute(config, route, businessPrefixes, validPluginConfigIds, discoveryType);
        }
    }

    private static void validatePort(int port) {
        if (port <= 0 || port > 65535) {
            throw new IllegalStateException("Gateway 端口配置非法：" + port);
        }
    }

    private static void validateWorkerThreads(int workerThreads) {
        Checks.isTrue(workerThreads >= 0 && workerThreads <= MAX_WORKER_THREADS,
                () -> new IllegalStateException(
                        "Gateway 配置 server.workerThreads 必须在 0~" + MAX_WORKER_THREADS
                                + " 之间：" + workerThreads));
    }

    private static void validateTcpFastOpen(int tcpFastOpen) {
        Checks.isTrue(tcpFastOpen >= 0 && tcpFastOpen <= MAX_TCP_FAST_OPEN,
                () -> new IllegalStateException(
                        "Gateway 配置 server.tcpFastOpen 必须在 0~" + MAX_TCP_FAST_OPEN
                                + " 之间：" + tcpFastOpen));
    }

    private static void validateStorage(GatewayConfig config) {
        GatewayConfig.StorageProperties storage = config.gatewayProperties().getStorage();
        if (storage == null) {
            return;
        }
        validateNotNegative("storage.maxPoolSize", storage.getMaxPoolSize());
        try {
            config.toStorageConfig();
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("storage 配置非法：" + ex.getMessage(), ex);
        }
    }

    private static void validateProxyOutbound(String outbound) {
        String normalized = outbound.trim().toLowerCase(Locale.ROOT);
        if (!"netty".equals(normalized) && !"jdk".equals(normalized)) {
            throw new IllegalArgumentException("proxy.outbound 仅支持 netty/jdk");
        }
    }

    private static void validateIoTransport(String ioTransport) {
        String normalized = ioTransport.trim().toLowerCase(Locale.ROOT);
        if (!"auto".equals(normalized) && !"nio".equals(normalized)
                && !"epoll".equals(normalized) && !"kqueue".equals(normalized)) {
            throw new IllegalArgumentException("server.ioTransport 仅支持 auto/nio/epoll/kqueue");
        }
    }

    private static void validatePositive(String configName, int value) {
        if (value <= 0) {
            throw new IllegalStateException("Gateway 配置必须大于 0：" + configName + "=" + value);
        }
    }

    /** 0 表示跟默认走；负数才是配错了。 */
    private static void validateNotNegative(String configName, int value) {
        if (value < 0) {
            throw new IllegalStateException("Gateway 配置不能为负数：" + configName + "=" + value);
        }
    }

    private static void validateFilterSettings(FilterProperties filters) {
        if (filters == null) {
            return;
        }
        if (filters.getPluginDir() == null || filters.getPluginDir().isBlank()) {
            throw new IllegalStateException("Gateway 配置 filters.pluginDir 不能为空");
        }
    }

    private static void validateRateLimit(RateLimitProperties rate) {
        if (rate == null) {
            return;
        }
        String algorithm = rate.getAlgorithm() == null
                ? RateLimitSettings.TOKEN_BUCKET
                : rate.getAlgorithm().trim().toLowerCase(Locale.ROOT);
        if (!RateLimitSettings.TOKEN_BUCKET.equals(algorithm)
                && !RateLimitSettings.SLIDING_WINDOW.equals(algorithm)) {
            throw new IllegalArgumentException(
                    "rateLimit.algorithm 仅支持 token_bucket/sliding_window");
        }
        String key = rate.getKey() == null
                ? RateLimitSettings.PATH
                : rate.getKey().trim().toLowerCase(Locale.ROOT);
        if (!RateLimitSettings.GLOBAL.equals(key) && !RateLimitSettings.PATH.equals(key)) {
            throw new IllegalArgumentException("rateLimit.key 仅支持 global/path");
        }
        if (rate.getPermitsPerSecond() <= 0 || rate.getBurst() <= 0 || rate.getLimit() <= 0) {
            throw new IllegalArgumentException("rateLimit 限流值必须大于 0");
        }
        if (rate.getWindowSeconds() <= 0 || rate.getWindowSeconds() > 3600) {
            throw new IllegalArgumentException("rateLimit.windowSeconds 必须在 1~3600 之间");
        }
    }

    private static void validateCircuitBreaker(CircuitBreakerProperties circuit) {
        if (circuit == null) {
            return;
        }
        if (circuit.getFailureThreshold() <= 0) {
            throw new IllegalArgumentException("circuitBreaker.failureThreshold 必须大于 0");
        }
        if (circuit.getOpenSeconds() <= 0 || circuit.getOpenSeconds() > 3600) {
            throw new IllegalArgumentException("circuitBreaker.openSeconds 必须在 1~3600 之间");
        }
        String recovery = circuit.getRecovery() == null
                ? CircuitBreakerSettings.ALL
                : circuit.getRecovery().trim().toLowerCase(Locale.ROOT);
        if (!CircuitBreakerSettings.ALL.equals(recovery) && !CircuitBreakerSettings.HALF.equals(recovery)) {
            throw new IllegalArgumentException("circuitBreaker.recovery 仅支持 all/half");
        }
    }

    private static void validateObservability(GatewayConfig config) {
        if (config.getMetricsWindowSecondsOrDefault() <= 0) {
            throw new IllegalArgumentException("metrics.windowSeconds 必须大于 0");
        }
        if (config.getTraceSlowThresholdMillisOrDefault() <= 0) {
            throw new IllegalArgumentException("trace.slowThresholdMillis 必须大于 0");
        }
        double sampleRate = config.getTraceSampleRateOrDefault();
        if (sampleRate < 0 || sampleRate > 1) {
            throw new IllegalArgumentException("trace.sampleRate 必须在 0~1 之间");
        }
    }

    private static void validateTls(GatewayConfig config, TlsProperties tls) {
        if (tls == null) {
            return;
        }
        TlsSettings settings = GatewayConfigMapper.toTlsSettings(config);
        settings.validateForOutbound();
        if (tls.isEnabled()) {
            settings.validateForInbound();
        }
    }

    private static void validateHealthCheck(HealthCheckProperties hc) {
        if (hc == null) {
            return;
        }
        GatewayConfigMapper.parseHealthCheckType(hc.getType());
        Checks.isTrue(hc.getIntervalMillis() >= 0L,
                () -> new IllegalArgumentException("healthCheck.intervalMillis 不能为负数：" + hc.getIntervalMillis()));
        Checks.isTrue(hc.getTimeoutMillis() >= 0,
                () -> new IllegalArgumentException("healthCheck.timeoutMillis 不能为负数：" + hc.getTimeoutMillis()));
        Checks.isTrue(hc.getUnhealthyThreshold() >= 0,
                () -> new IllegalArgumentException(
                        "healthCheck.unhealthyThreshold 不能为负数：" + hc.getUnhealthyThreshold()));
        Checks.isTrue(hc.getHealthyThreshold() >= 0,
                () -> new IllegalArgumentException(
                        "healthCheck.healthyThreshold 不能为负数：" + hc.getHealthyThreshold()));
        if (hc.getExpectedStatuses() != null) {
            for (Integer status : hc.getExpectedStatuses()) {
                Checks.isTrue(status != null && status >= 100 && status <= 599,
                        () -> new IllegalArgumentException("healthCheck.expectedStatuses 必须位于 100~599：" + status));
            }
        }
    }

    private static void validateOtlp(OtlpProperties otlp) {
        if (otlp == null) {
            return;
        }
        Checks.isTrue(otlp.getBatchSize() >= 0,
                () -> new IllegalArgumentException("otlp.batchSize 不能为负数：" + otlp.getBatchSize()));
        Checks.isTrue(otlp.getFlushIntervalMillis() >= 0L,
                () -> new IllegalArgumentException(
                        "otlp.flushIntervalMillis 不能为负数：" + otlp.getFlushIntervalMillis()));
        Checks.isTrue(otlp.getQueueCapacity() >= 0,
                () -> new IllegalArgumentException("otlp.queueCapacity 不能为负数：" + otlp.getQueueCapacity()));
        Checks.isTrue(otlp.getTimeoutMillis() >= 0L,
                () -> new IllegalArgumentException("otlp.timeoutMillis 不能为负数：" + otlp.getTimeoutMillis()));
        if (!otlp.isEnabled()) {
            return;
        }
        String endpoint = otlp.getEndpoint();
        if (endpoint == null || endpoint.isBlank()) {
            return;
        }
        try {
            URI uri = new URI(endpoint.strip());
            String scheme = uri.getScheme();
            boolean validScheme = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            Checks.isTrue(validScheme && uri.getHost() != null && !uri.getHost().isBlank(),
                    () -> new IllegalArgumentException("otlp.endpoint 必须为合法 http/https URL：" + endpoint));
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("otlp.endpoint 格式非法：" + endpoint, ex);
        }
    }

    private static void validateAccessLog(GatewayConfig config) {
        GlobalAccessLogSettings settings = GatewayConfigMapper.toAccessLogSettings(config);
        AccessLogSettings.SinkType.parse(settings.sink());
        Checks.inRange(settings.maxFileSizeMb(), AccessLogSettings.MIN_MAX_FILE_SIZE_MB,
                AccessLogSettings.MAX_MAX_FILE_SIZE_MB,
                () -> new IllegalArgumentException("accessLog.maxFileSizeMb 越界：" + settings.maxFileSizeMb()));
        Checks.inRange(settings.maxBackups(), AccessLogSettings.MIN_MAX_BACKUPS, AccessLogSettings.MAX_MAX_BACKUPS,
                () -> new IllegalArgumentException("accessLog.maxBackups 越界：" + settings.maxBackups()));
        Checks.isTrue(settings.slowThresholdMs() >= 0L,
                () -> new IllegalArgumentException("accessLog.slowThresholdMs 不能为负数：" + settings.slowThresholdMs()));
        Checks.isTrue(Double.isFinite(settings.sampleRate())
                        && settings.sampleRate() >= AccessLogSettings.MIN_SAMPLE_RATE
                        && settings.sampleRate() <= AccessLogSettings.MAX_SAMPLE_RATE,
                () -> new IllegalArgumentException("accessLog.sampleRate 必须在 0.0~1.0 之间：" + settings.sampleRate()));
        Checks.inRange(settings.maxQueueSize(), AccessLogSettings.MIN_MAX_QUEUE_SIZE,
                AccessLogSettings.MAX_MAX_QUEUE_SIZE,
                () -> new IllegalArgumentException("accessLog.maxQueueSize 越界：" + settings.maxQueueSize()));
        Checks.inRange(settings.batchSize(), AccessLogSettings.MIN_BATCH_SIZE, AccessLogSettings.MAX_BATCH_SIZE,
                () -> new IllegalArgumentException("accessLog.batchSize 越界：" + settings.batchSize()));
        Checks.inRange(settings.flushIntervalMs(), AccessLogSettings.MIN_FLUSH_INTERVAL_MS,
                AccessLogSettings.MAX_FLUSH_INTERVAL_MS,
                () -> new IllegalArgumentException("accessLog.flushIntervalMs 越界：" + settings.flushIntervalMs()));
        if (settings.isEnabled()) {
            settings.toCoreSettings();
        }
    }

    private static void validateSync(GatewayConfig config) {
        GlobalSyncSettings settings = GatewayConfigMapper.toSyncSettings(config);
        ConfigSyncSettings.Mode mode = settings.resolvedMode();
        Checks.inRange(settings.redisPort(), 1, 65_535,
                () -> new IllegalArgumentException("sync.redisPort 必须在 1~65535 之间：" + settings.redisPort()));
        Checks.isTrue(settings.redisDatabase() >= 0,
                () -> new IllegalArgumentException("sync.redisDatabase 不能为负数：" + settings.redisDatabase()));
        Checks.isTrue(settings.pollIntervalMs() >= 0L,
                () -> new IllegalArgumentException("sync.pollIntervalMs 不能为负数：" + settings.pollIntervalMs()));
        if (!settings.isEnabled()) {
            return;
        }
        ConfigSyncSettings core = settings.toCoreSettings();
        if (mode == ConfigSyncSettings.Mode.REDIS) {
            settings.toRedisClientOptions();
        } else if (mode == ConfigSyncSettings.Mode.POSTGRES) {
            Checks.isTrue(PG_CHANNEL_PATTERN.matcher(core.channel()).matches(),
                    () -> new IllegalArgumentException("sync.channel 不是合法的 PostgreSQL 标识符：" + core.channel()));
            settings.resolvePostgresConfig(config.toStorageConfig());
        }
    }

    private static void validateNameserverAddress(NameserverProperties nameserver) {
        if (nameserver == null || nameserver.getAddress() == null || nameserver.getAddress().isBlank()) {
            throw new IllegalStateException("discovery.type=nameserver 时必须配置 discovery.nameserver.address");
        }
        HostPort.require(nameserver.getAddress(), NAMESERVER_ADDRESS_CONFIG);
    }

    private static void validateNacos(NacosProperties nacos) {
        if (nacos == null || nacos.getServerAddr() == null || nacos.getServerAddr().isBlank()) {
            throw new IllegalStateException("discovery.type=nacos 时必须配置 discovery.nacos.serverAddr");
        }
        if (nacos.getTimeoutMs() <= 0) {
            throw new IllegalStateException("discovery.nacos.timeoutMs 必须大于 0");
        }
    }

    private static void validateRoute(
            GatewayConfig config,
            RouteProperties route,
            Set<String> businessPrefixes,
            Set<String> validPluginConfigIds,
            DiscoveryType discoveryType) {
        if (route.getBusinessPrefix() == null || route.getBusinessPrefix().isBlank()) {
            throw new IllegalStateException("Gateway 路由 businessPrefix 不能为空，routeId=" + route.getId());
        }
        String rawPath = RoutePathPattern.stripExactMarker(route.getBusinessPrefix());
        if (rawPath == null || !rawPath.startsWith("/")) {
            throw new IllegalStateException("Gateway 路由 businessPrefix 必须以 / 开头："
                    + route.getBusinessPrefix());
        }
        RoutePathPattern.parse(route.getBusinessPrefix());
        String label = routeLabel(route);
        RouteValidator.validateHosts(route.getHosts(), label);
        RouteValidator.validateMethods(route.getMethods(), label);
        List<RouteCondition> mappedConditions = mapRawConditionsForValidation(route.getConditions(), label);
        RouteValidator.validateConditions(mappedConditions, label);

        String signature = RouteValidator.routeSignature(
                route.getBusinessPrefix(), route.getHosts(), route.getMethods(), mappedConditions);
        if (!businessPrefixes.add(signature)) {
            throw new IllegalStateException("Gateway 路由 businessPrefix 重复："
                    + route.getBusinessPrefix());
        }

        boolean staticUpstream = GatewayConfigMapper.hasStaticUpstream(route);
        boolean namedService = hasNamedService(route);
        if (staticUpstream && namedService) {
            throw new IllegalStateException(
                    "一条路由不能同时写 serviceName 和 targetUrl/targetUrls，businessPrefix="
                            + route.getBusinessPrefix());
        }
        if (staticUpstream) {
            String outbound = config.getProxyOutboundOrDefault();
            if (route.getTargetUrl() != null && !route.getTargetUrl().isBlank()) {
                validateTargetUrl(StaticUpstreamCluster.stripWeightSuffix(route.getTargetUrl()), outbound);
            }
            if (route.getTargetUrls() != null) {
                for (String raw : route.getTargetUrls()) {
                    if (raw != null && !raw.isBlank()) {
                        validateTargetUrl(StaticUpstreamCluster.stripWeightSuffix(raw.trim()), outbound);
                    }
                }
            }
        } else if (discoveryType.usesServiceDiscovery()) {
            if (!namedService) {
                throw new IllegalStateException(
                        "请写 serviceName（targets 的每项都要有），或改成静态地址 targetUrl/targetUrls，businessPrefix="
                                + route.getBusinessPrefix());
            }
        } else {
            throw new IllegalStateException(
                    "static 模式下需要 targetUrl 或 targetUrls，businessPrefix="
                            + route.getBusinessPrefix());
        }

        validateStripPrefix(config.resolveStripPrefix(route), route.getBusinessPrefix());
        validateRoutePlugins(route, validPluginConfigIds);
    }

    private static Set<String> validatePluginConfigs(Map<?, ?> pluginConfigs) {
        Set<String> validIds = new HashSet<>();
        if (pluginConfigs == null || pluginConfigs.isEmpty()) {
            return validIds;
        }
        for (Map.Entry<?, ?> entry : pluginConfigs.entrySet()) {
            Object rawBundleId = entry.getKey();
            Checks.isTrue(
                    rawBundleId instanceof String,
                    () -> new IllegalArgumentException("pluginConfigs 组合 ID 必须为非空字符串"));
            String bundleId = Checks.isNotBlank(
                    (String) rawBundleId,
                    () -> new IllegalArgumentException("pluginConfigs 组合 ID 不能为空"));
            Checks.isTrue(
                    validIds.add(bundleId),
                    () -> new IllegalArgumentException("pluginConfigs 存在重复的组合 ID：" + bundleId));
            Object rawBundle = entry.getValue();
            Checks.isTrue(
                    rawBundle instanceof Map<?, ?>,
                    () -> new IllegalArgumentException(
                            "pluginConfigs['" + bundleId + "'] 必须为插件映射对象，不能为 null"));
            validatePluginMap("pluginConfigs['" + bundleId + "']", (Map<?, ?>) rawBundle);
        }
        return validIds;
    }

    private static void validateRoutePlugins(RouteProperties route, Set<String> validPluginConfigIds) {
        String label = routeLabel(route);
        String rawPluginConfigId = route.getPluginConfigId();
        if (rawPluginConfigId != null && !rawPluginConfigId.isBlank()) {
            String configId = rawPluginConfigId.trim();
            Checks.isTrue(
                    validPluginConfigIds.contains(configId),
                    () -> new IllegalArgumentException(
                            "Gateway 路由引用了未定义的 pluginConfigId：'" + configId
                                    + "'，请先在 rover.gateway.pluginConfigs 中定义，route=" + label));
        }
        validatePluginMap("routes[" + label + "].plugins", route.getPlugins());
    }

    private static void validatePluginMap(String ownerLabel, Map<?, ?> plugins) {
        if (plugins == null || plugins.isEmpty()) {
            return;
        }
        Set<String> pluginNames = new HashSet<>();
        for (Map.Entry<?, ?> entry : plugins.entrySet()) {
            Object rawName = entry.getKey();
            Checks.isTrue(
                    rawName instanceof String,
                    () -> new IllegalArgumentException(ownerLabel + " 插件名称必须为非空字符串"));
            String pluginName = Checks.isNotBlank(
                    (String) rawName,
                    () -> new IllegalArgumentException(ownerLabel + " 存在空白插件名称"));
            Checks.isTrue(
                    pluginNames.add(pluginName),
                    () -> new IllegalArgumentException(ownerLabel + " 存在重复插件名称：" + pluginName));
            Object rawConfig = entry.getValue();
            Checks.isTrue(
                    rawConfig instanceof Map<?, ?>,
                    () -> new IllegalArgumentException(
                            ownerLabel + "." + pluginName + " 插件配置必须为 Map 对象，不能为 null（无参数请写 {}）"));
            validatePluginMeta(ownerLabel + "." + pluginName, (Map<?, ?>) rawConfig);
        }
    }

    private static void validatePluginMeta(String pluginLabel, Map<?, ?> configMap) {
        if (configMap.containsKey(RoutePluginConstants.META_PRIORITY)) {
            Object rawPriority = configMap.get(RoutePluginConstants.META_PRIORITY);
            Checks.isTrue(
                    isValidInteger(rawPriority),
                    () -> new IllegalArgumentException(
                            pluginLabel + "." + RoutePluginConstants.META_PRIORITY
                                    + " 必须为整数：" + rawPriority));
        }
        if (configMap.containsKey(RoutePluginConstants.META_DISABLED)) {
            Object rawDisabled = configMap.get(RoutePluginConstants.META_DISABLED);
            Checks.isTrue(
                    rawDisabled instanceof Boolean,
                    () -> new IllegalArgumentException(
                            pluginLabel + "." + RoutePluginConstants.META_DISABLED
                                    + " 必须为布尔值(true/false)：" + rawDisabled));
        }
    }

    private static boolean isValidInteger(Object value) {
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return true;
        }
        if (value instanceof Long longValue) {
            return longValue >= Integer.MIN_VALUE && longValue <= Integer.MAX_VALUE;
        }
        if (value instanceof BigInteger bigValue) {
            return bigValue.compareTo(MIN_INT_VALUE) >= 0 && bigValue.compareTo(MAX_INT_VALUE) <= 0;
        }
        return false;
    }

    private static String routeLabel(RouteProperties route) {
        if (route.getId() != null && !route.getId().isBlank()) {
            return route.getId().trim();
        }
        return route.getBusinessPrefix();
    }

    /** 是否声明了至少一个带服务名的动态版本目标（与 GatewayConfigMapper.toTargets 的过滤口径一致）。 */
    private static boolean hasNamedService(RouteProperties route) {
        if (route.getTargets() == null) {
            return false;
        }
        for (RouteTargetProperties target : route.getTargets()) {
            if (target != null && target.getServiceName() != null && !target.getServiceName().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static void validateTargetUrl(String targetUrl, String outbound) {
        try {
            URI uri = new URI(targetUrl);
            try {
                GatewaySystemProperties.requireUpstreamScheme(
                        uri.getScheme(), targetUrl, outbound);
            } catch (IllegalArgumentException err) {
                throw new IllegalStateException(err.getMessage(), err);
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalStateException("Gateway 路由 targetUrl 必须包含主机地址：" + targetUrl);
            }
        } catch (URISyntaxException err) {
            throw new IllegalStateException("Gateway 路由 targetUrl 格式非法：" + targetUrl, err);
        }
    }

    private static List<RouteCondition> mapRawConditionsForValidation(
            List<RouteConditionProperties> rawConditions, String routeLabel) {
        if (rawConditions == null || rawConditions.isEmpty()) {
            return List.of();
        }
        List<RouteCondition> result = new ArrayList<>(rawConditions.size());
        for (RouteConditionProperties item : rawConditions) {
            if (item == null) {
                throw new IllegalArgumentException("路由 '" + routeLabel + "' 的 conditions 不能包含空元素");
            }
            result.add(new RouteCondition(
                    item.getSource(),
                    item.getName(),
                    item.getOperator(),
                    item.getValue(),
                    item.getValues()));
        }
        return result;
    }

    private static void validateStripPrefix(String stripPrefix, String businessPrefix) {
        if (stripPrefix == null || stripPrefix.isBlank()) {
            return;
        }
        if (!stripPrefix.startsWith("/")) {
            throw new IllegalStateException("Gateway 路由 stripPrefix 必须以 / 开头：" + stripPrefix);
        }
        String effectivePrefix = RoutePathPattern.stripExactMarker(businessPrefix);
        if (!effectivePrefix.equals(stripPrefix) && !effectivePrefix.startsWith(stripPrefix + "/")) {
            throw new IllegalStateException("Gateway 路由 stripPrefix 必须是 businessPrefix 的前缀："
                    + stripPrefix + " -> " + businessPrefix);
        }
    }
}
