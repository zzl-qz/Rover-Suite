package com.rover.gateway.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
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
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 真实 GatewayHttpServer + 真实本地上游 HTTP Server 端到端集成测试：
 * 覆盖零插件透传、模板继承+路由覆盖+内置 SPI+自定义 Lambda 插件编排、JWT/Mock 插件、
 * 管理口热更新与回滚、以及路由级限流覆盖全局限流。
 */
class RoutePluginEndToEndTest {

    private static final String ADMIN_TOKEN = "e2e-admin-secret-token";
    private static final String JWT_SECRET = "e2e-jwt-super-secret-key-32bytes!";

    @TempDir
    Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void endToEndMultiPluginPipelineAndLiveHotReloadRollback() throws Exception {
        AtomicInteger upstreamHits = new AtomicInteger();
        HttpServer backend = startEchoBackend(upstreamHits);
        int backendPort = backend.getAddress().getPort();
        int gatewayPort = freePort();
        String baseUrl = "http://127.0.0.1:" + gatewayPort;

        Map<String, Map<String, Map<String, Object>>> pluginConfigs = buildInitialPluginConfigs();
        List<RouteConfig> routes = buildInitialRoutes(backendPort);

        DatabaseConfig tempStorage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("e2e-gateway.db").toString(), null, null, null, 1);
        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(routes)
                .pluginConfigs(pluginConfigs)
                .adminEnabled(true)
                .adminToken(ADMIN_TOKEN)
                .routeOverlayPath(tempDir.resolve("e2e-routes.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder().storage(tempStorage).build())
                .registerPlugin("tenant-tag", 250, cfg -> {
                    String tag = PluginConfigReader.requiredString(cfg, "tag");
                    return (ctx, chain) -> {
                        ctx.setRequestHeader("X-Tenant-Tag", tag);
                        return chain.doFilter(ctx);
                    };
                })
                .build();
        server.initializeManagedState();
        server.start();

        HttpClient client = newHttpClient();
        try {
            verifyZeroPluginPassThrough(client, baseUrl, upstreamHits);
            verifyMultiPluginTemplateOverrideAndCustomLambda(client, baseUrl, upstreamHits);
            verifyJwtAuthAndMockResponse(client, baseUrl, upstreamHits);
            verifyManageHotReloadRejectAndRollback(client, baseUrl, upstreamHits);
        } finally {
            server.shutdown();
            backend.stop(0);
        }
    }

    @Test
    void routeLevelRateLimitOverridesGlobalRateLimitWithoutDoubleLimiting() throws Exception {
        AtomicInteger upstreamHits = new AtomicInteger();
        HttpServer backend = startEchoBackend(upstreamHits);
        int backendPort = backend.getAddress().getPort();
        int gatewayPort = freePort();
        String baseUrl = "http://127.0.0.1:" + gatewayPort;

        RouteConfig globalRoute = route("global-limited", "/global", backendPort);
        RouteConfig routeLimited = route("route-limited", "/custom-rl", backendPort);
        routeLimited.setPlugins(Map.of(
                "rate-limit", Map.of(
                        "algorithm", "token_bucket",
                        "key", "route",
                        "permitsPerSecond", 1,
                        "burst", 3,
                        "status", 429,
                        "message", "route-limit-hit")));

        FilterSettings filterSettings = new FilterSettings();
        filterSettings.getRateLimit().setEnabled(true);
        filterSettings.getRateLimit().setAlgorithm(RateLimitSettings.TOKEN_BUCKET);
        filterSettings.getRateLimit().setKey(RateLimitSettings.PATH);
        filterSettings.getRateLimit().setPermitsPerSecond(1);
        filterSettings.getRateLimit().setBurst(1);

        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(globalRoute, routeLimited))
                .filterSettings(filterSettings)
                .routeOverlayPath(tempDir.resolve("rl-routes.overlay.json"))
                .adminEnabled(false)
                .build();
        server.start();

        HttpClient client = newHttpClient();
        try {
            // 未配路由级 rate-limit 的路由仍受全局 burst=1 保护
            HttpResponse<String> globalFirst = send(client, "GET", baseUrl + "/global/ping", Map.of(), null);
            HttpResponse<String> globalSecond = send(client, "GET", baseUrl + "/global/ping", Map.of(), null);
            assertEquals(200, globalFirst.statusCode());
            assertEquals(429, globalSecond.statusCode());

            // 配了路由级 rate-limit（burst=3）的路由自动跳过全局 burst=1，不会双重限流
            for (int i = 0; i < 3; i++) {
                HttpResponse<String> ok = send(client, "GET", baseUrl + "/custom-rl/ping", Map.of(), null);
                assertEquals(200, ok.statusCode(), "路由级 burst=3 内第 " + (i + 1) + " 次应放行");
            }
            HttpResponse<String> limited = send(client, "GET", baseUrl + "/custom-rl/ping", Map.of(), null);
            assertEquals(429, limited.statusCode());
            assertEquals("route-limit-hit", limited.body());
        } finally {
            server.shutdown();
            backend.stop(0);
        }
    }

