package com.rover.gateway.bootstrap.config;

import com.rover.common.util.HostPort;
import com.rover.gateway.bootstrap.config.GatewayConfig.AccessLogProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.CorsProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.FilterProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NameserverProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NacosProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.CircuitBreakerProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.HealthCheckProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.OtlpProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.ProxyProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RateLimitProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteConditionProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteTargetProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.ServerProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.SniCertProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.SyncProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.TlsProperties;
import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.route.RouteCondition;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.server.CorsSettings;
import com.rover.gateway.core.tls.TlsSettings;
import com.rover.gateway.core.trace.OtlpSettings;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Gateway YAML → core 运行时对象（CORS / Filter / Route / Discovery / PluginConfigs）。
 */
public final class GatewayConfigMapper {

    private static final String NAMESERVER_ADDRESS_CONFIG = "discovery.nameserver.address";

    private GatewayConfigMapper() {
    }

    /** 按 {@code YAML > -D > 默认值} 合并生成不可变运行期配置，不污染全局系统属性。 */
    static GatewayOptions toGatewayOptions(GatewayConfig config) {
        ServerProperties server = config.gatewayProperties().getServer();
        ProxyProperties proxy = config.gatewayProperties().getProxy();
        GatewayOptions.Builder builder = GatewayOptions.fromSystemProperties().toBuilder()
                .ioTransport(config.getIoTransportOrDefault())
                .dispatchOnEventLoop(config.isDispatchOnEventLoop())
                .proxyOutbound(config.getProxyOutboundOrDefault());

        overrideIfPositive(server.getWorkerThreads(), builder::workerThreads);
        if (server.getReusePort() != null) {
            builder.reusePort(server.getReusePort());
        }
        overrideIfPositive(server.getTcpFastOpen(), builder::tcpFastOpen);
        overrideIfPositive(server.getMaxInflight(), builder::maxInflight);
        overrideIfPositive(server.getIdleTimeoutSeconds(), builder::inboundIdleTimeoutSeconds);
        overrideIfPositive(server.getRequestIdleTimeoutSeconds(), builder::requestIdleTimeoutSeconds);
        overrideIfPositive(server.getMaxWebSocketConnections(), builder::maxWebSocketConnections);
        overrideIfPositive(server.getMaxSseConnections(), builder::maxSseConnections);
        overrideIfPositive(server.getMaxStreamsPerIp(), builder::maxStreamsPerIp);
        overrideIfPositive(server.getStreamConnectRatePerSecond(), builder::streamConnectRatePerSecond);
        overrideIfPositive(server.getStreamConnectBurst(), builder::streamConnectBurst);
        overrideIfPositive(proxy.getMaxConnectionsPerEventLoop(), builder::maxConnectionsPerEventLoop);
        overrideIfPositive(proxy.getMaxPendingAcquires(), builder::maxPendingAcquires);
        overrideIfPositive(proxy.getIdleTimeoutSeconds(), builder::outboundIdleTimeoutSeconds);
        overrideIfPositive(proxy.getStreamIdleTimeoutSeconds(), builder::streamIdleTimeoutSeconds);
        overrideIfPositive(proxy.getWebSocketMaxFramePayloadBytes(), builder::webSocketMaxFramePayloadBytes);
        overrideIfPositive(proxy.getStreamRetryAfterSeconds(), builder::streamRetryAfterSeconds);

        List<String> trusted = server.getTrustedProxies();
        if (trusted != null && !trusted.isEmpty()) {
            builder.trustedProxies(trusted);
        }
        builder.storage(config.toStorageConfig());
        builder.pluginConfigs(toPluginConfigs(config));
        builder.accessLogSettings(toAccessLogSettings(config));
        builder.syncSettings(toSyncSettings(config));
        return builder.build();
    }

