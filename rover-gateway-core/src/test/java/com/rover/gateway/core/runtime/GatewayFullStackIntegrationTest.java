package com.rover.gateway.core.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.rover.gateway.core.trace.OtlpSettings;
import com.rover.gateway.core.trace.W3cTraceContext;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 跨支柱端到端联调集成测试：在单一真实 {@link GatewayHttpServer} 实例中同时验证
 * Radix 参数路由 + 方法约束 + WAF SQLi 防护 + W3C traceparent 透传与 OTLP 异步导出
 * + 非阻塞故障注入延迟 + Kubernetes /healthz & /readyz 探针摘流。
 */
class GatewayFullStackIntegrationTest {

    private static final String INCOMING_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String INCOMING_PARENT_SPAN_ID = "00f067aa0ba902b7";
    private static final String INCOMING_TRACEPARENT = "00-" + INCOMING_TRACE_ID + "-" + INCOMING_PARENT_SPAN_ID + "-01";
    private static final String INCOMING_TRACESTATE = "rover=fullstack";

    @TempDir
    Path tempDir;

    @Test
    void singleLiveGatewayVerifiesRadixWafW3cOtlpFaultInjectionAndK8sProbes() throws Exception {
        AtomicInteger upstreamHits = new AtomicInteger();
        AtomicReference<String> observedPath = new AtomicReference<>();
        AtomicReference<String> observedTraceparent = new AtomicReference<>();
        AtomicReference<String> observedTracestate = new AtomicReference<>();
        List<String> otlpPayloads = new CopyOnWriteArrayList<>();

        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/api/users/", exchange -> {
            upstreamHits.incrementAndGet();
            observedPath.set(exchange.getRequestURI().getPath());
            observedTraceparent.set(exchange.getRequestHeaders().getFirst(W3cTraceContext.TRACEPARENT_HEADER));
            observedTracestate.set(exchange.getRequestHeaders().getFirst(W3cTraceContext.TRACESTATE_HEADER));
            byte[] body = ("{\"userPath\":\"" + exchange.getRequestURI().getPath() + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        upstream.start();

        HttpServer otlpCollector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        otlpCollector.createContext("/v1/traces", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            otlpPayloads.add(new String(body, StandardCharsets.UTF_8));
            byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        otlpCollector.start();

        int gatewayPort = findFreePort();
        int upstreamPort = upstream.getAddress().getPort();
        int otlpPort = otlpCollector.getAddress().getPort();

        RouteConfig route = new RouteConfig();
        route.setId("users-get-fullstack");
        route.setBusinessPrefix("/api/users/:id");
        route.setMethods(List.of("GET"));
        route.setTargetUrl("http://127.0.0.1:" + upstreamPort);
        Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();
        plugins.put("waf", Map.of(
                "mode", "block",
                "rulesets", List.of("sqli", "xss"),
                "status", 403,
                "message", "Blocked by WAF"));
        plugins.put("fault-injection", Map.of(
                "delay", Map.of("durationMillis", 80, "percentage", 100.0),
                "headerMatch", Map.of("name", "X-Inject-Delay", "value", "true")));
        route.setPlugins(plugins);

        OtlpSettings otlpSettings = OtlpSettings.builder()
                .enabled(true)
                .endpoint("http://127.0.0.1:" + otlpPort + "/v1/traces")
                .serviceName("rover-fullstack-test")
                .batchSize(1)
                .flushIntervalMillis(100L)
                .timeoutMillis(2_000L)
                .build();

        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routes(List.of(route))
                .traceEnabled(true)
                .traceSampleRate(1.0)
                .otlp(otlpSettings)
                .routeOverlayPath(tempDir.resolve("fullstack-routes.json"))
                .build();

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        server.start();
        try {
            // 1. K8s 探针：初始 /healthz=200 UP，/readyz=200 READY
            HttpResponse<String> healthz = sendGet(client, gatewayPort, "/healthz", Map.of());
            assertEquals(200, healthz.statusCode());
            assertEquals("{\"status\":\"UP\"}", healthz.body());
            HttpResponse<String> readyz = sendGet(client, gatewayPort, "/readyz", Map.of());
            assertEquals(200, readyz.statusCode());
            assertEquals("{\"status\":\"READY\"}", readyz.body());

            // 2. Radix 方法约束：POST /api/users/42 不匹配 GET 路由 -> 404，上游零命中
            HttpRequest postReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + gatewayPort + "/api/users/42"))
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> postResp = client.send(postReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(404, postResp.statusCode());
            assertEquals(0, upstreamHits.get());

            // 3. WAF 插件拦截 SQLi 攻击 -> 403，上游零命中
            String sqliQuery = URLEncoder.encode("' UNION SELECT * FROM users--", StandardCharsets.UTF_8);
            HttpResponse<String> sqliResp = sendGet(client, gatewayPort, "/api/users/42?q=" + sqliQuery, Map.of());
            assertEquals(403, sqliResp.statusCode());
            assertEquals(0, upstreamHits.get());

            // 4. 干净请求命中 Radix 参数路由 + 透传 W3C traceparent（继承 traceId + 生成新 spanId）+ tracestate
            HttpResponse<String> cleanResp = sendGet(client, gatewayPort, "/api/users/42", Map.of(
                    W3cTraceContext.TRACEPARENT_HEADER, INCOMING_TRACEPARENT,
                    W3cTraceContext.TRACESTATE_HEADER, INCOMING_TRACESTATE));
            assertEquals(200, cleanResp.statusCode());
            assertTrue(cleanResp.body().contains("/api/users/42"));
            assertEquals(1, upstreamHits.get());
            assertEquals("/api/users/42", observedPath.get());

            String forwardedTraceparent = observedTraceparent.get();
            assertNotNull(forwardedTraceparent, "上游必须收到转发的 W3C traceparent");
            assertTrue(W3cTraceContext.isValidTraceparent(forwardedTraceparent));
            String[] parts = forwardedTraceparent.split("-");
            assertEquals("00", parts[0]);
            assertEquals(INCOMING_TRACE_ID, parts[1], "traceId 必须继承入站 W3C 链路");
            assertNotEquals(INCOMING_PARENT_SPAN_ID, parts[2], "网关跳必须生成新的 spanId");
            assertEquals("01", parts[3]);
            assertEquals(INCOMING_TRACESTATE, observedTracestate.get(), "tracestate 必须原样透传");

            // 5. 非阻塞 fault-injection 延迟：携带 X-Inject-Delay: true 时延迟注入生效且正常到达上游
            long delayStartNanos = System.nanoTime();
            HttpResponse<String> delayedResp = sendGet(client, gatewayPort, "/api/users/99", Map.of(
                    "X-Inject-Delay", "true"));
            long delayElapsedMillis = (System.nanoTime() - delayStartNanos) / 1_000_000L;
            assertEquals(200, delayedResp.statusCode());
            assertTrue(delayedResp.body().contains("/api/users/99"));
            assertTrue(delayElapsedMillis >= 65L,
                    "fault-injection 延迟未生效，实测耗时=" + delayElapsedMillis + "ms");
            assertEquals(2, upstreamHits.get());

            // 6. 异步 OTLP 导出器应将携带继承 traceId 的 Span 上报至采集端
            server.getRuntime().getOtlpExporter().flush();
            long deadline = System.currentTimeMillis() + 3_000L;
            while (System.currentTimeMillis() < deadline
                    && otlpPayloads.stream().noneMatch(p -> p.contains(INCOMING_TRACE_ID))) {
                Thread.sleep(25L);
            }
            assertTrue(
                    otlpPayloads.stream().anyMatch(p -> p.contains(INCOMING_TRACE_ID)),
                    "OTLP 导出器应异步上报包含继承 traceId 的 Span");

            // 7. K8s 优雅摘流：beginDrain() 后 /readyz 立刻返回 503 DRAINING，/healthz 维持 200 UP
            server.getRuntime().beginDrain();
            HttpResponse<String> healthzAfterDrain = sendGet(client, gatewayPort, "/healthz", Map.of());
            assertEquals(200, healthzAfterDrain.statusCode());
            assertEquals("{\"status\":\"UP\"}", healthzAfterDrain.body());
            HttpResponse<String> readyzAfterDrain = sendGet(client, gatewayPort, "/readyz", Map.of());
            assertEquals(503, readyzAfterDrain.statusCode());
            assertEquals("{\"status\":\"DRAINING\"}", readyzAfterDrain.body());
        } finally {
            server.shutdown();
            upstream.stop(0);
            otlpCollector.stop(0);
        }
    }

    private static HttpResponse<String> sendGet(
            HttpClient client, int port, String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3))
                .GET();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
