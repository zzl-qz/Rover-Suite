package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link RequestValidationPluginFactory} 单元测试与端到端集成测试：
 * 覆盖必填 Header/Query、Query 正则、递归 JSON Schema（全类型/边界/嵌套对象/数组/enum/pattern）、
 * maxBodyBytes 防大包攻击与结构化 400 JSON 违例返回。
 */
class RequestValidationPluginTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final RequestValidationPluginFactory factory = new RequestValidationPluginFactory();

    @TempDir
    Path tempDir;

    @Test
    void validatesFactoryMetadataAndRejectsInvalidSchemasAtCompileTime() {
        assertEquals("request-validation", factory.name());
        assertEquals(115, factory.defaultPriority());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "queryPatterns", Map.of("id", "[invalid-regex"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "maxBodyBytes", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "bodySchema", Map.of("type", "unknownType"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "bodySchema", Map.of("type", "string", "minLength", 10, "maxLength", 5))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "bodySchema", Map.of("type", "number", "minimum", 100, "maximum", 50))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "bodySchema", Map.of("type", "string", "pattern", "(unclosed"))));
    }

    @Test
    void validatesHeadersQueryParamsPatternsAndRecursiveJsonSchema() throws Exception {
        Map<String, Object> bodySchema = Map.of(
                "type", "object",
                "required", List.of("username", "age", "role", "tags", "active"),
                "properties", Map.of(
                        "username", Map.of("type", "string", "minLength", 3, "maxLength", 12, "pattern", "^[a-z0-9_]+$"),
                        "age", Map.of("type", "integer", "minimum", 18, "maximum", 120),
                        "score", Map.of("type", "number", "minimum", 0.0, "maximum", 100.0),
                        "role", Map.of("type", "string", "enum", List.of("admin", "member")),
                        "active", Map.of("type", "boolean"),
                        "tags", Map.of(
                                "type", "array",
                                "maxItems", 3,
                                "items", Map.of("type", "string", "minLength", 2))));

        RoutePlugin plugin = factory.create(Map.of(
                "requiredHeaders", List.of("X-Tenant-Id"),
                "requiredQueryParams", List.of("version"),
                "queryPatterns", Map.of("version", "^v[0-9]+$"),
                "maxBodyBytes", 1024,
                "bodySchema", bodySchema));

        // 1. 合法请求全部通过且 readerIndex 保持不变
        String validBody = """
                {"username":"alice_01","age":28,"score":95.5,"role":"admin","active":true,"tags":["vip","cn"]}
                """;
        InvocationResult ok = invokeFull(plugin, "/api/users?version=v2",
                Map.of("X-Tenant-Id", "t-1"), validBody);
        assertTrue(ok.passed);
        assertEquals(0, ok.readerIndexAfter);

        // 2. 多字段违例 -> 返回结构化 400 JSON 列出全部违例字段
        String badBody = """
                {"username":"A!","age":15,"score":101.2,"role":"guest","active":"yes","tags":["x","ok","y","z"]}
                """;
        InvocationResult fail = invokeFull(plugin, "/api/users?version=abc", Map.of(), badBody);
        assertFalse(fail.passed);
        assertEquals(400, fail.status);
        JsonNode root = MAPPER.readTree(fail.responseBody);
        assertEquals("request_validation_failed", root.get("error").asText());
        String violationsText = root.get("violations").toString();
        assertTrue(violationsText.contains("header:X-Tenant-Id"));
        assertTrue(violationsText.contains("query:version"));
        assertTrue(violationsText.contains("$.username"));
        assertTrue(violationsText.contains("$.age"));
        assertTrue(violationsText.contains("$.score"));
        assertTrue(violationsText.contains("$.role"));
        assertTrue(violationsText.contains("$.active"));
        assertTrue(violationsText.contains("$.tags"));
        assertTrue(violationsText.contains("$.tags[0]"));

        // 3. integer 字段拒绝浮点数
        String floatForInt = """
                {"username":"alice_01","age":28.5,"role":"admin","active":true,"tags":["vip"]}
                """;
        InvocationResult floatFail = invokeFull(plugin, "/api/users?version=v1",
                Map.of("X-Tenant-Id", "t-1"), floatForInt);
        assertFalse(floatFail.passed);
        assertEquals(400, floatFail.status);
        assertTrue(floatFail.responseBody.contains("$.age"));

        // 4. 非法 JSON 正文 -> 400
        InvocationResult badJson = invokeFull(plugin, "/api/users?version=v1",
                Map.of("X-Tenant-Id", "t-1"), "{not-valid-json");
        assertFalse(badJson.passed);
        assertEquals(400, badJson.status);
        assertTrue(badJson.responseBody.contains("invalid JSON"));

        // 5. 超 maxBodyBytes -> 400
        String oversized = "{\"username\":\"" + "a".repeat(1200) + "\"}";
        InvocationResult tooBig = invokeFull(plugin, "/api/users?version=v1",
                Map.of("X-Tenant-Id", "t-1"), oversized);
        assertFalse(tooBig.passed);
        assertEquals(400, tooBig.status);
        assertTrue(tooBig.responseBody.contains("maxBodyBytes"));
    }

    @Test
    void endToEndGatewayValidatesStreamingHttpPostJsonBody() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/validate", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, reqBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reqBytes);
            }
        });
        upstream.start();

        int gatewayPort = freePort();
        RouteConfig route = new RouteConfig();
        route.setId("val-e2e");
        route.setBusinessPrefix("/validate");
        route.setTargetUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        Map<String, Object> pluginCfg = new LinkedHashMap<>();
        pluginCfg.put("requiredHeaders", List.of("X-Client"));
        pluginCfg.put("maxBodyBytes", 4096);
        pluginCfg.put("bodySchema", Map.of(
                "type", "object",
                "required", List.of("orderId"),
                "properties", Map.of("orderId", Map.of("type", "integer", "minimum", 1))));
        route.setPlugins(Map.of("request-validation", pluginCfg));

        DatabaseConfig storage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("val-e2e.db").toString(), null, null, null, 1);
        GatewayHttpServer gateway = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .adminEnabled(false)
                .dispatchOnEventLoop(true)
                .routeOverlayPath(tempDir.resolve("val-routes.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder().storage(storage).build())
                .build();
        try {
            gateway.start();
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            URI uri = URI.create("http://127.0.0.1:" + gatewayPort + "/validate/order");

            HttpResponse<String> bad = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("X-Client", "web")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"orderId\":0}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, bad.statusCode());
            assertTrue(bad.body().contains("$.orderId"));

            HttpResponse<String> ok = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("X-Client", "web")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"orderId\":42}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertEquals("{\"orderId\":42}", ok.body());
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void validatesStreamingBodyThroughInboundBodyPipeAndPreservesReplayability() throws Exception {
        RoutePlugin plugin = factory.create(Map.of(
                "bodySchema", Map.of(
                        "type", "object",
                        "required", List.of("name", "age"),
                        "properties", Map.of(
                                "name", Map.of("type", "string", "minLength", 2),
                                "age", Map.of("type", "integer", "minimum", 18)))));

        // Invalid streaming body (chunks arrive asynchronously via InboundBodyPipe)
        EmbeddedChannel badCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            byte[] badBytes = "{\"name\":\"a\",\"age\":12}".getBytes(StandardCharsets.UTF_8);
            DefaultHttpRequest badReq = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/users");
            badReq.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            badReq.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, badBytes.length);
            GatewayRequestContext gw = new GatewayRequestContext(badCh.pipeline().lastContext(), badReq, "/users");
            AtomicBoolean passed = new AtomicBoolean();
            CompletableFuture<Void> future = plugin.execute(gw, c -> {
                passed.set(true);
                return CompletableFuture.completedFuture(null);
            });
            assertFalse(future.isDone());
            gw.getBodyPipe().offer(new DefaultLastHttpContent(
                    Unpooled.wrappedBuffer(badBytes), EmptyHttpHeaders.INSTANCE));
            future.join();
            badCh.runPendingTasks();
            assertFalse(passed.get());
            FullHttpResponse resp = badCh.readOutbound();
            assertNotNull(resp);
            try {
                assertEquals(400, resp.status().code());
                JsonNode root = MAPPER.readTree(resp.content().toString(StandardCharsets.UTF_8));
                assertEquals(2, root.get("violations").size());
            } finally {
                resp.release();
            }
        } finally {
            badCh.finishAndReleaseAll();
        }

        // Valid streaming body (body already offered before execute, matching bizGroup async dispatch)
        EmbeddedChannel okCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            byte[] okBytes = "{\"name\":\"rover\",\"age\":25}".getBytes(StandardCharsets.UTF_8);
            DefaultHttpRequest okReq = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/users");
            okReq.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            okReq.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, okBytes.length);
            GatewayRequestContext gw = new GatewayRequestContext(okCh.pipeline().lastContext(), okReq, "/users");
            gw.getBodyPipe().offer(new DefaultLastHttpContent(
                    Unpooled.wrappedBuffer(okBytes), EmptyHttpHeaders.INSTANCE));
            AtomicBoolean passed = new AtomicBoolean();
            plugin.execute(gw, c -> {
                passed.set(true);
                return CompletableFuture.completedFuture(null);
            }).join();
            assertTrue(passed.get());
            assertEquals("{\"name\":\"rover\",\"age\":25}",
                    new String(gw.getBodyPipe().collectBytes().join(), StandardCharsets.UTF_8));
        } finally {
            okCh.finishAndReleaseAll();
        }
    }

    private record InvocationResult(boolean passed, int status, String responseBody, int readerIndexAfter) {
    }

    private static InvocationResult invokeFull(
            RoutePlugin plugin, String uri, Map<String, String> headers, String body) {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, uri, Unpooled.wrappedBuffer(bytes));
            req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            req.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            headers.forEach((k, v) -> req.headers().set(k, v));

            GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), req, uri);
            AtomicBoolean passed = new AtomicBoolean();
            plugin.execute(gw, c -> {
                passed.set(true);
                return CompletableFuture.completedFuture(null);
            }).join();
            ch.runPendingTasks();

            int readerIndexAfter = req.content().readerIndex();
            req.release();
            if (passed.get()) {
                return new InvocationResult(true, 200, "", readerIndexAfter);
            }
            FullHttpResponse resp = ch.readOutbound();
            assertNotNull(resp);
            try {
                return new InvocationResult(
                        false,
                        resp.status().code(),
                        resp.content().toString(StandardCharsets.UTF_8),
                        readerIndexAfter);
            } finally {
                resp.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