    /** 按 {@code -D > YAML > 默认值} 合并全局异步访问日志配置。 */
    static GlobalAccessLogSettings toAccessLogSettings(GatewayConfig config) {
        AccessLogProperties yaml = config == null ? null : config.gatewayProperties().getAccessLog();
        return new GlobalAccessLogSettings(
                resolveBool(GlobalAccessLogSettings.PROP_ENABLED, yaml == null ? null : yaml.getEnabled(), false),
                resolveStr(GlobalAccessLogSettings.PROP_SINK, yaml == null ? null : yaml.getSink(), "stdout"),
                resolveStr(GlobalAccessLogSettings.PROP_FILE_PATH, yaml == null ? null : yaml.getFilePath(), null),
                resolveInt(GlobalAccessLogSettings.PROP_MAX_FILE_SIZE_MB,
                        yaml == null ? null : yaml.getMaxFileSizeMb(), AccessLogSettings.DEFAULT_MAX_FILE_SIZE_MB),
                resolveInt(GlobalAccessLogSettings.PROP_MAX_BACKUPS,
                        yaml == null ? null : yaml.getMaxBackups(), AccessLogSettings.DEFAULT_MAX_BACKUPS),
                resolveStr(GlobalAccessLogSettings.PROP_HTTP_ENDPOINT,
                        yaml == null ? null : yaml.getHttpEndpoint(), null),
                resolveBool(GlobalAccessLogSettings.PROP_ALWAYS_LOG_ERRORS,
                        yaml == null ? null : yaml.getAlwaysLogErrors(), AccessLogSettings.DEFAULT_ALWAYS_LOG_ERRORS),
                resolveLong(GlobalAccessLogSettings.PROP_SLOW_THRESHOLD_MS,
                        yaml == null ? null : yaml.getSlowThresholdMs(), AccessLogSettings.DEFAULT_SLOW_THRESHOLD_MS),
                resolveDouble(GlobalAccessLogSettings.PROP_SAMPLE_RATE,
                        yaml == null ? null : yaml.getSampleRate(), AccessLogSettings.DEFAULT_SAMPLE_RATE),
                resolveInt(GlobalAccessLogSettings.PROP_MAX_QUEUE_SIZE,
                        yaml == null ? null : yaml.getMaxQueueSize(), AccessLogSettings.DEFAULT_MAX_QUEUE_SIZE),
                resolveInt(GlobalAccessLogSettings.PROP_BATCH_SIZE,
                        yaml == null ? null : yaml.getBatchSize(), AccessLogSettings.DEFAULT_BATCH_SIZE),
                resolveInt(GlobalAccessLogSettings.PROP_FLUSH_INTERVAL_MS,
                        yaml == null ? null : yaml.getFlushIntervalMs(), AccessLogSettings.DEFAULT_FLUSH_INTERVAL_MS),
                resolveCsvOrList(GlobalAccessLogSettings.PROP_INCLUDE_HEADERS,
                        yaml == null ? null : yaml.getIncludeHeaders()),
                resolveCsvOrList(GlobalAccessLogSettings.PROP_REDACT_HEADERS,
                        yaml == null ? null : yaml.getRedactHeaders()));
    }

    /** 按 {@code -D > YAML > 默认值} 合并多节点配置同步配置。 */
    static GlobalSyncSettings toSyncSettings(GatewayConfig config) {
        SyncProperties yaml = config == null ? null : config.gatewayProperties().getSync();
        return new GlobalSyncSettings(
                resolveBool(GlobalSyncSettings.PROP_ENABLED, yaml == null ? null : yaml.getEnabled(), false),
                resolveStr(GlobalSyncSettings.PROP_TYPE, yaml == null ? null : yaml.getType(), ""),
                resolveStr(GlobalSyncSettings.PROP_NODE_ID, yaml == null ? null : yaml.getNodeId(), null),
                resolveStr(GlobalSyncSettings.PROP_CHANNEL, yaml == null ? null : yaml.getChannel(), null),
                resolveStr(GlobalSyncSettings.PROP_REDIS_HOST,
                        yaml == null ? null : yaml.getRedisHost(), RedisClientOptions.DEFAULT_HOST),
                resolveInt(GlobalSyncSettings.PROP_REDIS_PORT,
                        yaml == null ? null : yaml.getRedisPort(), RedisClientOptions.DEFAULT_PORT),
                resolveSecret(GlobalSyncSettings.PROP_REDIS_PASSWORD,
                        yaml == null ? null : yaml.getRedisPassword(), null),
                resolveInt(GlobalSyncSettings.PROP_REDIS_DATABASE,
                        yaml == null ? null : yaml.getRedisDatabase(), RedisClientOptions.DEFAULT_DATABASE),
                resolveStr(GlobalSyncSettings.PROP_PG_URL, yaml == null ? null : yaml.getPgUrl(), null),
                resolveStr(GlobalSyncSettings.PROP_PG_USERNAME, yaml == null ? null : yaml.getPgUsername(), ""),
                resolveSecret(GlobalSyncSettings.PROP_PG_PASSWORD, yaml == null ? null : yaml.getPgPassword(), ""),
                resolveLong(GlobalSyncSettings.PROP_POLL_INTERVAL_MS,
                        yaml == null ? null : yaml.getPollIntervalMs(), 0L));
    }

