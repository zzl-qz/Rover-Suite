package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.filter.GatewayContextKeys;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.trace.RequestTrace;
import com.rover.gateway.core.trace.TracePhase;
import com.rover.gateway.core.trace.TraceSettings;
import io.netty.handler.codec.http.HttpRequest;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import lombok.extern.slf4j.Slf4j;

/** 入站请求的 TraceId 注入与结束采样落盘助手。 */
@Slf4j
final class GatewayRequestTracer {

    private GatewayRequestTracer() {
    }

    static void attachTraceId(HttpRequest request, GatewayRequestContext context, boolean enabled) {
        String traceId = request.headers().get(HttpConstants.TRACE_ID_HEADER);
        if (traceId != null && !traceId.isBlank()) {
            context.setAttribute(GatewayContextKeys.TRACE_ID, traceId);
            return;
        }
        if (!enabled) {
            return;
        }
        traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        request.headers().set(HttpConstants.TRACE_ID_HEADER, traceId);
        context.setAttribute(GatewayContextKeys.TRACE_ID, traceId);
    }

    static void recordIfNeeded(GatewayRuntime runtime, GatewayRequestContext context) {
        TraceSettings settings = runtime.getTraceSettings();
        if (!settings.isEnabled()) {
            return;
        }
        long totalNanos = System.nanoTime() - context.getStartNanos();
        long totalCostMs = totalNanos / 1_000_000;
        long writeNanos = Math.max(0, totalNanos - context.phaseCostSumNanos());
        context.markPhase(TracePhase.WRITE.phaseName(), writeNanos);

        boolean slow = totalCostMs >= settings.getSlowThresholdMillis();
        boolean sampled = settings.getSampleRate() > 0
                && ThreadLocalRandom.current().nextDouble() < settings.getSampleRate();
        if (!slow && !sampled) {
            return;
        }

        try {
            String traceId = String.valueOf(context.getAttribute(GatewayContextKeys.TRACE_ID));
            RouteConfig route = context.getRoute();
            RequestTrace trace = new RequestTrace(
                    traceId,
                    context.getRequest().method().name(),
                    context.getRequestPath(),
                    route == null ? null : route.getId(),
                    HttpProxyClient.redactTargetUrl(context.getTargetUrl()),
                    context.getStatusCode() == null ? 500 : context.getStatusCode(),
                    context.getStartMillis(),
                    totalCostMs,
                    slow,
                    context.phaseCostsMillis(),
                    context.responseObservation());
            runtime.getTraceBuffer().append(trace);
        } catch (Exception err) {
            log.warn("Trace record failed, ignore to protect request path", err);
        }
    }
}
