package com.rover.gateway.bootstrap.config;

import com.rover.common.util.HostPort;
import com.rover.gateway.bootstrap.config.GatewayConfig.FilterProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.GatewayProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NameserverProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.NacosProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.CircuitBreakerProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RateLimitProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteProperties;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteTargetProperties;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Gateway YAML 校验：端口、超时、过滤/限流、发现地址、路由前缀与上游。
 * GatewayConfig 仍暴露 validate()，逻辑集中在这里。
 */
final class GatewayConfigValidator {

    private static final String NAMESERVER_ADDRESS_CONFIG = "discovery.nameserver.address";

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
        validateStorage(config);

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
            validateRoute(config, route, businessPrefixes, discoveryType);
        }
    }

    private static void validatePort(int port) {
        if (port <= 0 || port > 65535) {
            throw new IllegalStateException("Gateway 端口配置非法：" + port);
        }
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
            DiscoveryType discoveryType) {
        if (route.getBusinessPrefix() == null || route.getBusinessPrefix().isBlank()) {
            throw new IllegalStateException("Gateway 路由 businessPrefix 不能为空，routeId=" + route.getId());
        }
        if (!route.getBusinessPrefix().startsWith("/")) {
            throw new IllegalStateException("Gateway 路由 businessPrefix 必须以 / 开头："
                    + route.getBusinessPrefix());
        }
        if (!businessPrefixes.add(route.getBusinessPrefix())) {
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

    private static void validateStripPrefix(String stripPrefix, String businessPrefix) {
        if (stripPrefix == null || stripPrefix.isBlank()) {
            return;
        }
        if (!stripPrefix.startsWith("/")) {
            throw new IllegalStateException("Gateway 路由 stripPrefix 必须以 / 开头：" + stripPrefix);
        }
        if (!businessPrefix.equals(stripPrefix) && !businessPrefix.startsWith(stripPrefix + "/")) {
            throw new IllegalStateException("Gateway 路由 stripPrefix 必须是 businessPrefix 的前缀："
                    + stripPrefix + " -> " + businessPrefix);
        }
    }
}