    private static boolean resolveBool(String prop, Boolean yamlValue, boolean fallback) {
        String sys = System.getProperty(prop);
        if (sys != null && !sys.isBlank()) {
            return Boolean.parseBoolean(sys.strip());
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static String resolveStr(String prop, String yamlValue, String fallback) {
        String sys = System.getProperty(prop);
        if (sys != null && !sys.isBlank()) {
            return sys.strip();
        }
        String trimmed = trimToNull(yamlValue);
        return trimmed != null ? trimmed : fallback;
    }

    private static String resolveSecret(String prop, String yamlValue, String fallback) {
        String sys = System.getProperty(prop);
        if (sys != null) {
            return sys;
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static int resolveInt(String prop, Integer yamlValue, int fallback) {
        String sys = System.getProperty(prop);
        if (sys != null && !sys.isBlank()) {
            try {
                return Integer.parseInt(sys.strip());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("系统属性 " + prop + " 必须为整数: " + sys, ex);
            }
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static long resolveLong(String prop, Long yamlValue, long fallback) {
        String sys = System.getProperty(prop);
        if (sys != null && !sys.isBlank()) {
            try {
                return Long.parseLong(sys.strip());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("系统属性 " + prop + " 必须为长整数: " + sys, ex);
            }
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static double resolveDouble(String prop, Double yamlValue, double fallback) {
        String sys = System.getProperty(prop);
        if (sys != null && !sys.isBlank()) {
            try {
                return Double.parseDouble(sys.strip());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("系统属性 " + prop + " 必须为数值: " + sys, ex);
            }
        }
        return yamlValue != null ? yamlValue : fallback;
    }

    private static List<String> resolveCsvOrList(String prop, List<String> yamlValue) {
        String sys = System.getProperty(prop);
        if (sys != null) {
            if (sys.isBlank()) {
                return List.of();
            }
            List<String> items = new ArrayList<>();
            for (String token : sys.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    items.add(trimmed);
                }
            }
            return List.copyOf(items);
        }
        if (yamlValue == null || yamlValue.isEmpty()) {
            return List.of();
        }
        List<String> items = new ArrayList<>(yamlValue.size());
        for (String token : yamlValue) {
            if (token != null && !token.isBlank()) {
                items.add(token.trim());
            }
        }
        return items.isEmpty() ? List.of() : List.copyOf(items);
    }

    private static void overrideIfPositive(int value, IntConsumer setter) {
        if (value > 0) {
            setter.accept(value);
        }
    }

    static CorsSettings toCorsSettings(GatewayConfig config) {
        CorsProperties cors = config.gatewayProperties().getCors();
        CorsSettings settings = new CorsSettings();
        if (cors == null) {
            return settings;
        }
        settings.setEnabled(cors.isEnabled());
        settings.setCredentials(cors.isCredentials());
        settings.setAllowedOrigins(cors.getAllowedOrigins() == null
                ? new ArrayList<>() : new ArrayList<>(cors.getAllowedOrigins()));
        if (cors.getAllowedMethods() != null && !cors.getAllowedMethods().isEmpty()) {
            settings.setAllowedMethods(new ArrayList<>(cors.getAllowedMethods()));
        }
        if (cors.getAllowedHeaders() != null && !cors.getAllowedHeaders().isEmpty()) {
            settings.setAllowedHeaders(new ArrayList<>(cors.getAllowedHeaders()));
        }
        if (cors.getMaxAgeSeconds() > 0) {
            settings.setMaxAgeSeconds(cors.getMaxAgeSeconds());
        }
        return settings;
    }

    static FilterSettings toFilterSettings(GatewayConfig config) {
        FilterProperties filterProperties = config.gatewayProperties().getFilters();
        FilterSettings settings = new FilterSettings();
        if (filterProperties == null) {
            return settings;
        }
        settings.setEnabled(filterProperties.isEnabled());
        settings.setPluginDir(filterProperties.getPluginDir());
        settings.setAccessLog(filterProperties.isAccessLog());
        settings.setClasses(filterProperties.getClasses() == null
                ? List.of()
                : List.copyOf(filterProperties.getClasses()));
        RateLimitProperties rate = config.gatewayProperties().getRateLimit();
        if (rate != null) {
            RateLimitSettings target = settings.getRateLimit();
            target.setEnabled(rate.isEnabled());
            target.setAlgorithm(rate.getAlgorithm());
            target.setKey(rate.getKey());
            target.setPermitsPerSecond(rate.getPermitsPerSecond());
            target.setBurst(rate.getBurst());
            target.setLimit(rate.getLimit());
            target.setWindowSeconds(rate.getWindowSeconds());
        }
        CircuitBreakerProperties circuit = config.gatewayProperties().getCircuitBreaker();
        if (circuit != null) {
            CircuitBreakerSettings target = settings.getCircuitBreaker();
            target.setEnabled(circuit.isEnabled());
            target.setFailureThreshold(circuit.getFailureThreshold());
            target.setOpenSeconds(circuit.getOpenSeconds());
            target.setRecovery(circuit.getRecovery());
        }
        if (config.gatewayProperties().getRetry() != null) {
            settings.getRetry().setEnabled(config.gatewayProperties().getRetry().isEnabled());
        }
        return settings;
    }

    static List<RouteConfig> toRouteConfigs(GatewayConfig config) {
        List<RouteProperties> routes = config.gatewayProperties().getRoutes();
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }

        DiscoveryType discoveryType = config.getDiscoveryType();
        List<RouteConfig> routeConfigs = new ArrayList<>(routes.size());
        for (RouteProperties route : routes) {
            if (route.getBusinessPrefix() == null || route.getBusinessPrefix().isBlank()) {
                continue;
            }
            boolean staticUpstream = hasStaticUpstream(route);
            List<RouteTarget> targets = toTargets(route.getTargets());
            // 两条都写或两条都不写都跳过：校验器同样不接受这种路由，这里先筛掉比让它启动即失败好
            if (staticUpstream == !targets.isEmpty()) {
                continue;
            }
            if (!staticUpstream && !discoveryType.usesServiceDiscovery()) {
                continue;
            }

            RouteConfig routeConfig = new RouteConfig();
            routeConfig.setId(route.getId());
            routeConfig.setBusinessPrefix(route.getBusinessPrefix());
            routeConfig.setHosts(copyHosts(route.getHosts()));
            routeConfig.setMethods(copyMethods(route.getMethods()));
            routeConfig.setPriority(route.getPriority());
            routeConfig.setConditions(toConditions(route.getConditions()));
            routeConfig.setTargetUrl(route.getTargetUrl());
            routeConfig.setTargetUrls(copyTargetUrls(route.getTargetUrls()));
            routeConfig.setTargets(targets);
            routeConfig.setStickyHeader(route.getStickyHeader());
            routeConfig.setStripPrefix(config.resolveStripPrefix(route));
            routeConfig.setRequestTimeoutMillis(route.getRequestTimeoutMillis());
            routeConfig.setStreamIdleTimeoutSeconds(route.getStreamIdleTimeoutSeconds());
            routeConfig.setPluginConfigId(trimToNull(route.getPluginConfigId()));
            routeConfig.setPlugins(copyPlugins(route.getPlugins()));
            routeConfigs.add(routeConfig);
        }
        return routeConfigs;
    }

    /**
     * 将 YAML 中定义的可复用插件组合（{@code rover.gateway.pluginConfigs}）深拷贝为防御性副本，
     * 避免调用方修改结果后污染原始配置对象。
     */
    public static Map<String, Map<String, Map<String, Object>>> toPluginConfigs(GatewayConfig config) {
        Map<String, Map<String, Map<String, Object>>> copied = new LinkedHashMap<>();
        if (config == null) {
            return copied;
        }
        Map<String, Map<String, Map<String, Object>>> source = config.gatewayProperties().getPluginConfigs();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (Map.Entry<String, Map<String, Map<String, Object>>> entry : source.entrySet()) {
            String bundleId = trimToNull(entry.getKey());
            if (bundleId == null) {
                continue;
            }
            copied.put(bundleId, copyPlugins(entry.getValue()));
        }
        return copied;
    }

    /** YAML 的版本目标转 core 值对象；serviceName 为空的项直接丢弃。 */
    static List<RouteTarget> toTargets(List<RouteTargetProperties> source) {
        List<RouteTarget> targets = new ArrayList<>();
        if (source == null) {
            return targets;
        }
        for (RouteTargetProperties item : source) {
            if (item == null || item.getServiceName() == null || item.getServiceName().isBlank()) {
                continue;
            }
            targets.add(new RouteTarget(item.getServiceName(), item.getGroup(), item.getWeight()));
        }
        return targets;
    }

    static DiscoverySettings toDiscoverySettings(GatewayConfig config) {
        DiscoverySettings settings = new DiscoverySettings();
        DiscoveryType type = config.getDiscoveryType();
        settings.setType(type);

        NameserverProperties nameserver = config.gatewayProperties().getDiscovery().getNameserver();
        if (nameserver != null) {
            HostPort address = type == DiscoveryType.NAMESERVER
                    ? HostPort.require(nameserver.getAddress(), NAMESERVER_ADDRESS_CONFIG)
                    : HostPort.parseOrNull(nameserver.getAddress(), NAMESERVER_ADDRESS_CONFIG);
            if (address != null) {
                settings.setNameserverHost(address.host());
                settings.setNameserverPort(address.port());
            }
            settings.setNameserverToken(nameserver.getToken());
            long reconcile = nameserver.getReconcileIntervalMs() <= 0
                    ? GatewayDefaults.RECONCILE_INTERVAL_MILLIS
                    : nameserver.getReconcileIntervalMs();
            settings.setReconcileIntervalMs(reconcile);
        }

        NacosProperties nacos = config.gatewayProperties().getDiscovery().getNacos();
        if (nacos != null) {
            Map<String, String> provider = new LinkedHashMap<>();
            provider.put("serverAddr", nacos.getServerAddr());
            provider.put("namespace", nacos.getNamespace());
            provider.put("username", nacos.getUsername());
            provider.put("password", nacos.getPassword());
            provider.put("timeoutMs", Long.toString(nacos.getTimeoutMs()));
            settings.setProviderProperties(provider);
        }
        return settings;
    }

    static TlsSettings toTlsSettings(GatewayConfig config) {
        TlsSettings outboundBase = TlsSettings.outboundFromSystemProperties();
        TlsProperties tls = config == null ? null : config.gatewayProperties().getTls();
        if (tls == null) {
            return outboundBase;
        }
        TlsSettings.Builder builder = TlsSettings.builder()
                .enabled(tls.isEnabled())
                .certPath(tls.getCertPath())
                .keyPath(tls.getKeyPath())
                .keyPassword(tls.getKeyPassword())
                .http2Enabled(tls.isHttp2Enabled())
                .protocols(tls.getProtocols())
                .clientAuth(TlsSettings.parseClientAuth(tls.getClientAuth()))
                .trustCertPath(tls.getTrustCertPath())
                .forwardClientCertHeaders(tls.getForwardClientCertHeaders())
                .outboundInsecureSkipVerify(
                        tls.isOutboundInsecureSkipVerify() || outboundBase.outboundInsecureSkipVerify())
                .outboundTrustCertPath(trimToNull(tls.getOutboundTrustCertPath()) != null
                        ? tls.getOutboundTrustCertPath()
                        : outboundBase.outboundTrustCertPath())
                .outboundCertPath(tls.getOutboundCertPath())
                .outboundKeyPath(tls.getOutboundKeyPath())
                .outboundKeyPassword(tls.getOutboundKeyPassword());
        if (tls.getSniCerts() != null && !tls.getSniCerts().isEmpty()) {
            Map<String, TlsSettings.CertPair> mapped = new LinkedHashMap<>(tls.getSniCerts().size());
            for (Map.Entry<String, SniCertProperties> entry : tls.getSniCerts().entrySet()) {
                SniCertProperties pair = entry.getValue();
                mapped.put(entry.getKey(), pair == null ? null
                        : new TlsSettings.CertPair(pair.getCertPath(), pair.getKeyPath(), pair.getKeyPassword()));
            }
            builder.sniCerts(mapped);
        }
        return builder.build();
    }

    static HealthCheckSettings toHealthCheckSettings(GatewayConfig config) {
        HealthCheckProperties hc = config == null ? null : config.gatewayProperties().getHealthCheck();
        if (hc == null) {
            return HealthCheckSettings.defaults();
        }
        HealthCheckSettings.Type type = parseHealthCheckType(hc.getType());
        Set<Integer> expected = null;
        if (hc.getExpectedStatuses() != null && !hc.getExpectedStatuses().isEmpty()) {
            expected = new LinkedHashSet<>();
            for (Integer status : hc.getExpectedStatuses()) {
                if (status != null) {
                    expected.add(status);
                }
            }
        }
        return HealthCheckSettings.builder()
                .enabled(hc.isEnabled())
                .type(type)
                .httpPath(hc.getHttpPath())
                .intervalMillis(hc.getIntervalMillis())
                .timeoutMillis(hc.getTimeoutMillis())
                .unhealthyThreshold(hc.getUnhealthyThreshold())
                .healthyThreshold(hc.getHealthyThreshold())
                .expectedStatuses(expected)
                .build();
    }

    static OtlpSettings toOtlpSettings(GatewayConfig config) {
        OtlpProperties otlp = config == null ? null : config.gatewayProperties().getOtlp();
        if (otlp == null) {
            return OtlpSettings.defaults();
        }
        return OtlpSettings.builder()
                .enabled(otlp.isEnabled())
                .endpoint(otlp.getEndpoint())
                .serviceName(otlp.getServiceName())
                .headers(otlp.getHeaders())
                .batchSize(otlp.getBatchSize())
                .flushIntervalMillis(otlp.getFlushIntervalMillis())
                .queueCapacity(otlp.getQueueCapacity())
                .timeoutMillis(otlp.getTimeoutMillis())
                .build();
    }

    static HealthCheckSettings.Type parseHealthCheckType(String raw) {
        if (raw == null || raw.isBlank()) {
            return HealthCheckSettings.DEFAULT_TYPE;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("TCP".equals(normalized)) {
            return HealthCheckSettings.Type.TCP;
        }
        if ("HTTP".equals(normalized)) {
            return HealthCheckSettings.Type.HTTP;
        }
        throw new IllegalArgumentException("healthCheck.type 仅支持 tcp/http：" + raw);
    }

    static boolean hasStaticUpstream(RouteProperties route) {
        return StaticUpstreamCluster.hasRawTargets(route.getTargetUrl(), route.getTargetUrls());
    }

    static List<String> copyHosts(List<String> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> copy = new ArrayList<>(source.size());
        for (String raw : source) {
            if (raw != null && !raw.isBlank()) {
                copy.add(raw.trim().toLowerCase(Locale.ROOT));
            }
        }
        return copy;
    }

    static List<String> copyMethods(List<String> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> copy = new ArrayList<>(source.size());
        for (String raw : source) {
            if (raw != null && !raw.isBlank()) {
                copy.add(raw.trim().toUpperCase(Locale.ROOT));
            }
        }
        return copy;
    }

    static List<RouteCondition> toConditions(List<RouteConditionProperties> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<RouteCondition> result = new ArrayList<>(source.size());
        for (RouteConditionProperties item : source) {
            if (item == null) {
                continue;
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

    static List<String> copyTargetUrls(List<String> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> copy = new ArrayList<>();
        for (String raw : source) {
            if (raw != null && !raw.isBlank()) {
                copy.add(raw.trim());
            }
        }
        return copy;
    }

    static Map<String, Map<String, Object>> copyPlugins(Map<String, Map<String, Object>> source) {
        Map<String, Map<String, Object>> copied = new LinkedHashMap<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            String pluginName = trimToNull(entry.getKey());
            if (pluginName == null) {
                continue;
            }
            copied.put(pluginName, copyPluginMap(entry.getValue()));
        }
        return copied;
    }

    private static Map<String, Object> copyPluginMap(Map<String, Object> source) {
        Map<String, Object> copied = new LinkedHashMap<>();
        if (source == null || source.isEmpty()) {
            return copied;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
        }
        return copied;
    }

    private static Object deepCopyPluginValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copied = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copied.put(entry.getKey(), deepCopyPluginValue(entry.getValue()));
            }
            return copied;
        }
        if (value instanceof Collection<?> items) {
            List<Object> copied = new ArrayList<>(items.size());
            for (Object item : items) {
                copied.add(deepCopyPluginValue(item));
            }
            return copied;
        }
        return value;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
