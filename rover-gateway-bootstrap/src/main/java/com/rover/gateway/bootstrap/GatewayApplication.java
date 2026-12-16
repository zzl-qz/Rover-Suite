package com.rover.gateway.bootstrap;

import com.rover.gateway.bootstrap.config.GatewayConfig;
import com.rover.gateway.bootstrap.config.GatewayConfigLoader;
import com.rover.gateway.bootstrap.config.GatewayConfigMapper;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.server.GatewayHttpServer;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 10:34:00
 * Description: 加载配置并启动 Gateway
 */
@Slf4j
public class GatewayApplication {

    public static void main(String[] args) {
        log.info("Rover Gateway starting...");

        // 加载gateway配置文件
        GatewayConfig config = new GatewayConfigLoader().load();
        GatewayOptions options = config.toGatewayOptions();
        List<RouteConfig> routes = config.toRouteConfigs();

        // Admin 关闭时只认 YAML，避免历史管理面覆盖干扰部署配置。
        // 仅没有事务库时，旧 JSON 缺失/为空/不可解析可回退 YAML；已有事务库损坏必须拒绝启动。
        // 而不是把「读不出覆盖文件」当成「路由表是空的」——后者会让网关以零路由启动。
        RouteOverlayStore overlayStore = new RouteOverlayStore(RouteOverlayStore.DEFAULT_PATH, options.storage());
        RouteOverlayStore.AppliedState applied = config.isAdminEnabled() ? overlayStore.loadOrNull() : null;
        if (applied != null) {
            routes = applied.routes();
            log.info("使用路由覆盖文件: path={}, routeCount={}, revision={}",
                    overlayStore.getPath().toAbsolutePath(), routes.size(), applied.revision());
        } else if (config.isAdminEnabled()) {
            log.info("没有可用的路由覆盖文件，使用 YAML 路由, routeCount={}", routes.size());
        } else {
            log.info("Admin 管理面已关闭，使用 YAML 路由, routeCount={}", routes.size());
        }

        // 服务发现配置
        DiscoverySettings discoverySettings = config.toDiscoverySettings();
        if (discoverySettings.getType().usesServiceDiscovery()) {
            // overlay 之后的最终路由才订阅，Mapper 不再提前扫一遍 YAML
            discoverySettings.setSubscribeServices(DiscoverySettings.subscribeSpecsFrom(routes));
        }
        log.info("discovery.type={}, routeCount={}, storage={}",
                discoverySettings.getType(),
                routes.size(),
                options.storage() == null ? "sqlite(default)" : options.storage().displayTarget());

        log.info("proxy.outbound={}, connectTimeoutMillis={}, requestTimeoutMillis={}, "
                        + "maxConnectionsPerEventLoop={}, maxPendingAcquires={}, maxInflight={}, "
                        + "inboundIdleTimeoutSeconds={}, outboundIdleTimeoutSeconds={}",
                options.proxyOutbound(),
                config.getConnectTimeoutMillisOrDefault(),
                config.getRequestTimeoutMillisOrDefault(),
                options.maxConnectionsPerEventLoop(),
                options.maxPendingAcquires(),
                options.maxInflight(),
                options.inboundIdleTimeoutSeconds(),
                options.outboundIdleTimeoutSeconds());

        // 通过具名 Builder 装配启动服务，内置接收前端 HTTP 请求 + 定时拉取 Nameserver 实例信息
        GatewayHttpServer server = GatewayHttpServer.builder(config.getPortOrDefault())
                .routes(routes)
                .maxContentLengthBytes(config.getMaxContentLengthBytesOrDefault())
                .connectTimeoutMillis(config.getConnectTimeoutMillisOrDefault())
                .requestTimeoutMillis(config.getRequestTimeoutMillisOrDefault())
                .filterSettings(config.toFilterSettings())
                .discoverySettings(discoverySettings)
                .loadBalanceStrategy(config.getLoadBalanceStrategyOrDefault())
                .corsSettings(config.toCorsSettings())
                .bindHost(config.getBindHostOrDefault())
                .adminToken(config.getAdminTokenOrDefault())
                .adminEnabled(config.isAdminEnabled())
                .metricsEnabled(config.isMetricsEnabled())
                .metricsWindowSeconds(config.getMetricsWindowSecondsOrDefault())
                .traceEnabled(config.isTraceEnabled())
                .traceSlowThresholdMillis(config.getTraceSlowThresholdMillisOrDefault())
                .traceSampleRate(config.getTraceSampleRateOrDefault())
                .dispatchOnEventLoop(options.dispatchOnEventLoop())
                .tls(config.toTlsSettings())
                .healthCheck(config.toHealthCheckSettings())
                .otlp(config.toOtlpSettings())
                .pluginConfigs(GatewayConfigMapper.toPluginConfigs(config))
                .options(options)
                .build();

        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown, "gateway-shutdown"));
        // 只对齐版本号：路由内容已由上一步决定，重启后报出的版本必须和重启前确认过的版本一致，
        // 否则调用方拿着旧版本号重放会被误判成冲突。没有覆盖文件时回到 0 号版本。
        server.restoreRoutesRevision(
                applied == null ? 0 : applied.revision(),
                applied == null ? "" : applied.appliedOperationId());
        if (config.isAdminEnabled()) {
            server.initializeManagedState();
        }
        server.start();
    }
}
