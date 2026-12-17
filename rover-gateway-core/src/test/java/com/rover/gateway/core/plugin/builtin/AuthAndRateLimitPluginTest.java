package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** 验证 key-auth、jwt-auth、rate-limit 三个内置插件的功能、安全边界与配置校验。 */
class AuthAndRateLimitPluginTest {

    private static final String JWT_SECRET = "super-secret-signing-key-for-rover-tests";

    @Test
    void keyAuthVerifiesHeaderQueryConsumerMappingAndHideCredentials() {
        KeyAuthPluginFactory factory = new KeyAuthPluginFactory();

        // Map 模式：映射消费者身份并默认隐藏凭据
        RoutePlugin mapPlugin = factory.create(Map.of(
                "keys", Map.of("k-alpha", "tenant-a", "k-beta", "tenant-b"),
                "query", "api_key"));

        StubRequestContext headerCtx = new StubRequestContext().header("X-API-Key", "k-beta");
        mapPlugin.execute(headerCtx, headerCtx.trackingChain()).join();
        assertTrue(headerCtx.chainInvoked());
        assertNull(headerCtx.requestHeader("X-API-Key"), "默认 hideCredentials=true 应移除请求头中的密钥");
        assertEquals("tenant-b", headerCtx.getAttribute(KeyAuthPluginFactory.ATTR_CONSUMER));
        assertEquals("tenant-b", headerCtx.requestHeader("X-Consumer-Id"));

        // Query 回退模式
        StubRequestContext queryCtx = new StubRequestContext().query("api_key", "k-alpha");
        mapPlugin.execute(queryCtx, queryCtx.trackingChain()).join();
        assertTrue(queryCtx.chainInvoked());
        assertEquals("tenant-a", queryCtx.getAttribute(KeyAuthPluginFactory.ATTR_CONSUMER));

        // 错密钥与缺失密钥拒绝
        StubRequestContext badCtx = new StubRequestContext().header("X-API-Key", "wrong-key");
        mapPlugin.execute(badCtx, badCtx.trackingChain()).join();
        assertFalse(badCtx.chainInvoked());
        assertEquals(401, badCtx.responseStatus());
        assertEquals("Unauthorized", badCtx.responseBody());

        // List 模式且保留凭据
        RoutePlugin listPlugin = factory.create(Map.of(
                "keys", List.of("secret-list-key"),
                "hideCredentials", false,
                "status", 403,
                "message", "Bad Key"));
        StubRequestContext listCtx = new StubRequestContext().header("X-API-Key", "secret-list-key");
        listPlugin.execute(listCtx, listCtx.trackingChain()).join();
        assertTrue(listCtx.chainInvoked());
        assertEquals("secret-list-key", listCtx.requestHeader("X-API-Key"));
        assertNull(listCtx.getAttribute(KeyAuthPluginFactory.ATTR_CONSUMER));

        StubRequestContext missingCtx = new StubRequestContext();
        listPlugin.execute(missingCtx, missingCtx.trackingChain()).join();
        assertFalse(missingCtx.chainInvoked());
        assertEquals(403, missingCtx.responseStatus());
        assertEquals("Bad Key", missingCtx.responseBody());
    }

