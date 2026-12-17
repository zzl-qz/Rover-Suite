package com.rover.gateway.core.manage;

import com.rover.common.config.RuntimeConfigManager;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.constants.RoverComponent;
import com.rover.common.json.JsonCodec;
import com.rover.common.manage.AbstractManageApi;
import com.rover.common.security.StrictSecurity;
import com.rover.common.security.TokenAuth;
import com.rover.common.spi.discovery.ServiceDiscoveryStatus;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.server.IoTransport;
import com.rover.gateway.core.tls.TlsContextFactory;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Author: Daylight
 * Created: 2026-08-10 09:27:00
 * Description: Gateway 同口管理 API（/_manage/**）：路由表分发与各管理域处理器装配
 */
public class GatewayManageApi extends AbstractManageApi {

    private static final String CONFIG_ACTIONS_PREFIX = ManageApiPaths.CONFIG_ACTIONS + "/";

    /** 网关运行时，路由/配置热更新的实际操作对象。 */
    private final GatewayRuntime runtime;
    private final ManageRuntimeHandler runtimeHandler;
    private final ManageRouteHandler routeHandler;
    private final ManagePluginHandler pluginHandler;
    private final ManageIsolationHandler isolationHandler;
    private final ManageConfigActionHandler configActionHandler;
    private final Map<String, BiConsumer<ChannelHandlerContext, FullHttpRequest>> getRoutes;
    private final Map<String, BiConsumer<ChannelHandlerContext, FullHttpRequest>> exactRoutes;

    public GatewayManageApi(GatewayRuntime runtime) {
        this.runtime = runtime;
        this.runtimeHandler = new ManageRuntimeHandler(runtime);
        this.routeHandler = new ManageRouteHandler(runtime);
        this.pluginHandler = new ManagePluginHandler(runtime);
        this.isolationHandler = new ManageIsolationHandler(runtime);
        this.configActionHandler = new ManageConfigActionHandler(runtime);
        this.getRoutes = Map.of(
                ManageApiPaths.STATUS, (ctx, req) -> handleStatus(ctx),
                ManageApiPaths.METRICS_LIVE, runtimeHandler::handleMetricsLive,
                ManageApiPaths.METRICS, (ctx, req) -> runtimeHandler.handleMetrics(ctx),
                ManageApiPaths.METRICS_ROUTES, runtimeHandler::handleMetricsRoutes,
                ManageApiPaths.METRICS_SELFCHECK, (ctx, req) -> runtimeHandler.handleMetricsSelfcheck(ctx),
                ManageApiPaths.PROMETHEUS, (ctx, req) -> runtimeHandler.handlePrometheus(ctx),
                ManageApiPaths.TRACES, runtimeHandler::handleTraces,
                ManageApiPaths.DISCOVERY_SNAPSHOT, (ctx, req) -> runtimeHandler.handleDiscoverySnapshot(ctx));
        this.exactRoutes = Map.of(
                ManageApiPaths.ROUTE_INSTANCE_ISOLATIONS, isolationHandler::handle,
                ManageApiPaths.ROUTES_PREVIEW, routeHandler::handleRoutesPreview,
                ManageApiPaths.ROUTES_TARGET_WEIGHT, routeHandler::handleTargetWeight,
                ManageApiPaths.ROUTES_ROLLBACK, routeHandler::handleRollback,
                ManageApiPaths.ROUTES_PLUGINS, pluginHandler::handleRoutePlugins,
                ManageApiPaths.PLUGINS, pluginHandler::handlePlugins,
                ManageApiPaths.PLUGIN_CONFIGS, pluginHandler::handlePluginConfigs,
                ManageApiPaths.ROUTES, routeHandler::handleRoutes);
    }

    @Override
    protected String componentName() {
        return RoverComponent.GATEWAY.displayName();
    }

    @Override
    protected RuntimeConfigManager configManager() {
        return runtime.getConfigManager();
    }

    @Override
    protected String adminToken() {
        return runtime.getAdminToken();
    }

