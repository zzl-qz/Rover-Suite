package com.rover.gateway.core.server;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.filter.GatewayContextKeys;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.trace.OtlpTraceExporter;
import com.rover.gateway.core.trace.RequestTrace;
import com.rover.gateway.core.trace.TracePhase;
import com.rover.gateway.core.trace.TraceSettings;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.AsciiString;
import java.util.concurrent.ThreadLocalRandom;
import lombok.extern.slf4j.Slf4j;

/** 入站请求的 W3C Trace Context 注入、结束采样落盘与可选 OTLP 异步导出助手。 */
@Slf4j
public final class GatewayRequestTracer {

    private static final int DEFAULT_INTERNAL_ERROR_STATUS = 500;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final AsciiString TRACEPARENT_HEADER = AsciiString.cached(W3cTraceContext.TRACEPARENT_HEADER);
    private static final AsciiString TRACESTATE_HEADER = AsciiString.cached(W3cTraceContext.TRACESTATE_HEADER);
    private static final AsciiString LEGACY_TRACE_ID_HEADER = AsciiString.cached(HttpConstants.TRACE_ID_HEADER);

    private static volatile OtlpTraceExporter defaultOtlpExporter;

    private final OtlpTraceExporter otlpExporter;

    /** 默认构造：仅写入本地 {@code TraceBuffer}（可选回退到静态默认 OTLP 导出器）。 */
    public GatewayRequestTracer() {
        this(null);
    }

    /** 注入可选 {@link OtlpTraceExporter} 的构造重载。 */
    public GatewayRequestTracer(OtlpTraceExporter otlpExporter) {
        this.otlpExporter = otlpExporter;
    }

    /** 注册全局默认 OTLP 导出器（静态 {@link #recordIfNeeded(GatewayRuntime, GatewayRequestContext)} 自动消费）。 */
    public static void setDefaultOtlpExporter(OtlpTraceExporter exporter) {
        defaultOtlpExporter = exporter;
    }

    public static OtlpTraceExporter getDefaultOtlpExporter() {
        return defaultOtlpExporter;
    }

    /**
     * 在请求入口解析/生成 W3C Trace Context，并更新入站头上的出站 {@code traceparent} 与兼容 {@code X-Rover-Trace-Id}。
     */
    public static void attachTraceId(HttpRequest request, GatewayRequestContext context, boolean enabled) {
        HttpHeaders headers = request.headers();
        String incomingTraceparent = headers.get(TRACEPARENT_HEADER);
        boolean hasValidIncoming = W3cTraceContext.isValidTraceparent(incomingTraceparent);
        if (!enabled && !hasValidIncoming) {
            String legacyTraceId = headers.get(LEGACY_TRACE_ID_HEADER);
            if (legacyTraceId != null && !legacyTraceId.isBlank()) {
                context.setAttribute(GatewayContextKeys.TRACE_ID, legacyTraceId);
            }
            return;
        }
        String incomingTracestate = headers.get(TRACESTATE_HEADER);
        W3cTraceContext traceContext = hasValidIncoming
                ? W3cTraceContext.fromValidatedIncoming(incomingTraceparent, incomingTracestate)
                : W3cTraceContext.fresh(incomingTracestate);
        context.setTraceContext(traceContext);
        headers.set(TRACEPARENT_HEADER, traceContext.outboundTraceparent());
        String traceId = traceContext.traceId();
        String existingHeader = headers.get(LEGACY_TRACE_ID_HEADER);
        if (existingHeader == null || existingHeader.isBlank()) {
            headers.set(LEGACY_TRACE_ID_HEADER, traceId);
        }
        context.setAttribute(GatewayContextKeys.TRACE_ID, traceId);
    }

    /** 实例方式记录采样 Trace，并在配置了导出器时非阻塞投递至 OTLP。 */
    public void record(GatewayRuntime runtime, GatewayRequestContext context) {
        OtlpTraceExporter exporter = otlpExporter != null ? otlpExporter : defaultOtlpExporter;
        recordIfNeeded(runtime, context, exporter);
    }

    /** 兼容既有静态入口：记录采样 Trace 并投递到已注册的默认 OTLP 导出器（若有）。 */
    public static void recordIfNeeded(GatewayRuntime runtime, GatewayRequestContext context) {
        recordIfNeeded(runtime, context, defaultOtlpExporter);
    }

    /** 记录采样 Trace 到本地环形缓冲，并可选非阻塞投递至指定 {@link OtlpTraceExporter}。 */
    public static void recordIfNeeded(
            GatewayRuntime runtime,
            GatewayRequestContext context,
            OtlpTraceExporter exporter) {
        TraceSettings settings = runtime.getTraceSettings();
        if (!settings.isEnabled()) {
            return;
        }
        long totalNanos = System.nanoTime() - context.getStartNanos();
        long totalCostMs = totalNanos / NANOS_PER_MILLI;
        boolean slow = totalCostMs >= settings.getSlowThresholdMillis();
        W3cTraceContext traceContext = context.traceContext();
        boolean parentSampled = traceContext.isInherited() && traceContext.isSampled();
        double sampleRate = settings.getSampleRate();
        boolean sampled = parentSampled || (sampleRate > 0.0
                && ThreadLocalRandom.current().nextDouble() < sampleRate);
        if (!slow && !sampled) {
            return;
        }
        long writeNanos = Math.max(0L, totalNanos - context.phaseCostSumNanos());
        context.markPhase(TracePhase.WRITE.phaseName(), writeNanos);

        try {
            RouteConfig route = context.getRoute();
            RequestTrace trace = new RequestTrace(
                    traceContext.traceId(),
                    traceContext.spanId(),
                    traceContext.parentSpanId(),
                    context.getRequest().method().name(),
                    context.getRequestPath(),
                    route == null ? null : route.getId(),
                    HttpProxyClient.redactTargetUrl(context.getTargetUrl()),
                    context.getStatusCode() == null ? DEFAULT_INTERNAL_ERROR_STATUS : context.getStatusCode(),
                    context.getStartMillis(),
                    totalCostMs,
                    slow,
                    context.phaseCostsMillis(),
                    context.responseObservation());
            runtime.getTraceBuffer().append(trace);
            if (exporter != null && exporter.isEnabled()) {
                exporter.export(trace);
            }
        } catch (Exception err) {
            log.warn("Trace record failed, ignore to protect request path", err);
        }
    }
}
