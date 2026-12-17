package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** 验证 header-rewrite、response-rewrite、SPI 自动发现以及 10 万次热路径性能基线。 */
class RewriteSpiAndBenchmarkTest {

    private static final int BENCHMARK_ITERATIONS = 100_000;
    private static final long MAX_ELAPSED_MILLIS = 1_000L;

    @Test
    void headerRewriteMutatesHeadersPrefixAndRegexUri() {
        HeaderRewritePluginFactory factory = new HeaderRewritePluginFactory();

        // List 形式 uriPrefix + 请求头 set/add/remove
        RoutePlugin prefixPlugin = factory.create(Map.of(
                "set", Map.of("X-Env", "prod"),
                "add", Map.of("X-Tag", "v2"),
                "remove", List.of("X-Secret"),
                "uriPrefix", List.of("/api/v1", "/v2")));
        StubRequestContext ctx = new StubRequestContext()
                .uri("/api/v1/orders?page=3")
                .header("X-Secret", "drop-me")
                .header("X-Tag", "v1");
        prefixPlugin.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked());
        assertEquals("prod", ctx.requestHeader("X-Env"));
        assertEquals(List.of("v1", "v2"), ctx.requestHeaders("X-Tag"));
        assertNull(ctx.requestHeader("X-Secret"));
        assertEquals("/v2/orders?page=3", ctx.requestUri());

        // Map 形式 uriPrefix 剥离整段前缀后自动回落为 "/"
        RoutePlugin stripPrefix = factory.create(Map.of(
                "uriPrefix", Map.of("from", "/legacy", "to", "")));
        StubRequestContext rootCtx = new StubRequestContext().uri("/legacy?debug=1");
        stripPrefix.execute(rootCtx, rootCtx.trackingChain()).join();
        assertEquals("/?debug=1", rootCtx.requestUri());

        // regexUri 正则捕获组替换且保留 query
        RoutePlugin regexPlugin = factory.create(Map.of(
                "regexUri", List.of("^/shop/([^/]+)/items/(\\d+)$", "/v3/items/$2/by/$1")));
        StubRequestContext regexCtx = new StubRequestContext().uri("/shop/books/items/99?lang=zh");
        regexPlugin.execute(regexCtx, regexCtx.trackingChain()).join();
        assertEquals("/v3/items/99/by/books?lang=zh", regexCtx.requestUri());

        // regexUri 支持命名捕获组与转义字面量 \$
        RoutePlugin namedRegex = factory.create(Map.of(
                "regexUri", List.of("^/users/(?<uid>\\d+)$", "/v4/u/${uid}/\\$meta")));
        StubRequestContext namedCtx = new StubRequestContext().uri("/users/77");
        namedRegex.execute(namedCtx, namedCtx.trackingChain()).join();
        assertEquals("/v4/u/77/$meta", namedCtx.requestUri());

        // 未命中时不改动 URI
        StubRequestContext unmatched = new StubRequestContext().uri("/health");
        regexPlugin.execute(unmatched, unmatched.trackingChain()).join();
        assertEquals("/health", unmatched.requestUri());