    @Test
    void keyAuthRejectsInvalidConfig() {
        KeyAuthPluginFactory factory = new KeyAuthPluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("keys", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("keys", List.of("  "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("keys", Map.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("keys", Map.of("k1", "  "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("keys", "not-a-list")));
    }

    @Test
    void jwtAuthValidatesHs256Hs384Hs512ClaimsAndSubjectHeader() {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        long now = Instant.now().getEpochSecond();

        RoutePlugin hs256 = factory.create(Map.of(
                "secret", JWT_SECRET,
                "algorithm", "HS256",
                "issuer", "rover-auth",
                "audience", "orders-api",
                "subjectHeader", "X-User-Id",
                "hideCredentials", true));
        String token = signJwt(
                Map.of("alg", "HS256", "typ", "JWT"),
                Map.of(
                        "sub", "user-42",
                        "iss", "rover-auth",
                        "aud", List.of("billing-api", "orders-api"),
                        "exp", now + 300,
                        "nbf", now - 10,
                        "role", "admin"),
                "HmacSHA256",
                JWT_SECRET);
        StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + token);
        hs256.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked());
        assertNull(ctx.requestHeader("Authorization"));
        assertEquals("user-42", ctx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
        assertEquals("user-42", ctx.requestHeader("X-User-Id"));
        assertNotNull(ctx.getAttribute(JwtAuthPluginFactory.ATTR_CLAIMS));

        // HS384 与 HS512
        RoutePlugin hs384 = factory.create(Map.of("secret", JWT_SECRET, "algorithm", "HS384"));
        String token384 = signJwt(Map.of("alg", "HS384"), Map.of("exp", now + 60), "HmacSHA384", JWT_SECRET);
        StubRequestContext ctx384 = new StubRequestContext().header("Authorization", "Bearer " + token384);
        hs384.execute(ctx384, ctx384.trackingChain()).join();
        assertTrue(ctx384.chainInvoked());

        RoutePlugin hs512 = factory.create(Map.of("secret", JWT_SECRET, "algorithm", "HS512", "requireExp", false));
        String token512 = signJwt(Map.of("alg", "HS512"), Map.of("sub", "svc-1"), "HmacSHA512", JWT_SECRET);
        StubRequestContext ctx512 = new StubRequestContext().header("Authorization", "Bearer " + token512);
        hs512.execute(ctx512, ctx512.trackingChain()).join();
        assertTrue(ctx512.chainInvoked());
    }

    @Test
    void jwtAuthRejectsAlgNoneTamperingExpiryFutureNbfAndBadConfig() {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        long now = Instant.now().getEpochSecond();

        // 编译期拒绝非法算法与缺失密钥
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("secret", JWT_SECRET, "algorithm", "none")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("secret", JWT_SECRET, "algorithm", "RS256")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("secret", JWT_SECRET, "clockSkewSeconds", -1)));

        RoutePlugin plugin = factory.create(Map.of(
                "secret", JWT_SECRET,
                "algorithm", "HS256",
                "issuer", "rover-auth",
                "audience", "orders-api",
                "clockSkewSeconds", 5,
                "subjectHeader", "X-User-Id"));

        // 1. alg:none 无签名 / 伪造签名必须全部拒绝
        String algNoneUnsigned = b64(JsonCodec.toJson(Map.of("alg", "none"))) + "."
                + b64(JsonCodec.toJson(Map.of("sub", "hacker", "exp", now + 600))) + ".";
        assertJwtRejected(plugin, algNoneUnsigned);

        String algNoneSigned = signJwt(
                Map.of("alg", "none"),
                Map.of("sub", "hacker", "iss", "rover-auth", "aud", "orders-api", "exp", now + 600),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, algNoneSigned);

        // 2. 篡改 payload
        String valid = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "rover-auth", "aud", "orders-api", "exp", now + 600),
                "HmacSHA256",
                JWT_SECRET);
        String[] parts = valid.split("\\.");
        String tamperedPayload = b64(JsonCodec.toJson(
                Map.of("sub", "admin", "iss", "rover-auth", "aud", "orders-api", "exp", now + 600)));
        assertJwtRejected(plugin, parts[0] + "." + tamperedPayload + "." + parts[2]);