    @Override
    protected boolean dispatch(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
        if (HttpMethod.GET.equals(request.method())) {
            BiConsumer<ChannelHandlerContext, FullHttpRequest> getHandler = getRoutes.get(path);
            if (getHandler != null) {
                getHandler.accept(ctx, request);
                return true;
            }
        }
        BiConsumer<ChannelHandlerContext, FullHttpRequest> exactHandler = exactRoutes.get(path);
        if (exactHandler != null) {
            exactHandler.accept(ctx, request);
            return true;
        }
        if (ManageApiPaths.CONFIG_ACTIONS.equals(path) || path.startsWith(CONFIG_ACTIONS_PREFIX)) {
            configActionHandler.handle(ctx, request, path);
            return true;
        }
        if (path.startsWith(ManageApiPaths.ROUTES_OPERATIONS)) {
            routeHandler.handleOperationQuery(ctx, request, path);
            return true;
        }
        return handleConfigs(ctx, request, path);
    }

    private void handleStatus(ChannelHandlerContext ctx) {
        sendJson(ctx, HttpResponseStatus.OK, buildStatusJson());
    }

    /** 组装 GET /_manage/status 的 JSON 内容（含 BoringSSL/Epoll/SO_REUSEPORT/TCP_FASTOPEN/GC 诊断字段）。 */
    String buildStatusJson() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("component", RoverComponent.GATEWAY.id());
        status.put("up", true);
        status.put("port", runtime.getPort());
        status.put("adminTokenConfigured", !TokenAuth.isBlank(runtime.getAdminToken()));
        status.put("strictSecurity", StrictSecurity.enabled());
        status.put("discoveryType", runtime.getDiscoveryType().name());
        if (runtime.getServiceDiscovery() instanceof ServiceDiscoveryStatus discoveryStatus) {
            status.put("discovery", discoveryStatus.status());
        }
        status.put("routeCount", runtime.getRouteMatcher().listRoutes().size());
        status.put("filterEnabled", runtime.getFilterSettings().isEnabled());
        status.put("loadBalanceStrategy", runtime.getLoadBalanceStrategy().get());
        status.put("requestTimeoutMillis", runtime.getProxyClient().getRequestTimeoutMillis());
        status.put("connectTimeoutMillis", runtime.getConnectTimeoutMillis());
        GatewayOptions options = runtime.getOptions();
        status.put("maxConnectionsPerEventLoop", options.maxConnectionsPerEventLoop());
        status.put("maxPendingAcquires", options.maxPendingAcquires());
        status.put("maxInflight", runtime.maxInflight());
        status.put("inflightUsed", runtime.inflightUsed());
        status.put("inboundIdleTimeoutSeconds", options.inboundIdleTimeoutSeconds());
        status.put("requestIdleTimeoutSeconds", options.requestIdleTimeoutSeconds());
        status.put("outboundIdleTimeoutSeconds", options.outboundIdleTimeoutSeconds());
        status.put("sslProvider", TlsContextFactory.activeSslProviderName());
        status.put("openSslAvailable", TlsContextFactory.isOpenSslAvailable());
        status.put("ioTransport", IoTransport.resolve(options.ioTransport()).name());
        status.put("reusePort", options.reusePort());
        status.put("tcpFastOpen", options.tcpFastOpen());
        status.put("gcCollectors", activeGcCollectors());
        return JsonCodec.toJson(status);
    }

    private static List<String> activeGcCollectors() {
        List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
        List<String> names = new ArrayList<>(beans.size());
        for (GarbageCollectorMXBean bean : beans) {
            if (bean != null && bean.getName() != null && !bean.getName().isBlank()) {
                names.add(bean.getName());
            }
        }
        return names;
    }

    static void sendJson(ChannelHandlerContext ctx, HttpResponseStatus status, String json) {
        writeJson(ctx, status, json);
    }

    static void sendText(ChannelHandlerContext ctx, HttpResponseStatus status, String text, String contentType) {
        writeText(ctx, status, text, contentType);
    }
}