        // Netty GatewayRequestContext 快路径（AsciiString 头名/头值）等价验证
        DefaultFullHttpRequest nettyReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/v1/orders?page=3");
        try {
            nettyReq.headers().set("X-Secret", "drop-me");
            nettyReq.headers().set("X-Tag", "v1");
            GatewayRequestContext gwCtx = new GatewayRequestContext(null, nettyReq, "/api/v1/orders");
            prefixPlugin.execute(gwCtx, c -> CompletableFuture.completedFuture(null)).join();
            assertEquals("prod", nettyReq.headers().get("X-Env"));
            assertEquals(List.of("v1", "v2"), nettyReq.headers().getAll("X-Tag"));
            assertNull(nettyReq.headers().get("X-Secret"));
            assertEquals("/v2/orders?page=3", gwCtx.requestUri());
        } finally {
            nettyReq.release();
        }
    }

    @Test
    void headerRewriteRejectsInvalidConfig() {
        HeaderRewritePluginFactory factory = new HeaderRewritePluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("[invalid", "/x"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/a"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/v1/(.*)$", "/v2/$2"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/(.*)$", "/v2/$bad"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/(.*)$", "/v2/$"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/(.*)$", "/v2/\\"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/(.*)$", "/v2/${missing}"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("regexUri", List.of("^/api/(.*)$", "/v2/${unclosed"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("uriPrefix", List.of("/only-one"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("uriPrefix", Map.of("from", " "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("remove", List.of(" "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("set", Map.of("X-A", "bad\nval"))));
    }

    @Test
    void responseRewriteCompilesOpsAndRejectsFramingHeaders() {
        ResponseRewritePluginFactory factory = new ResponseRewritePluginFactory();
        RoutePlugin plugin = factory.create(Map.of(
                "set", Map.of("X-Gateway", "Rover"),
                "add", Map.of("Vary", "Accept-Encoding"),
                "remove", List.of("X-Powered-By")));

        StubRequestContext ctx = new StubRequestContext();
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked());
        assertEquals(
                List.of(
                        ResponseHeaderOp.set("X-Gateway", "Rover"),
                        ResponseHeaderOp.add("Vary", "Accept-Encoding"),
                        ResponseHeaderOp.remove("X-Powered-By")),
                ctx.responseHeaderOps());

        // 严格拒绝改写 HTTP 帧头（不区分大小写）
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("set", Map.of("Content-Length", "10"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("set", Map.of("content-length", "10"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("add", Map.of("Transfer-Encoding", "chunked"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("remove", List.of("transfer-encoding"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("remove", List.of("   "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("set", Map.of("X-Bad", "v\r\nInject: 1"))));
    }

    @Test
    void serviceLoaderDiscoversAllTwelveBuiltinPluginFactories() {
        Map<String, RoutePluginFactory> discovered = new LinkedHashMap<>();
        for (RoutePluginFactory factory : ServiceLoader.load(RoutePluginFactory.class)) {
            discovered.put(factory.name(), factory);
        }
        Map<String, Integer> expectedPriorities = new LinkedHashMap<>();
        expectedPriorities.put(MockResponsePluginFactory.NAME, 50);
        expectedPriorities.put(IpRestrictionPluginFactory.NAME, 100);
        expectedPriorities.put(WafPluginFactory.NAME, 120);
        expectedPriorities.put(CorsPluginFactory.NAME, 150);
        expectedPriorities.put(FaultInjectionPluginFactory.NAME, 180);
        expectedPriorities.put(KeyAuthPluginFactory.NAME, 200);
        expectedPriorities.put(JwtAuthPluginFactory.NAME, 210);
        expectedPriorities.put(ExtPluginPreReqFactory.NAME, 250);
        expectedPriorities.put(RateLimitPluginFactory.NAME, 300);
        expectedPriorities.put(HeaderRewritePluginFactory.NAME, 400);
        expectedPriorities.put(ResponseRewritePluginFactory.NAME, 450);
        expectedPriorities.put(TrafficMirrorPluginFactory.NAME, 480);

        assertEquals(12, expectedPriorities.size());
        assertEquals(expectedPriorities.size(), discovered.size());
        for (Map.Entry<String, Integer> entry : expectedPriorities.entrySet()) {
            RoutePluginFactory factory = discovered.get(entry.getKey());
            assertTrue(factory != null, "SPI 未发现内置插件: " + entry.getKey());
            assertEquals(entry.getValue(), factory.defaultPriority());
            assertEquals(RoutePluginConstants.SOURCE_BUILTIN, factory.metadata().source());
            assertFalseBlank(factory.metadata().description());
        }
    }

    @Test
    void hotPathBenchmarkCompletes100kInvocationsWellUnderOneSecond() {
        RoutePlugin ipPlugin = new IpRestrictionPluginFactory().create(Map.of(
                "whitelist", List.of("10.0.0.0/8", "192.168.0.0/16"),
                "blacklist", List.of("10.9.9.9")));
        RoutePlugin corsPlugin = new CorsPluginFactory().create(Map.of());
        RoutePlugin keyPlugin = new KeyAuthPluginFactory().create(Map.of(
                "keys", Map.of("bench-api-key-01", "bench-consumer"),
                "hideCredentials", false));
        RoutePlugin ratePlugin = new RateLimitPluginFactory().create(Map.of(
                "algorithm", "token_bucket",
                "key", "route",
                "permitsPerSecond", 1_000_000,
                "burst", 1_000_000));
        RoutePlugin reqRewrite = new HeaderRewritePluginFactory().create(Map.of(
                "set", Map.of("X-Gateway", "rover")));
        RoutePlugin respRewrite = new ResponseRewritePluginFactory().create(Map.of(
                "set", Map.of("X-Served-By", "rover")));
        RoutePlugin mockPlugin = new MockResponsePluginFactory().create(Map.of("body", "ok"));

        String secret = "benchmark-secret-key";
        RoutePlugin jwtPlugin = new JwtAuthPluginFactory().create(Map.of("secret", secret));
        String jwtToken = AuthAndRateLimitPluginTest.signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "bench", "exp", Instant.now().getEpochSecond() + 3600),
                "HmacSHA256",
                secret);

        StubRequestContext ctx = new StubRequestContext()
                .clientIp("10.1.2.3")
                .header("Origin", "https://bench.example.com")
                .header("X-API-Key", "bench-api-key-01")
                .header("Authorization", "Bearer " + jwtToken);

        // 轻量预热后校验 100k 次核心插件组合热路径耗时远低于 1 秒
        for (int i = 0; i < 2_000; i++) {
            ipPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            corsPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            keyPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            ratePlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            reqRewrite.execute(ctx, StubRequestContext.NOOP_CHAIN);
            respRewrite.execute(ctx, StubRequestContext.NOOP_CHAIN);
            mockPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            ctx.resetResponseState();
        }

        long startNanos = System.nanoTime();
        for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
            ipPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            corsPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            keyPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            ratePlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            reqRewrite.execute(ctx, StubRequestContext.NOOP_CHAIN);
            respRewrite.execute(ctx, StubRequestContext.NOOP_CHAIN);
            mockPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
            ctx.resetResponseState();
        }
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        assertTrue(
                elapsedMillis < MAX_ELAPSED_MILLIS,
                "100k 次内置插件组合热路径耗时过长: " + elapsedMillis + " ms");

        // 单独验证 JWT 验签热路径性能（含 HMAC + JSON 解码）
        for (int i = 0; i < 1_000; i++) {
            jwtPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
        }
        long jwtStartNanos = System.nanoTime();
        for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
            jwtPlugin.execute(ctx, StubRequestContext.NOOP_CHAIN);
        }
        long jwtElapsedMillis = (System.nanoTime() - jwtStartNanos) / 1_000_000L;
        assertTrue(
                jwtElapsedMillis < MAX_ELAPSED_MILLIS,
                "100k 次 JWT 验签热路径耗时过长: " + jwtElapsedMillis + " ms");
    }

    private static void assertFalseBlank(String text) {
        assertTrue(text != null && !text.isBlank());
    }
}