    private void verifyZeroPluginPassThrough(HttpClient client, String baseUrl, AtomicInteger upstreamHits)
            throws Exception {
        int hitsBefore = upstreamHits.get();
        HttpResponse<String> resp = send(
                client,
                "GET",
                baseUrl + "/plain/hello?a=1",
                Map.of("X-Client-Raw", "unchanged"),
                null);
        assertEquals(200, resp.statusCode());
        assertEquals(hitsBefore + 1, upstreamHits.get());

        Map<String, Object> echo = JsonCodec.parseObjectMap(resp.body());
        assertEquals("/plain/hello?a=1", echo.get("uri"));
        assertEquals("unchanged", echo.get("X-Client-Raw"));
        assertEquals("secret-val", resp.headers().firstValue("X-Upstream-Secret").orElse(null));
        assertTrue(resp.headers().firstValue("X-Frame-Options").isEmpty());
    }

    private void verifyMultiPluginTemplateOverrideAndCustomLambda(
            HttpClient client, String baseUrl, AtomicInteger upstreamHits) throws Exception {
        // 1. CORS 预检在 key-auth 之前短路返回 204，不访问上游
        int hitsBeforePreflight = upstreamHits.get();
        HttpResponse<String> preflight = send(
                client,
                "OPTIONS",
                baseUrl + "/api/orders/123",
                Map.of(
                        "Origin", "https://app.example.com",
                        "Access-Control-Request-Method", "GET"),
                null);
        assertEquals(204, preflight.statusCode());
        assertEquals(hitsBeforePreflight, upstreamHits.get(), "CORS 预检不得穿透上游");
        assertEquals("https://app.example.com",
                preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("true",
                preflight.headers().firstValue("Access-Control-Allow-Credentials").orElse(null));

        // 2. 路由级 key-auth 覆盖了模板中的旧密钥：旧密钥被 401 拒绝
        HttpResponse<String> rejectedOldKey = send(
                client,
                "GET",
                baseUrl + "/api/orders/123",
                Map.of("X-API-Key", "old-template-key"),
                null);
        assertEquals(401, rejectedOldKey.statusCode());
        assertEquals(hitsBeforePreflight, upstreamHits.get());

        // 3. 合法请求穿越 ip-restriction -> cors -> key-auth -> tenant-tag -> header-rewrite -> response-rewrite
        HttpResponse<String> ok = send(
                client,
                "GET",
                baseUrl + "/api/orders/123?env=prod",
                Map.of(
                        "Origin", "https://app.example.com",
                        "X-API-Key", "valid-order-key",
                        "X-Remove-Me", "drop-this"),
                null);
        assertEquals(200, ok.statusCode());
        assertEquals(hitsBeforePreflight + 1, upstreamHits.get());

        Map<String, Object> echo = JsonCodec.parseObjectMap(ok.body());
        assertEquals("/v2/orders/123?env=prod", echo.get("uri"));
        assertEquals("partner-order", echo.get("X-Consumer-Id"));
        assertEquals("rover", echo.get("X-Gateway"));
        assertEquals("acme", echo.get("X-Tenant-Tag"));
        assertEquals("", echo.get("X-API-Key"), "hideCredentials=true 应剥离请求头中的 API Key");
        assertEquals("", echo.get("X-Remove-Me"), "header-rewrite remove 应移除指定请求头");

        assertEquals("DENY", ok.headers().firstValue("X-Frame-Options").orElse(null));
        assertTrue(ok.headers().firstValue("X-Upstream-Secret").isEmpty(),
                "response-rewrite remove 应移除上游敏感响应头");
        assertEquals("https://app.example.com",
                ok.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("true",
                ok.headers().firstValue("Access-Control-Allow-Credentials").orElse(null));
        assertEquals("X-Trace-Tag",
                ok.headers().firstValue("Access-Control-Expose-Headers").orElse(null));
    }

    private void verifyJwtAuthAndMockResponse(HttpClient client, String baseUrl, AtomicInteger upstreamHits)
            throws Exception {
        // 1. jwt-auth: 合法 HS256 放行并透传 sub，同时剥离 Authorization
        int hitsBeforeJwt = upstreamHits.get();
        String validToken = signHs256Jwt(
                Map.of("sub", "alice-42", "exp", Instant.now().getEpochSecond() + 300),
                JWT_SECRET);
        HttpResponse<String> jwtOk = send(
                client,
                "GET",
                baseUrl + "/api/secure/profile",
                Map.of("Authorization", "Bearer " + validToken),
                null);
        assertEquals(200, jwtOk.statusCode());
        assertEquals(hitsBeforeJwt + 1, upstreamHits.get());
        Map<String, Object> echo = JsonCodec.parseObjectMap(jwtOk.body());
        assertEquals("alice-42", echo.get("X-Jwt-User"));
        assertEquals("", echo.get("Authorization"));

        // 2. jwt-auth: 错误签名与 alg:none 均返回 401
        String badSigToken = signHs256Jwt(
                Map.of("sub", "alice-42", "exp", Instant.now().getEpochSecond() + 300),
                "wrong-secret-key-for-negative-test!");
        assertEquals(401, send(
                client,
                "GET",
                baseUrl + "/api/secure/profile",
                Map.of("Authorization", "Bearer " + badSigToken),
                null).statusCode());

        String algNoneToken = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}")
                + "."
                + base64Url("{\"sub\":\"attacker\",\"exp\":" + (Instant.now().getEpochSecond() + 300) + "}")
                + ".";
        assertEquals(401, send(
                client,
                "GET",
                baseUrl + "/api/secure/profile",
                Map.of("Authorization", "Bearer " + algNoneToken),
                null).statusCode());
        assertEquals(hitsBeforeJwt + 1, upstreamHits.get(), "非法 JWT 不得穿透上游");

        // 3. mock-response: 直接短路返回 503，完全不访问上游
        int hitsBeforeMock = upstreamHits.get();
        HttpResponse<String> mockResp = send(client, "GET", baseUrl + "/api/mock/status", Map.of(), null);
        assertEquals(503, mockResp.statusCode());
        assertEquals("{\"status\":\"maintenance\"}", mockResp.body());
        assertEquals("90", mockResp.headers().firstValue("Retry-After").orElse(null));
        assertEquals("yes", mockResp.headers().firstValue("X-Mocked").orElse(null));
        assertEquals(hitsBeforeMock, upstreamHits.get(), "mock-response 短路不得访问上游");
    }

    @SuppressWarnings("unchecked")
    private void verifyManageHotReloadRejectAndRollback(
            HttpClient client, String baseUrl, AtomicInteger upstreamHits) throws Exception {
        Map<String, String> adminHeaders = Map.of(
                HttpConstants.ADMIN_TOKEN_HEADER, ADMIN_TOKEN,
                HttpConstants.CONTENT_TYPE_HEADER, HttpConstants.MEDIA_TYPE_JSON_UTF8);

        // 1. GET /_manage/plugins（验证无 token 401、带 token 200 且包含 8 内置 + 1 自定义插件）
        assertEquals(401, send(client, "GET", baseUrl + ManageApiPaths.PLUGINS, Map.of(), null).statusCode());
        HttpResponse<String> pluginsResp = send(
                client, "GET", baseUrl + ManageApiPaths.PLUGINS, adminHeaders, null);
        assertEquals(200, pluginsResp.statusCode());
        Map<String, Object> pluginsJson = JsonCodec.parseObjectMap(pluginsResp.body());
        List<Map<String, Object>> pluginRows = (List<Map<String, Object>>) pluginsJson.get("plugins");
        assertNotNull(pluginRows);
        assertTrue(pluginRows.size() >= 9, "应包含 8 个内置 SPI 插件及自定义 tenant-tag 插件");
        assertTrue(pluginRows.stream().anyMatch(row -> "tenant-tag".equals(row.get("name"))));
        assertTrue(pluginRows.stream().anyMatch(row -> "jwt-auth".equals(row.get("name"))));

        // 2. PUT /_manage/routes/plugins（revision 0 -> 1）：给 /plain 动态挂载 mock-response
        String enableMockBody = JsonCodec.toJson(Map.of(
                "routeId", "plain-route",
                "revision", 0,
                "operationId", "op-e2e-enable-mock",
                "plugins", Map.of(
                        "mock-response", Map.of(
                                "status", 200,
                                "body", "{\"hot\":\"v1\"}"))));
        HttpResponse<String> enableResp = send(
                client, "PUT", baseUrl + ManageApiPaths.ROUTES_PLUGINS, adminHeaders, enableMockBody);
        assertEquals(200, enableResp.statusCode());
        assertEquals(1, ((Number) JsonCodec.parseObjectMap(enableResp.body()).get("revision")).intValue());

        int hitsBeforeMock = upstreamHits.get();
        HttpResponse<String> mockedPlain = send(client, "GET", baseUrl + "/plain/check", Map.of(), null);
        assertEquals(200, mockedPlain.statusCode());
        assertEquals("{\"hot\":\"v1\"}", mockedPlain.body());
        assertEquals(hitsBeforeMock, upstreamHits.get());

        // 3. PUT /_manage/routes/plugins（revision 1 -> 2）：用 _disabled: true 秒级止血停用 mock-response
        String disableMockBody = JsonCodec.toJson(Map.of(
                "routeId", "plain-route",
                "revision", 1,
                "operationId", "op-e2e-disable-mock",
                "plugins", Map.of(
                        "mock-response", Map.of(
                                RoutePluginConstants.META_DISABLED, true,
                                "status", 200,
                                "body", "{\"hot\":\"v1\"}"))));
        HttpResponse<String> disableResp = send(
                client, "PUT", baseUrl + ManageApiPaths.ROUTES_PLUGINS, adminHeaders, disableMockBody);
        assertEquals(200, disableResp.statusCode());
        assertEquals(2, ((Number) JsonCodec.parseObjectMap(disableResp.body()).get("revision")).intValue());

        HttpResponse<String> unmockedPlain = send(client, "GET", baseUrl + "/plain/check", Map.of(), null);
        assertEquals(200, unmockedPlain.statusCode());
        assertEquals(hitsBeforeMock + 1, upstreamHits.get(), "_disabled=true 后应恢复转发上游");
        assertEquals("/plain/check", JsonCodec.parseObjectMap(unmockedPlain.body()).get("uri"));

        // 4. PUT /_manage/plugin-configs：热更新模板中的 response-rewrite，立即作用于引用该模板的路由
        Map<String, Map<String, Map<String, Object>>> updatedTemplates = buildInitialPluginConfigs();
        updatedTemplates.get("base-api").put("response-rewrite", Map.of(
                "set", Map.of("X-Frame-Options", "SAMEORIGIN"),
                "remove", List.of("X-Upstream-Secret")));
        HttpResponse<String> templateResp = send(
                client,
                "PUT",
                baseUrl + ManageApiPaths.PLUGIN_CONFIGS,
                adminHeaders,
                JsonCodec.toJson(Map.of("pluginConfigs", updatedTemplates)));
        assertEquals(200, templateResp.statusCode());

        HttpResponse<String> afterTemplateUpdate = send(
                client,
                "GET",
                baseUrl + "/api/orders/456",
                Map.of("X-API-Key", "valid-order-key"),
                null);
        assertEquals(200, afterTemplateUpdate.statusCode());
        assertEquals("SAMEORIGIN", afterTemplateUpdate.headers().firstValue("X-Frame-Options").orElse(null));

        // 5. 非法插件配置与非法模板变更均返回 400，且在线流量毫发无损
        String invalidRoutePlugins = JsonCodec.toJson(Map.of(
                "routeId", "plain-route",
                "revision", 2,
                "operationId", "op-e2e-invalid",
                "plugins", Map.of("unknown-plugin", Map.of("foo", "bar"))));
        assertEquals(400, send(
                client, "PUT", baseUrl + ManageApiPaths.ROUTES_PLUGINS, adminHeaders, invalidRoutePlugins).statusCode());

        String brokenTemplate = JsonCodec.toJson(Map.of("pluginConfigs", Map.of()));
        assertEquals(400, send(
                client, "PUT", baseUrl + ManageApiPaths.PLUGIN_CONFIGS, adminHeaders, brokenTemplate).statusCode());

        HttpResponse<String> stillHealthy = send(
                client,
                "GET",
                baseUrl + "/api/orders/789",
                Map.of("X-API-Key", "valid-order-key"),
                null);
        assertEquals(200, stillHealthy.statusCode());
        assertEquals("SAMEORIGIN", stillHealthy.headers().firstValue("X-Frame-Options").orElse(null));

        // 6. POST /_manage/routes/rollback（revision 2 -> 回滚到 revision 1）：恢复 /plain 的 mock-response
        String rollbackBody = JsonCodec.toJson(Map.of(
                "revision", 2,
                "toRevision", 1,
                "operationId", "op-e2e-rollback"));
        HttpResponse<String> rollbackResp = send(
                client, "POST", baseUrl + ManageApiPaths.ROUTES_ROLLBACK, adminHeaders, rollbackBody);
        assertEquals(200, rollbackResp.statusCode());
        assertEquals(3, ((Number) JsonCodec.parseObjectMap(rollbackResp.body()).get("revision")).intValue());

        int hitsBeforeRollbackCheck = upstreamHits.get();
        HttpResponse<String> restoredMock = send(client, "GET", baseUrl + "/plain/check", Map.of(), null);
        assertEquals(200, restoredMock.statusCode());
        assertEquals("{\"hot\":\"v1\"}", restoredMock.body());
        assertEquals(hitsBeforeRollbackCheck, upstreamHits.get(), "回滚后应恢复 revision 1 的 mock-response 行为");
        assertFalse(restoredMock.body().contains("uri"));
    }

    private static Map<String, Map<String, Map<String, Object>>> buildInitialPluginConfigs() {
        Map<String, Map<String, Object>> baseBundle = new LinkedHashMap<>();
        baseBundle.put("ip-restriction", Map.of("whitelist", List.of("127.0.0.1/32", "::1/128")));
        baseBundle.put("cors", Map.of(
                "allowOrigins", List.of("https://app.example.com"),
                "allowCredentials", true,
                "exposeHeaders", "X-Trace-Tag"));
        baseBundle.put("key-auth", Map.of(
                "header", "X-API-Key",
                "keys", Map.of("old-template-key", "template-user")));
        baseBundle.put("response-rewrite", Map.of(
                "set", Map.of("X-Frame-Options", "DENY"),
                "remove", List.of("X-Upstream-Secret")));

        Map<String, Map<String, Map<String, Object>>> configs = new LinkedHashMap<>();
        configs.put("base-api", baseBundle);
        return configs;
    }

    private static List<RouteConfig> buildInitialRoutes(int backendPort) {
        RouteConfig plain = route("plain-route", "/plain", backendPort);

        RouteConfig orders = route("order-api", "/api/orders", backendPort);
        orders.setPluginConfigId("base-api");
        Map<String, Map<String, Object>> orderPlugins = new LinkedHashMap<>();
        orderPlugins.put("key-auth", Map.of(
                "header", "X-API-Key",
                "keys", Map.of("valid-order-key", "partner-order"),
                "hideCredentials", true,
                "consumerHeader", "X-Consumer-Id"));
        orderPlugins.put("tenant-tag", Map.of("tag", "acme"));
        orderPlugins.put("header-rewrite", Map.of(
                "set", Map.of("X-Gateway", "rover"),
                "remove", List.of("X-Remove-Me"),
                "regexUri", List.of("^/api/orders/(.*)$", "/v2/orders/$1")));
        orders.setPlugins(orderPlugins);

        RouteConfig secure = route("secure-api", "/api/secure", backendPort);
        secure.setPlugins(Map.of(
                "jwt-auth", Map.of(
                        "algorithm", "HS256",
                        "secret", JWT_SECRET,
                        "subjectHeader", "X-Jwt-User",
                        "hideCredentials", true)));

        RouteConfig mock = route("mock-api", "/api/mock", backendPort);
        mock.setPlugins(Map.of(
                "mock-response", Map.of(
                        "status", 503,
                        "contentType", HttpConstants.MEDIA_TYPE_JSON_UTF8,
                        "headers", Map.of("Retry-After", "90", "X-Mocked", "yes"),
                        "body", "{\"status\":\"maintenance\"}")));

        return List.of(plain, orders, secure, mock);
    }

    private static RouteConfig route(String id, String prefix, int backendPort) {
        RouteConfig cfg = new RouteConfig();
        cfg.setId(id);
        cfg.setBusinessPrefix(prefix);
        cfg.setTargetUrl("http://127.0.0.1:" + backendPort);
        return cfg;
    }

    private static HttpServer startEchoBackend(AtomicInteger hits) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            Map<String, Object> echo = new LinkedHashMap<>();
            echo.put("uri", exchange.getRequestURI().toString());
            echo.put("X-Client-Raw", firstHeaderOrEmpty(exchange, "X-Client-Raw"));
            echo.put("X-Consumer-Id", firstHeaderOrEmpty(exchange, "X-Consumer-Id"));
            echo.put("X-Gateway", firstHeaderOrEmpty(exchange, "X-Gateway"));
            echo.put("X-Tenant-Tag", firstHeaderOrEmpty(exchange, "X-Tenant-Tag"));
            echo.put("X-API-Key", firstHeaderOrEmpty(exchange, "X-API-Key"));
            echo.put("X-Remove-Me", firstHeaderOrEmpty(exchange, "X-Remove-Me"));
            echo.put("X-Jwt-User", firstHeaderOrEmpty(exchange, "X-Jwt-User"));
            echo.put("Authorization", firstHeaderOrEmpty(exchange, "Authorization"));
            byte[] payload = JsonCodec.toJson(echo).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", HttpConstants.MEDIA_TYPE_JSON_UTF8);
            exchange.getResponseHeaders().set("X-Upstream-Secret", "secret-val");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return server;
    }

    private static String firstHeaderOrEmpty(com.sun.net.httpserver.HttpExchange exchange, String name) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null ? "" : value;
    }

    private static HttpClient newHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static HttpResponse<String> send(
            HttpClient client,
            String method,
            String url,
            Map<String, String> headers,
            String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5));
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        builder.method(method, publisher);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String signHs256Jwt(Map<String, Object> claims, String secret) throws Exception {
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = base64Url(JsonCodec.toJson(claims));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        return signingInput + "." + signature;
    }

    private static String base64Url(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
