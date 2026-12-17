package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequestEncoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AsciiString;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;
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
    void asciiStringHeaderPrecompilationMatchesStringEncodingByteForByte() {
        // 1. header-rewrite：纯 ASCII 静态头名/头值均以 AsciiString 写入 Netty HttpHeaders，且线缆编码字节完全等价
        HeaderRewritePluginFactory reqFactory = new HeaderRewritePluginFactory();
        RoutePlugin reqPlugin = reqFactory.create(Map.of(
                "set", Map.of("X-Env", "prod", "X-Gateway", "rover-v2"),
                "add", Map.of("X-Trace-Tag", "canary"),
                "uriPrefix", List.of("/api/v1", "/v2")));

        DefaultFullHttpRequest asciiReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/v1/items?a=1");
        DefaultFullHttpRequest plainReq = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/v1/items?a=1");
        GatewayRequestContext gwCtx1 = new GatewayRequestContext(null, asciiReq, "/api/v1/items");
        GatewayRequestContext gwCtx2 = new GatewayRequestContext(null,
                new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, new String("/api/v1/items?a=1")),
                "/api/v1/items");
        try {
            reqPlugin.execute(gwCtx1, c -> CompletableFuture.completedFuture(null)).join();
            reqPlugin.execute(gwCtx2, c -> CompletableFuture.completedFuture(null)).join();
            assertSame(gwCtx1.rewrittenRequestUri(), gwCtx2.rewrittenRequestUri(),
                    "重复热路径 URI 重写应命中缓存复用字符串");

            Iterator<Map.Entry<CharSequence, CharSequence>> it = asciiReq.headers().iteratorCharSequence();
            int count = 0;
            while (it.hasNext()) {
                Map.Entry<CharSequence, CharSequence> entry = it.next();
                assertInstanceOf(AsciiString.class, entry.getKey());
                assertInstanceOf(AsciiString.class, entry.getValue());
                plainReq.headers().add(entry.getKey().toString(), entry.getValue().toString());
                count++;
            }
            assertEquals(3, count);
            assertEquals(encodeHttpRequest(plainReq), encodeHttpRequest(asciiReq));
        } finally {
            asciiReq.release();
            plainReq.release();
            gwCtx2.getRequest().headers().clear();
            ((DefaultFullHttpRequest) gwCtx2.getRequest()).release();
        }

        // 2. response-rewrite：编译期预编译 AsciiString，执行期零分配复用同一 ResponseHeaderOp，编码完全等价
        ResponseRewritePluginFactory respFactory = new ResponseRewritePluginFactory();
        Map<String, String> setHeaders = new LinkedHashMap<>();
        setHeaders.put("X-Gateway", "Rover");
        setHeaders.put("Cache-Control", "no-store");
        RoutePlugin respPlugin = respFactory.create(Map.of(
                "set", setHeaders,
                "add", Map.of("Vary", "Accept-Encoding"),
                "remove", List.of("Server")));

        StubRequestContext ctxA = new StubRequestContext();
        StubRequestContext ctxB = new StubRequestContext();
        respPlugin.execute(ctxA, ctxA.trackingChain()).join();
        respPlugin.execute(ctxB, ctxB.trackingChain()).join();
        assertEquals(ctxA.responseHeaderOps().size(), ctxB.responseHeaderOps().size());
        for (int i = 0; i < ctxA.responseHeaderOps().size(); i++) {
            assertSame(ctxA.responseHeaderOps().get(i), ctxB.responseHeaderOps().get(i),
                    "response-rewrite 必须复用预编译不可变 ResponseHeaderOp");
        }

        ResponseRewritePluginFactory.MultiOpResponseRewritePlugin multi =
                assertInstanceOf(ResponseRewritePluginFactory.MultiOpResponseRewritePlugin.class, respPlugin);
        DefaultFullHttpResponse asciiResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
        DefaultFullHttpResponse plainResp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.EMPTY_BUFFER);
        try {
            asciiResp.headers().set("Server", "upstream");
            plainResp.headers().set("Server", "upstream");
            for (ResponseRewritePluginFactory.CompiledResponseOp compiled : multi.compiledOps()) {
                assertInstanceOf(AsciiString.class, compiled.asciiName());
                if (compiled.op().action() != ResponseHeaderOp.Action.REMOVE) {
                    assertInstanceOf(AsciiString.class, compiled.compiledValue());
                }
                compiled.applyTo(asciiResp.headers());
                switch (compiled.op().action()) {
                    case SET -> plainResp.headers().set(compiled.op().name(), compiled.op().value());
                    case ADD -> plainResp.headers().add(compiled.op().name(), compiled.op().value());
                    case REMOVE -> plainResp.headers().remove(compiled.op().name());
                }
            }
            assertEquals(encodeHttpResponse(plainResp), encodeHttpResponse(asciiResp));
        } finally {
            asciiResp.release();
            plainResp.release();
        }
    }

    private static String encodeHttpRequest(DefaultFullHttpRequest request) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestEncoder());
        try {
            channel.writeOutbound(request.retainedDuplicate());
            ByteBuf encoded = channel.readOutbound();
            try {
                return encoded.toString(StandardCharsets.ISO_8859_1);
            } finally {
                encoded.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static String encodeHttpResponse(DefaultFullHttpResponse response) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpResponseEncoder());
        try {
            channel.writeOutbound(response.retainedDuplicate());
            ByteBuf encoded = channel.readOutbound();
            try {
                return encoded.toString(StandardCharsets.ISO_8859_1);
            } finally {
                encoded.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void serviceLoaderDiscoversAllBuiltinPluginFactories() {
        Map<String, RoutePluginFactory> discovered = new LinkedHashMap<>();
        for (RoutePluginFactory factory : ServiceLoader.load(RoutePluginFactory.class)) {
            discovered.put(factory.name(), factory);
        }
        Map<String, Integer> expectedPriorities = new LinkedHashMap<>();
        expectedPriorities.put(AccessLogPluginFactory.NAME, 10);
        expectedPriorities.put(MockResponsePluginFactory.NAME, 50);
        expectedPriorities.put(ProxyCachePluginFactory.NAME, 80);
        expectedPriorities.put(IpRestrictionPluginFactory.NAME, 100);
        expectedPriorities.put(RequestValidationPluginFactory.NAME, 115);
        expectedPriorities.put(WafPluginFactory.NAME, 120);
        expectedPriorities.put(CorsPluginFactory.NAME, 150);
        expectedPriorities.put(CircuitBreakerPluginFactory.NAME, 170);
        expectedPriorities.put(FaultInjectionPluginFactory.NAME, 180);
        expectedPriorities.put(KeyAuthPluginFactory.NAME, 200);
        expectedPriorities.put(JwtAuthPluginFactory.NAME, 210);
        expectedPriorities.put(ExtPluginPreReqFactory.NAME, 250);
        expectedPriorities.put(RateLimitPluginFactory.NAME, 300);
        expectedPriorities.put(GrpcTranscodePluginFactory.NAME, 390);
        expectedPriorities.put(HeaderRewritePluginFactory.NAME, 400);
        expectedPriorities.put(ResponseRewritePluginFactory.NAME, 450);
        expectedPriorities.put(ResponseCompressPluginFactory.NAME, 460);
        expectedPriorities.put(TrafficMirrorPluginFactory.NAME, 480);

        assertEquals(18, expectedPriorities.size());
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
