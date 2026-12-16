package com.rover.gateway.core.trace;

import com.rover.common.config.RuntimeConfigOverlayStore;
import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayRuntimeConfigApplier;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.server.GatewayRequestTracer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OtlpTraceExporterTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT_SPAN_ID = "00f067aa0ba902b7";
    private static final String SPAN_ID = "1122334455667788";

    @Test
    @SuppressWarnings("unchecked")
    void shouldExportValidOtlpJsonToLoopbackCollectorWithAuthHeaders() throws Exception {
        CopyOnWriteArrayList<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        HttpServer server = startCollectorServer(exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            received.add(new ReceivedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(body, StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            latch.countDown();
        });

        try {
            OtlpSettings settings = OtlpSettings.builder()
                    .enabled(true)
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                    .serviceName("rover-gateway-test")
                    .header("Authorization", "Bearer secret-token")
                    .batchSize(16)
                    .flushIntervalMillis(60_000L)
                    .queueCapacity(64)
                    .timeoutMillis(2_000L)
                    .build();

            try (OtlpTraceExporter exporter = new OtlpTraceExporter(settings)) {
                RequestTrace childSpan = new RequestTrace(
                        TRACE_ID,
                        SPAN_ID,
                        PARENT_SPAN_ID,
                        "GET",
                        "/api/orders",
                        "order-route",
                        "http://127.0.0.1:8081/orders",
                        200,
                        1_700_000_000_000L,
                        42L,
                        false,
                        List.of(new RequestTrace.Phase("proxy", 38L)),
                        null);
                RequestTrace rootErrorSpan = new RequestTrace(
                        TRACE_ID,
                        "aabbccddeeff0011",
                        null,
                        "POST",
                        "/api/pay",
                        "pay-route",
                        "http://127.0.0.1:8082/pay",
                        502,
                        1_700_000_001_000L,
                        120L,
                        true,
                        List.of(),
                        null);

                assertTrue(exporter.export(childSpan));
                assertTrue(exporter.export(rootErrorSpan));
                exporter.flush();

                assertTrue(latch.await(3, TimeUnit.SECONDS));
                assertEquals(2L, exporter.exportedCount());
                assertEquals(0L, exporter.droppedCount());
                assertEquals(0L, exporter.failedCount());
            }

            assertEquals(1, received.size());
            ReceivedRequest req = received.get(0);
            assertEquals("POST", req.method());
            assertEquals("/v1/traces", req.path());
            assertEquals("application/json", req.contentType());
            assertEquals("Bearer secret-token", req.authorization());

            Map<String, Object> root = JsonCodec.parseObjectMap(req.body());
            List<Map<String, Object>> resourceSpans = (List<Map<String, Object>>) root.get("resourceSpans");
            assertEquals(1, resourceSpans.size());
            Map<String, Object> resource = (Map<String, Object>) resourceSpans.get(0).get("resource");
            List<Map<String, Object>> resAttrs = (List<Map<String, Object>>) resource.get("attributes");
            assertEquals("service.name", resAttrs.get(0).get("key"));
            assertEquals("rover-gateway-test", ((Map<String, Object>) resAttrs.get(0).get("value")).get("stringValue"));

            List<Map<String, Object>> scopeSpans = (List<Map<String, Object>>) resourceSpans.get(0).get("scopeSpans");
            assertEquals(1, scopeSpans.size());
            List<Map<String, Object>> spans = (List<Map<String, Object>>) scopeSpans.get(0).get("spans");
            assertEquals(2, spans.size());

            Map<String, Object> first = spans.get(0);
            assertEquals(TRACE_ID, first.get("traceId"));
            assertEquals(SPAN_ID, first.get("spanId"));
            assertEquals(PARENT_SPAN_ID, first.get("parentSpanId"));
            assertEquals("GET /api/orders", first.get("name"));
            assertEquals(2, ((Number) first.get("kind")).intValue());
            assertEquals("1700000000000000000", first.get("startTimeUnixNano"));
            assertEquals("1700000000042000000", first.get("endTimeUnixNano"));
            assertEquals(1, ((Number) ((Map<String, Object>) first.get("status")).get("code")).intValue());

            Map<String, Object> second = spans.get(1);
            assertNull(second.get("parentSpanId"));
            assertEquals("POST /api/pay", second.get("name"));
            assertEquals(2, ((Number) ((Map<String, Object>) second.get("status")).get("code")).intValue());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFlushImmediatelyWhenBatchSizeReachedAndStopThreadOnClose() throws Exception {
        CopyOnWriteArrayList<Integer> batchSizes = new CopyOnWriteArrayList<>();
        CountDownLatch batchLatch = new CountDownLatch(1);
        HttpServer server = startCollectorServer(exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> root = JsonCodec.parseObjectMap(body);
            List<Map<String, Object>> resourceSpans = (List<Map<String, Object>>) root.get("resourceSpans");
            List<Map<String, Object>> scopeSpans = (List<Map<String, Object>>) resourceSpans.get(0).get("scopeSpans");
            List<Map<String, Object>> spans = (List<Map<String, Object>>) scopeSpans.get(0).get("spans");
            batchSizes.add(spans.size());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            batchLatch.countDown();
        });

        try {
            OtlpSettings settings = OtlpSettings.builder()
                    .enabled(true)
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                    .batchSize(4)
                    .flushIntervalMillis(60_000L)
                    .queueCapacity(32)
                    .build();

            OtlpTraceExporter exporter = new OtlpTraceExporter(settings);
            assertTrue(exporter.isWorkerAlive());
            for (int i = 0; i < 4; i++) {
                assertTrue(exporter.export(sampleTrace("/batch/" + i)));
            }
            assertTrue(batchLatch.await(3, TimeUnit.SECONDS), "Batch should flush immediately on batchSize");
            assertEquals(List.of(4), batchSizes);

            // Export 1 more span and verify close() drains it cleanly and stops worker thread
            assertTrue(exporter.export(sampleTrace("/tail")));
            exporter.close();

            assertFalse(exporter.isWorkerAlive());
            assertEquals(5L, exporter.exportedCount());
            assertFalse(exporter.export(sampleTrace("/after-close")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldDropWithoutBlockingWhenQueueIsFull() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        CountDownLatch firstRequestArrived = new CountDownLatch(1);
        HttpServer server = startCollectorServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            firstRequestArrived.countDown();
            try {
                releaseServer.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        OtlpSettings settings = OtlpSettings.builder()
                .enabled(true)
                .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                .batchSize(2)
                .flushIntervalMillis(50L)
                .queueCapacity(4)
                .timeoutMillis(500L)
                .build();

        try (OtlpTraceExporter exporter = new OtlpTraceExporter(settings)) {
            exporter.export(sampleTrace("/trigger-1"));
            exporter.export(sampleTrace("/trigger-2"));
            assertTrue(firstRequestArrived.await(3, TimeUnit.SECONDS));

            long startNanos = System.nanoTime();
            int accepted = 0;
            for (int i = 0; i < 200; i++) {
                if (exporter.export(sampleTrace("/burst/" + i))) {
                    accepted++;
                }
            }
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

            assertTrue(elapsedMillis < 500L, "export() must never block request threads, took " + elapsedMillis + "ms");
            assertTrue(exporter.droppedCount() > 0L, "Expected queue-full drops");
            assertEquals(200 - accepted, exporter.droppedCount());
            releaseServer.countDown();
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFlushPartialBatchOnFlushInterval() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        CopyOnWriteArrayList<Integer> receivedSpanCounts = new CopyOnWriteArrayList<>();
        HttpServer server = startCollectorServer(exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> root = JsonCodec.parseObjectMap(body);
            List<Map<String, Object>> resourceSpans = (List<Map<String, Object>>) root.get("resourceSpans");
            List<Map<String, Object>> scopeSpans = (List<Map<String, Object>>) resourceSpans.get(0).get("scopeSpans");
            List<Map<String, Object>> spans = (List<Map<String, Object>>) scopeSpans.get(0).get("spans");
            receivedSpanCounts.add(spans.size());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            latch.countDown();
        });

        try {
            OtlpSettings settings = OtlpSettings.builder()
                    .enabled(true)
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                    .batchSize(64)
                    .flushIntervalMillis(80L)
                    .queueCapacity(32)
                    .build();

            OtlpTraceExporter exporter = new OtlpTraceExporter(settings);
            try {
                assertTrue(exporter.export(sampleTrace("/interval-1")));
                assertTrue(exporter.export(sampleTrace("/interval-2")));
                assertTrue(latch.await(3, TimeUnit.SECONDS), "Partial batch should flush after flushIntervalMillis");
                assertEquals(List.of(2), receivedSpanCounts);
            } finally {
                exporter.close();
            }
            assertEquals(2L, exporter.exportedCount());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldNotSpawnThreadWhenDisabled() {
        try (OtlpTraceExporter exporter = new OtlpTraceExporter(OtlpSettings.defaults())) {
            assertFalse(exporter.isEnabled());
            assertFalse(exporter.isWorkerAlive());
            assertFalse(exporter.export(sampleTrace("/disabled")));
            exporter.flush();
            assertEquals(0L, exporter.droppedCount());
            assertEquals(0L, exporter.exportedCount());
        }
    }

    @Test
    void shouldHookOtlpExporterIntoGatewayRequestTracer(@TempDir Path tempDir) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        CopyOnWriteArrayList<String> payloads = new CopyOnWriteArrayList<>();
        HttpServer server = startCollectorServer(exchange -> {
            payloads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            latch.countDown();
        });

        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager(
                new GatewayRuntimeConfigApplier(),
                new RuntimeConfigOverlayStore(tempDir.resolve("gw-overlay.json")));
        GatewayRuntime runtime = new GatewayRuntime(
                0,
                List.of(),
                1000,
                3000,
                new FilterSettings(),
                DiscoverySettings.staticDefaults(),
                null,
                configManager,
                "",
                new RouteOverlayStore(tempDir.resolve("gw-routes.json")));
        try {
            runtime.getTraceSettings().setEnabled(true);
            runtime.getTraceSettings().setSampleRate(1.0);

            OtlpSettings settings = OtlpSettings.builder()
                    .enabled(true)
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                    .batchSize(1)
                    .flushIntervalMillis(1_000L)
                    .build();

            try (OtlpTraceExporter exporter = new OtlpTraceExporter(settings)) {
                GatewayRequestTracer tracer = new GatewayRequestTracer(exporter);
                DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/items");
                req.headers().set(W3cTraceContext.TRACEPARENT_HEADER,
                        "00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01");

                GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/items");
                GatewayRequestTracer.attachTraceId(req, ctx, true);
                RouteConfig route = new RouteConfig();
                route.setId("items-route");
                ctx.setRoute(route);
                ctx.setStatusCode(200);

                tracer.record(runtime, ctx);
                assertTrue(latch.await(3, TimeUnit.SECONDS));

                List<RequestTrace> traces = runtime.getTraceBuffer().snapshot();
                assertEquals(1, traces.size());
                RequestTrace recorded = traces.get(0);
                assertEquals(TRACE_ID, recorded.getTraceId());
                assertEquals(ctx.spanId(), recorded.getSpanId());
                assertEquals(PARENT_SPAN_ID, recorded.getParentSpanId());
                assertFalse(payloads.isEmpty());
                assertTrue(payloads.get(0).contains(TRACE_ID));
                assertTrue(payloads.get(0).contains(ctx.spanId()));
                assertTrue(payloads.get(0).contains(PARENT_SPAN_ID));
            }
        } finally {
            runtime.close();
            server.stop(0);
        }
    }

    @Test
    void shouldHonorW3cParentSampledFlagEvenWhenSampleRateIsZero(@TempDir Path tempDir) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        CopyOnWriteArrayList<String> payloads = new CopyOnWriteArrayList<>();
        HttpServer server = startCollectorServer(exchange -> {
            payloads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            latch.countDown();
        });

        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager(
                new GatewayRuntimeConfigApplier(),
                new RuntimeConfigOverlayStore(tempDir.resolve("parent-sampled-config.json")));
        GatewayRuntime runtime = new GatewayRuntime(
                0,
                List.of(),
                1000,
                3000,
                new FilterSettings(),
                DiscoverySettings.staticDefaults(),
                null,
                configManager,
                "",
                new RouteOverlayStore(tempDir.resolve("parent-sampled-routes.json")));
        try {
            runtime.getTraceSettings().setEnabled(true);
            runtime.getTraceSettings().setSampleRate(0.0);
            runtime.getTraceSettings().setSlowThresholdMillis(60_000L);
            OtlpSettings otlp = OtlpSettings.builder()
                    .enabled(true)
                    .endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces")
                    .batchSize(1)
                    .flushIntervalMillis(100L)
                    .build();
            try (OtlpTraceExporter exporter = new OtlpTraceExporter(otlp)) {
                DefaultFullHttpRequest unsampledReq = new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/unsampled");
                unsampledReq.headers().set(W3cTraceContext.TRACEPARENT_HEADER,
                        "00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-00");
                GatewayRequestContext unsampledCtx = new GatewayRequestContext(null, unsampledReq, "/api/unsampled");
                GatewayRequestTracer.attachTraceId(unsampledReq, unsampledCtx, true);
                unsampledCtx.setStatusCode(200);
                GatewayRequestTracer.recordIfNeeded(runtime, unsampledCtx, exporter);
                assertTrue(runtime.getTraceBuffer().snapshot().isEmpty());

                DefaultFullHttpRequest sampledReq = new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/sampled");
                sampledReq.headers().set(W3cTraceContext.TRACEPARENT_HEADER,
                        "00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01");
                GatewayRequestContext sampledCtx = new GatewayRequestContext(null, sampledReq, "/api/sampled");
                GatewayRequestTracer.attachTraceId(sampledReq, sampledCtx, true);
                sampledCtx.setStatusCode(200);
                GatewayRequestTracer.recordIfNeeded(runtime, sampledCtx, exporter);

                assertTrue(latch.await(3, TimeUnit.SECONDS));
                assertEquals(1, runtime.getTraceBuffer().snapshot().size());
                assertEquals(TRACE_ID, runtime.getTraceBuffer().snapshot().get(0).getTraceId());
                assertTrue(payloads.get(0).contains(TRACE_ID));
            }
        } finally {
            runtime.close();
            server.stop(0);
        }
    }

    private static RequestTrace sampleTrace(String path) {
        return new RequestTrace(
                W3cTraceContext.generateTraceId(),
                W3cTraceContext.generateSpanId(),
                null,
                "GET",
                path,
                "route-1",
                "http://127.0.0.1:8081" + path,
                200,
                System.currentTimeMillis(),
                5L,
                false,
                List.of(),
                null);
    }

    private static HttpServer startCollectorServer(ExchangeHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/traces", handler::handle);
        server.setExecutor(null);
        server.start();
        return server;
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private record ReceivedRequest(
            String method,
            String path,
            String contentType,
            String authorization,
            String body) {
    }
}
