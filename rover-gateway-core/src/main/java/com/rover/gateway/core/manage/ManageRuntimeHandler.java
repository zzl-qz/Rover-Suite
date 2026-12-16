package com.rover.gateway.core.manage;

import com.rover.common.config.ConfigValues;
import com.rover.common.constants.HttpConstants;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.constants.RoverComponent;
import com.rover.common.json.JsonCodec;
import com.rover.common.security.StrictSecurity;
import com.rover.common.security.TokenAuth;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.discovery.ServiceDiscoveryStatus;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.discovery.NameserverServiceDiscovery;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.trace.RequestTrace;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 处理 Gateway 只读运行态端点：status、metrics、prometheus、traces、discovery snapshot。 */
final class ManageRuntimeHandler {

    private static final String PARAM_FROM_MILLIS = "fromMillis";
    private static final String PARAM_TO_MILLIS = "toMillis";

    private final GatewayRuntime runtime;

    ManageRuntimeHandler(GatewayRuntime runtime) {
        this.runtime = runtime;
    }

    void handleStatus(ChannelHandlerContext ctx) {
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, statusJson());
    }

    void handleMetricsLive(ChannelHandlerContext ctx, FullHttpRequest request) {
        QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
        int range = ManageApiPaths.clampLiveRange(
                ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_RANGE));
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, runtime.getMetricsRegistry().liveJson(range));
    }

    void handleMetrics(ChannelHandlerContext ctx) {
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, runtime.getMetricsRegistry().snapshotJson());
    }

    void handleMetricsRoutes(ChannelHandlerContext ctx, FullHttpRequest request) {
        QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
        String routeId = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_ROUTE_ID);
        int range = ManageApiPaths.clampLiveRange(
                ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_RANGE));
        String from = ManageRequestSupport.firstQuery(decoder, PARAM_FROM_MILLIS);
        String to = ManageRequestSupport.firstQuery(decoder, PARAM_TO_MILLIS);
        if (from != null || to != null) {
            try {
                if (from == null || to == null || routeId == null || routeId.isBlank()) {
                    throw new IllegalArgumentException();
                }
                String payload = runtime.getMetricsRegistry()
                        .routeWindowJson(routeId, Long.parseLong(from), Long.parseLong(to));
                GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, payload);
            } catch (IllegalArgumentException ex) {
                GatewayManageApi.sendJson(ctx, HttpResponseStatus.BAD_REQUEST,
                        "{\"error\":\"invalid final-response window\"}");
            }
            return;
        }
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK,
                runtime.getMetricsRegistry().routeMetricsJson(routeId, range));
    }

    void handleMetricsSelfcheck(ChannelHandlerContext ctx) {
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, runtime.getMetricsRegistry().selfcheckJson());
    }

    void handlePrometheus(ChannelHandlerContext ctx) {
        GatewayManageApi.sendText(ctx, HttpResponseStatus.OK,
                runtime.getMetricsRegistry().prometheusText(),
                HttpConstants.MEDIA_TYPE_PROMETHEUS);
    }

    void handleTraces(ChannelHandlerContext ctx, FullHttpRequest request) {
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, tracesJson(request));
    }

    void handleDiscoverySnapshot(ChannelHandlerContext ctx) {
        GatewayManageApi.sendJson(ctx, HttpResponseStatus.OK, discoverySnapshotJson());
    }

    /** 组装 GET /_manage/status 的 JSON 内容。 */
    private String statusJson() {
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
        return JsonCodec.toJson(status);
    }

    /** 组装 GET /_manage/traces 的 JSON：支持按 traceId / path / slow / error 过滤。 */
    private String tracesJson(FullHttpRequest request) {
        QueryStringDecoder decoder = new QueryStringDecoder(request.uri());
        String traceIdFilter = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_TRACE_ID);
        String pathFilter = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_PATH);
        String slowFilter = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_SLOW);
        String errorFilter = ManageRequestSupport.firstQuery(decoder, ManageApiPaths.PARAM_ERROR);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("enabled", runtime.getTraceSettings().isEnabled());
        resp.put("slowThresholdMillis", runtime.getTraceSettings().getSlowThresholdMillis());
        resp.put("sampleRate", runtime.getTraceSettings().getSampleRate());
        resp.put("capacity", runtime.getTraceBuffer().capacity());
        resp.put("count", runtime.getTraceBuffer().size());
        resp.put("observedAtMillis", System.currentTimeMillis());
        resp.put("collectionStartedAtMillis", runtime.getTraceBuffer().startedAtMillis());
        resp.put("overwritten", runtime.getTraceBuffer().overwritten());
        resp.put("samplingMode", "RANDOM_PLUS_SLOW");

        List<Map<String, Object>> rows = new ArrayList<>();
        for (RequestTrace trace : runtime.getTraceBuffer().snapshot()) {
            if (!matchesTraceFilters(trace, traceIdFilter, pathFilter, slowFilter, errorFilter)) {
                continue;
            }
            rows.add(traceRow(trace));
        }
        resp.put("traces", rows);
        return JsonCodec.toJson(resp);
    }

    private static boolean matchesTraceFilters(RequestTrace trace, String traceIdFilter,
                                               String pathFilter, String slowFilter, String errorFilter) {
        if (traceIdFilter != null && !traceIdFilter.isBlank()
                && !traceIdFilter.equals(trace.getTraceId())) {
            return false;
        }
        if (pathFilter != null && !pathFilter.isBlank()
                && trace.getPath() != null
                && !trace.getPath().contains(pathFilter)) {
            return false;
        }
        if (slowFilter != null && !ConfigValues.FALSE.equalsIgnoreCase(slowFilter)
                && !trace.isSlow()) {
            return false;
        }
        if (errorFilter != null && !ConfigValues.FALSE.equalsIgnoreCase(errorFilter)
                && trace.getStatusCode() < 500) {
            return false;
        }
        return true;
    }

    /** 单条 trace 的 JSON 行。 */
    private static Map<String, Object> traceRow(RequestTrace trace) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("traceId", trace.getTraceId());
        row.put("method", trace.getMethod());
        row.put("path", trace.getPath());
        row.put("routeId", ManageRequestSupport.nullToEmpty(trace.getRouteId()));
        row.put("targetUrl", ManageRequestSupport.nullToEmpty(trace.getTargetUrl()));
        row.put("statusCode", trace.getStatusCode());
        row.put("startMillis", trace.getStartMillis());
        row.put("totalCostMs", trace.getTotalCostMs());
        row.put("slow", trace.isSlow());
        row.put("observation", trace.getObservation());
        List<Map<String, Object>> phases = new ArrayList<>();
        for (RequestTrace.Phase phase : trace.getPhases()) {
            Map<String, Object> phaseRow = new LinkedHashMap<>();
            phaseRow.put("name", phase.getName());
            phaseRow.put("costMs", phase.getCostMs());
            phases.add(phaseRow);
        }
        row.put("phases", phases);
        return row;
    }

    /**
     * 组装网关发现快照，包含服务分组、缓存版本与实例数。
     * 非动态发现或无客户端时返回 supported=false 和空列表。
     */
    private String discoverySnapshotJson() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("discoveryType", runtime.getDiscoveryType().name());
        ServiceDiscovery discovery = runtime.getServiceDiscovery();
        if (!(discovery instanceof NameserverServiceDiscovery nameserver)) {
            resp.put("supported", false);
            resp.put("subscribeCount", 0);
            resp.put("subscriptions", List.of());
            return JsonCodec.toJson(resp);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (NameserverServiceDiscovery.SubscriptionView view : nameserver.subscriptions()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serviceName", view.serviceName());
            row.put("group", ManageRequestSupport.nullToEmpty(view.group()));
            row.put("revision", view.revision());
            row.put("epoch", ManageRequestSupport.nullToEmpty(view.epoch()));
            row.put("instanceCount", view.instanceCount());
            row.put("healthyCount", view.healthyCount());
            rows.add(row);
        }
        resp.put("supported", true);
        resp.put("subscribeCount", rows.size());
        resp.put("subscriptions", rows);
        return JsonCodec.toJson(resp);
    }
}