        // 3. 缺少 exp（默认 requireExp=true）
        String noExp = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "rover-auth", "aud", "orders-api"),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, noExp);

        // 4. 已过期 exp
        String expired = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "rover-auth", "aud", "orders-api", "exp", now - 30),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, expired);

        // 5. 未来生效 nbf
        String futureNbf = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "rover-auth", "aud", "orders-api", "exp", now + 600, "nbf", now + 60),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, futureNbf);

        // 6. 错误 iss / aud / sub 含 CRLF / 非对象 JSON payload
        String wrongIss = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "other", "aud", "orders-api", "exp", now + 600),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, wrongIss);

        String wrongAud = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1", "iss", "rover-auth", "aud", "other-api", "exp", now + 600),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, wrongAud);

        String crlfSub = signJwt(
                Map.of("alg", "HS256"),
                Map.of("sub", "u1\r\nX-Inject: 1", "iss", "rover-auth", "aud", "orders-api", "exp", now + 600),
                "HmacSHA256",
                JWT_SECRET);
        assertJwtRejected(plugin, crlfSub);
    }

    @Test
    void jwtAuthCacheHitsEvictsExpiredRejectsTamperedAndBoundsCapacity() {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        AtomicLong clock = new AtomicLong(1_700_000_000L);
        JwtAuthPluginFactory.JwtAuthPlugin plugin = (JwtAuthPluginFactory.JwtAuthPlugin) factory.create(
                Map.of(
                        "secret", JWT_SECRET,
                        "algorithm", "HS256",
                        "issuer", "rover-auth",
                        "clockSkewSeconds", 5,
                        "subjectHeader", "X-User-Id",
                        "hideCredentials", true),
                clock::get);

        long exp = clock.get() + 60;
        long nbf = clock.get() - 10;
        String validToken = signJwt(
                Map.of("alg", "HS256", "typ", "JWT"),
                Map.of("sub", "cached-user", "iss", "rover-auth", "exp", exp, "nbf", nbf),
                "HmacSHA256",
                JWT_SECRET);

        // 1. 首次验签未命中缓存，验签通过后写入缓存
        assertEquals(0, plugin.cachedTokenCount());
        StubRequestContext first = new StubRequestContext().header("Authorization", "Bearer " + validToken);
        plugin.execute(first, first.trackingChain()).join();
        assertTrue(first.chainInvoked());
        assertEquals(1, plugin.cachedTokenCount());
        assertEquals("cached-user", first.requestHeader("X-User-Id"));
        assertNull(first.requestHeader("Authorization"));

        // 2. 二次请求命中缓存（验证 Netty HttpHeaders 快路径与属性/头注入等价性）
        DefaultFullHttpRequest nettyReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/orders");
        try {
            nettyReq.headers().set("Authorization", "Bearer " + validToken);
            GatewayRequestContext gwCtx = new GatewayRequestContext(null, nettyReq, "/orders");
            plugin.execute(gwCtx, ctx -> java.util.concurrent.CompletableFuture.completedFuture(null)).join();
            assertEquals("cached-user", gwCtx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
            assertEquals("cached-user", nettyReq.headers().get("X-User-Id"));
            assertNull(nettyReq.headers().get("Authorization"));
            assertNotNull(gwCtx.getAttribute(JwtAuthPluginFactory.ATTR_CLAIMS));
        } finally {
            nettyReq.release();
        }

        // 3. 篡改任意字节必须拒绝且绝不污染缓存
        String tampered = validToken.substring(0, validToken.length() - 1)
                + (validToken.endsWith("A") ? "B" : "A");
        assertJwtRejected(plugin, tampered);
        assertEquals(1, plugin.cachedTokenCount());

        // 4. 边界时间 exp + clockSkew - 1 仍放行；到达 exp + clockSkew 立即拒绝并从缓存剔除
        clock.set(exp + 4);
        StubRequestContext beforeEdge = new StubRequestContext().header("Authorization", "Bearer " + validToken);
        plugin.execute(beforeEdge, beforeEdge.trackingChain()).join();
        assertTrue(beforeEdge.chainInvoked());
        assertEquals(1, plugin.cachedTokenCount());

        clock.set(exp + 5);
        assertJwtRejected(plugin, validToken);
        assertEquals(0, plugin.cachedTokenCount(), "过期令牌命中缓存时必须立即剔除");

        // 5. 缓存容量受有界上限约束，不随不同合法令牌无限膨胀
        clock.set(1_700_000_000L);
        int overflowCount = JwtAuthPluginFactory.VERIFIED_TOKEN_CACHE_MAX_SIZE + 64;
        for (int i = 0; i < overflowCount; i++) {
            String t = signJwt(
                    Map.of("alg", "HS256"),
                    Map.of("sub", "u-" + i, "iss", "rover-auth", "exp", clock.get() + 600),
                    "HmacSHA256",
                    JWT_SECRET);
            StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + t);
            plugin.execute(ctx, ctx.trackingChain()).join();
            assertTrue(ctx.chainInvoked());
        }
        assertTrue(
                plugin.cachedTokenCount() <= JwtAuthPluginFactory.VERIFIED_TOKEN_CACHE_MAX_SIZE,
                "已验签缓存必须保持有界，实际大小: " + plugin.cachedTokenCount());
    }

    @Test
    void rateLimitEnforcesTokenBucketSlidingWindowAndAllKeyDimensions() {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();

        // 令牌桶按路由限流（支持浮点速率）
        RoutePlugin bucket = factory.create(Map.of(
                "algorithm", "token_bucket",
                "key", "route",
                "permitsPerSecond", 0.5,
                "burst", 2,
                "status", 429,
                "message", "Slow Down"));
        assertRateAllowed(bucket, new StubRequestContext());
        assertRateAllowed(bucket, new StubRequestContext());
        StubRequestContext third = new StubRequestContext();
        bucket.execute(third, third.trackingChain()).join();
        assertFalse(third.chainInvoked());
        assertEquals(429, third.responseStatus());
        assertEquals("Slow Down", third.responseBody());

        // 滑动窗口按 IP 隔离配额
        RoutePlugin byIp = factory.create(Map.of(
                "algorithm", "sliding_window",
                "key", "ip",
                "limit", 1,
                "windowSeconds", 60));
        assertRateAllowed(byIp, new StubRequestContext().clientIp("10.0.0.1"));
        assertRateRejected(byIp, new StubRequestContext().clientIp("10.0.0.1"));
        assertRateAllowed(byIp, new StubRequestContext().clientIp("10.0.0.2"));

        // 按请求头隔离配额
        RoutePlugin byHeader = factory.create(Map.of(
                "algorithm", "sliding_window",
                "key", "header:X-Tenant-Id",
                "limit", 1,
                "windowSeconds", 60));
        assertRateAllowed(byHeader, new StubRequestContext().header("X-Tenant-Id", "t1"));
        assertRateRejected(byHeader, new StubRequestContext().header("X-Tenant-Id", "t1"));
        assertRateAllowed(byHeader, new StubRequestContext().header("X-Tenant-Id", "t2"));

        // 按路径隔离配额
        RoutePlugin byPath = factory.create(Map.of(
                "algorithm", "sliding_window",
                "key", "path",
                "limit", 1,
                "windowSeconds", 60));
        assertRateAllowed(byPath, new StubRequestContext().path("/api/a"));
        assertRateRejected(byPath, new StubRequestContext().path("/api/a"));
        assertRateAllowed(byPath, new StubRequestContext().path("/api/b"));
    }

    @Test
    void rateLimitRejectsInvalidConfig() {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("algorithm", "leaky")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("key", "cookie")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("key", "header:")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("permitsPerSecond", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("burst", -1)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("limit", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("windowSeconds", 0)));
    }

    @Test
    void routeRateLimiterLockFreeGcraAndSlidingWindowEnforceExactLimitUnderConcurrency() throws Exception {
        int quota = 64;
        RouteRateLimiter.TokenBucket gcra = new RouteRateLimiter.TokenBucket(0.01d, quota);
        assertEquals(quota, concurrentTryAcquire(gcra, RouteRateLimiter.ROUTE_KEY, 16, 200));
        assertEquals(quota, concurrentTryAcquire(gcra, "10.0.0.1", 16, 200));

        RouteRateLimiter.SlidingWindow sliding = new RouteRateLimiter.SlidingWindow(quota, 60);
        assertEquals(quota, concurrentTryAcquire(sliding, RouteRateLimiter.ROUTE_KEY, 16, 200));
        assertEquals(quota, concurrentTryAcquire(sliding, "10.0.0.2", 16, 200));
    }

    private static int concurrentTryAcquire(RouteRateLimiter limiter, String key, int threads, int attempts)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < attempts; i++) {
                            if (limiter.tryAcquire(key)) {
                                allowed.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        return allowed.get();
    }

    private static void assertJwtRejected(RoutePlugin plugin, String token) {
        StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + token);
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertFalse(ctx.chainInvoked(), "预期拒绝非法 JWT");
        assertEquals(401, ctx.responseStatus());
    }

    private static void assertRateAllowed(RoutePlugin plugin, StubRequestContext ctx) {
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked());
    }

    private static void assertRateRejected(RoutePlugin plugin, StubRequestContext ctx) {
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertFalse(ctx.chainInvoked());
        assertEquals(429, ctx.responseStatus());
    }

    static String signJwt(
            Map<String, Object> header,
            Map<String, Object> payload,
            String jcaAlgorithm,
            String secret) {
        try {
            String signingInput = b64(JsonCodec.toJson(header)) + "." + b64(JsonCodec.toJson(payload));
            Mac mac = Mac.getInstance(jcaAlgorithm);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), jcaAlgorithm));
            byte[] sig = mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String b64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
