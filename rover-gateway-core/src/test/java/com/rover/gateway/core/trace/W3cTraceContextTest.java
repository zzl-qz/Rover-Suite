package com.rover.gateway.core.trace;

import com.rover.common.constants.HttpConstants;
import com.rover.gateway.core.filter.AccessLogFilter;
import com.rover.gateway.core.filter.GatewayContextKeys;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.ProxyHeaderSupport;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayRequestTracer;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class W3cTraceContextTest {

    private static final String SAMPLE_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SAMPLE_SPAN_ID = "00f067aa0ba902b7";
    private static final String VALID_TRACEPARENT = "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-01";
    private static final String VALID_UNSAMPLED = "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-00";
    private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ZERO_SPAN_ID = "0000000000000000";

    @Test
    void shouldInheritValidTraceparentAndRotateSpanId() {
        W3cTraceContext ctx = W3cTraceContext.fromIncoming(VALID_TRACEPARENT, "congo=t61rcWkgMzE");

        assertTrue(ctx.isInherited());
        assertTrue(ctx.isSampled());
        assertEquals(SAMPLE_TRACE_ID, ctx.traceId());
        assertEquals(SAMPLE_SPAN_ID, ctx.parentSpanId());
        assertNotNull(ctx.spanId());
        assertEquals(16, ctx.spanId().length());
        assertNotEquals(SAMPLE_SPAN_ID, ctx.spanId());
        assertNotEquals(ZERO_SPAN_ID, ctx.spanId());
        assertEquals("01", ctx.traceFlags());
        assertEquals("congo=t61rcWkgMzE", ctx.traceState());
        assertEquals("00-" + SAMPLE_TRACE_ID + "-" + ctx.spanId() + "-01", ctx.outboundTraceparent());
        assertTrue(W3cTraceContext.isValidTraceparent(ctx.outboundTraceparent()));
    }

    @Test
    void shouldPreserveUnsampledFlags() {
        W3cTraceContext ctx = W3cTraceContext.fromIncoming(VALID_UNSAMPLED);

        assertTrue(ctx.isInherited());
        assertFalse(ctx.isSampled());
        assertEquals("00", ctx.traceFlags());
        assertTrue(ctx.outboundTraceparent().endsWith("-00"));
        assertNull(ctx.traceState());
    }

    @Test
    void shouldRejectInvalidTraceparentInputsAndGenerateFreshTrace() {
        List<String> invalidInputs = List.of(
                "",
                "   ",
                "00-" + ZERO_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID + "-" + ZERO_SPAN_ID + "-01",
                "ff-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID.toUpperCase() + "-" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID.toUpperCase() + "-01",
                "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-0F",
                "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-0g",
                "00-" + SAMPLE_TRACE_ID.substring(1) + "-" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-010",
                " 00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-01",
                "00_" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID + "_" + SAMPLE_SPAN_ID + "-01",
                "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "_01"
        );

        assertFalse(W3cTraceContext.isValidTraceparent(null));
        for (String invalid : invalidInputs) {
            assertFalse(W3cTraceContext.isValidTraceparent(invalid), "Expected invalid: " + invalid);
            W3cTraceContext fresh = W3cTraceContext.fromIncoming(invalid);
            assertFalse(fresh.isInherited(), "Expected fresh for: " + invalid);
            assertNull(fresh.parentSpanId());
            assertEquals("01", fresh.traceFlags());
            assertTrue(fresh.isSampled());
            assertEquals(32, fresh.traceId().length());
            assertEquals(16, fresh.spanId().length());
            assertNotEquals(ZERO_TRACE_ID, fresh.traceId());
            assertNotEquals(ZERO_SPAN_ID, fresh.spanId());
            assertTrue(W3cTraceContext.isValidTraceparent(fresh.outboundTraceparent()));
        }

        W3cTraceContext fromNull = W3cTraceContext.fromIncoming(null, "   ");
        assertFalse(fromNull.isInherited());
        assertNull(fromNull.parentSpanId());
        assertNull(fromNull.traceState());
        assertTrue(W3cTraceContext.isValidTraceparent(fromNull.outboundTraceparent()));
    }

    @Test
    void shouldHandleHighThroughput100kParseAndGenerate() {
        int iterations = 100_000;
        long startNanos = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            W3cTraceContext parsed = (i & 1) == 0
                    ? W3cTraceContext.fromIncoming(VALID_TRACEPARENT)
                    : W3cTraceContext.fresh();
            assertEquals(55, parsed.outboundTraceparent().length());
            assertNotEquals(ZERO_SPAN_ID, parsed.spanId());
            assertNotEquals(ZERO_TRACE_ID, parsed.traceId());
        }
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        assertTrue(elapsedMillis < 5_000L, "100k zero-regex parse/generate took too long: " + elapsedMillis + "ms");
    }

    @Test
    void shouldPropagateW3cHeadersThroughContextProxySupportTracerAndAccessLog() {
        DefaultFullHttpRequest inbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/orders/42");
        inbound.headers().set(W3cTraceContext.TRACEPARENT_HEADER, VALID_TRACEPARENT);
        inbound.headers().set(W3cTraceContext.TRACESTATE_HEADER, "rover=v1");

        GatewayRequestContext context = new GatewayRequestContext(null, inbound, "/api/orders/42");
        GatewayRequestTracer.attachTraceId(inbound, context, true);

        assertSame(context.traceContext(), context.traceContext());
        assertEquals(SAMPLE_TRACE_ID, context.traceId());
        assertEquals(SAMPLE_SPAN_ID, context.parentSpanId());
        assertNotEquals(SAMPLE_SPAN_ID, context.spanId());
        assertEquals(context.traceId(), context.getAttribute(GatewayContextKeys.TRACE_ID));
        assertEquals(context.traceId(), inbound.headers().get(HttpConstants.TRACE_ID_HEADER));
        assertEquals(context.outboundTraceparent(), inbound.headers().get(W3cTraceContext.TRACEPARENT_HEADER));

        // Netty outbound header propagation (single traceparent, no duplicates)
        DefaultHttpRequest nettyOutbound = ProxyHeaderSupport.buildOutboundRequest(
                null, inbound, URI.create("http://127.0.0.1:8081/orders/42"), 8081, context);
        assertEquals(List.of(context.outboundTraceparent()),
                nettyOutbound.headers().getAll(W3cTraceContext.TRACEPARENT_HEADER));
        assertEquals(List.of("rover=v1"),
                nettyOutbound.headers().getAll(W3cTraceContext.TRACESTATE_HEADER));

        // JDK HttpClient outbound header propagation
        HttpRequest.Builder jdkBuilder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8081/orders/42")).GET();
        ProxyHeaderSupport.copyRequestHeadersToJdk(null, inbound, jdkBuilder, context);
        HttpRequest jdkRequest = jdkBuilder.build();
        assertEquals(List.of(context.outboundTraceparent()),
                jdkRequest.headers().allValues(W3cTraceContext.TRACEPARENT_HEADER));
        assertEquals(List.of("rover=v1"),
                jdkRequest.headers().allValues(W3cTraceContext.TRACESTATE_HEADER));

        // Structured access log line includes traceId=... spanId=...
        RouteConfig route = new RouteConfig();
        route.setId("order-route");
        route.setBusinessPrefix("/api/orders");
        context.setRoute(route);
        context.setStatusCode(200);
        String logLine = AccessLogFilter.formatAccessLog(context, 12L);
        assertTrue(logLine.contains("traceId=" + context.traceId() + " spanId=" + context.spanId()),
                "Unexpected access log line: " + logLine);
    }

    @Test
    void shouldPreserveParentFlagsAndVersionNormalizationInValidatedIncoming() {
        String version01Unsampled = "01-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-02";
        assertTrue(W3cTraceContext.isValidTraceparent(version01Unsampled));
        W3cTraceContext unsampled = W3cTraceContext.fromValidatedIncoming(version01Unsampled, "vendor=abc");
        assertTrue(unsampled.isInherited());
        assertFalse(unsampled.isSampled(), "flags=02 最低采样位为 0，应视为未采样");
        assertEquals("02", unsampled.traceFlags());
        assertEquals(SAMPLE_TRACE_ID, unsampled.traceId());
        assertEquals(SAMPLE_SPAN_ID, unsampled.parentSpanId());
        assertTrue(unsampled.outboundTraceparent().startsWith("00-" + SAMPLE_TRACE_ID + "-"));
        assertTrue(unsampled.outboundTraceparent().endsWith("-02"));
        assertEquals("vendor=abc", unsampled.traceState());

        String flags03Sampled = "00-" + SAMPLE_TRACE_ID + "-" + SAMPLE_SPAN_ID + "-03";
        W3cTraceContext sampled = W3cTraceContext.fromValidatedIncoming(flags03Sampled, null);
        assertTrue(sampled.isSampled(), "flags=03 最低采样位为 1，应视为已采样");
        assertEquals("03", sampled.traceFlags());
        assertEquals(W3cTraceContext.formatTraceparent(sampled.traceId(), sampled.spanId(), "03"),
                sampled.outboundTraceparent());

        // 防御性兜底：误传非法长度给 fromValidatedIncoming 时回退生成合法新链路
        W3cTraceContext fallback = W3cTraceContext.fromValidatedIncoming("invalid", "k=v");
        assertFalse(fallback.isInherited());
        assertTrue(fallback.isSampled());
        assertEquals("01", fallback.traceFlags());
        assertTrue(W3cTraceContext.isValidTraceparent(fallback.outboundTraceparent()));
    }

    @Test
    void shouldSkipTraceCreationWhenDisabledAndNoValidIncomingHeader() {
        DefaultFullHttpRequest inbound = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/ping");
        inbound.headers().set(HttpConstants.TRACE_ID_HEADER, "legacy-id-99");
        GatewayRequestContext context = new GatewayRequestContext(null, inbound, "/api/ping");

        GatewayRequestTracer.attachTraceId(inbound, context, false);

        assertEquals("legacy-id-99", context.getAttribute(GatewayContextKeys.TRACE_ID));
        assertNull(inbound.headers().get(W3cTraceContext.TRACEPARENT_HEADER));

        // 即使 trace 关闭，携带合法入站 traceparent 时仍应继承并向下游透传
        DefaultFullHttpRequest withIncoming = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/ping");
        withIncoming.headers().set(W3cTraceContext.TRACEPARENT_HEADER, VALID_UNSAMPLED);
        GatewayRequestContext inheritedCtx = new GatewayRequestContext(null, withIncoming, "/api/ping");
        GatewayRequestTracer.attachTraceId(withIncoming, inheritedCtx, false);

        assertTrue(inheritedCtx.traceContext().isInherited());
        assertFalse(inheritedCtx.traceContext().isSampled());
        assertEquals(SAMPLE_TRACE_ID, inheritedCtx.traceId());
        assertEquals(inheritedCtx.outboundTraceparent(),
                withIncoming.headers().get(W3cTraceContext.TRACEPARENT_HEADER));
        assertTrue(inheritedCtx.outboundTraceparent().endsWith("-00"));
    }
}
