package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.plugin.jwt.EcSignatureCodec;
import com.rover.gateway.core.plugin.jwt.JwtAlgorithm;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@code jwt-auth} 非对称验签（RS256/RS384/RS512、ES256/ES384/ES512）、
 * 算法混淆防护、已验签缓存与真实本地 HTTP 服务器的 OIDC 发现 / JWKS 自动轮转 / 防击穿限频。
 */
class JwtAsymmetricAndJwksPluginTest {

    private static KeyPair rsaKey1;
    private static KeyPair rsaKey2;
    private static KeyPair ecP256Key1;
    private static KeyPair ecP256Key2;
    private static KeyPair ecP384Key;
    private static KeyPair ecP521Key;

    @BeforeAll
    static void generateTestKeys() throws Exception {
        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        rsaKey1 = rsaGen.generateKeyPair();
        rsaKey2 = rsaGen.generateKeyPair();

        ecP256Key1 = generateEcKey("secp256r1");
        ecP256Key2 = generateEcKey("secp256r1");
        ecP384Key = generateEcKey("secp384r1");
        ecP521Key = generateEcKey("secp521r1");
    }

    @Test
    void verifiesRsaAndEcdsaAlgorithmsWithStaticPublicKeyAndInlineJwks() throws Exception {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        long now = Instant.now().getEpochSecond();

        // 1. RS256 / RS384 / RS512 静态 PEM 公钥验签
        String rsaPem = toPublicKeyPem(rsaKey1.getPublic().getEncoded());
        for (JwtAlgorithm alg : List.of(JwtAlgorithm.RS256, JwtAlgorithm.RS384, JwtAlgorithm.RS512)) {
            RoutePlugin plugin = factory.create(Map.of(
                    "publicKey", rsaPem,
                    "algorithm", alg.jwtName(),
                    "issuer", "rover-idp",
                    "audience", "payments-api",
                    "subjectHeader", "X-User-Id",
                    "hideCredentials", true));
            try {
                String token = signAsymmetricJwt(
                        Map.of("alg", alg.jwtName(), "typ", "JWT"),
                        Map.of(
                                "sub", "rsa-user-" + alg.jwtName(),
                                "iss", "rover-idp",
                                "aud", "payments-api",
                                "exp", now + 300),
                        alg,
                        rsaKey1.getPrivate());
                StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + token);
                plugin.execute(ctx, ctx.trackingChain()).join();
                assertTrue(ctx.chainInvoked(), "算法 " + alg.jwtName() + " 合法令牌必须放行");
                assertEquals("rsa-user-" + alg.jwtName(), ctx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
                assertEquals("rsa-user-" + alg.jwtName(), ctx.requestHeader("X-User-Id"));
                assertNull(ctx.requestHeader("Authorization"));
            } finally {
                plugin.close();
            }
        }

        // 2. ES256 (P-256, 64B) / ES384 (P-384, 96B) / ES512 (P-521, 132B) 静态 PEM 公钥验签
        verifyEcWithPem(factory, JwtAlgorithm.ES256, ecP256Key1, now);
        verifyEcWithPem(factory, JwtAlgorithm.ES384, ecP384Key, now);
        verifyEcWithPem(factory, JwtAlgorithm.ES512, ecP521Key, now);

        // 3. 内联 JWKS（Map 与 JSON 字符串形式）支持多算法白名单与 kid 精准路由
        Map<String, Object> inlineJwksMap = Map.of("keys", List.of(
                toRsaJwk("rsa-k1", "RS256", (RSAPublicKey) rsaKey1.getPublic()),
                toEcJwk("ec-k1", "P-256", (ECPublicKey) ecP256Key1.getPublic()),
                toEcJwk("ec-521", "P-521", (ECPublicKey) ecP521Key.getPublic())));

        RoutePlugin jwksMapPlugin = factory.create(Map.of(
                "jwks", inlineJwksMap,
                "algorithms", List.of("RS256", "ES256", "ES512")));
        RoutePlugin jwksJsonPlugin = factory.create(Map.of(
                "jwks", JsonCodec.toJson(inlineJwksMap),
                "algorithms", "RS256, ES256, ES512"));
        try {
            String rsaTok = signAsymmetricJwt(
                    Map.of("alg", "RS256", "kid", "rsa-k1"),
                    Map.of("sub", "u-rsa", "exp", now + 300),
                    JwtAlgorithm.RS256,
                    rsaKey1.getPrivate());
            String ecTok = signAsymmetricJwt(
                    Map.of("alg", "ES256", "kid", "ec-k1"),
                    Map.of("sub", "u-ec", "exp", now + 300),
                    JwtAlgorithm.ES256,
                    ecP256Key1.getPrivate());
            String es512Tok = signAsymmetricJwt(
                    Map.of("alg", "ES512", "kid", "ec-521"),
                    Map.of("sub", "u-es512", "exp", now + 300),
                    JwtAlgorithm.ES512,
                    ecP521Key.getPrivate());

            assertAllowed(jwksMapPlugin, rsaTok, "u-rsa");
            assertAllowed(jwksMapPlugin, ecTok, "u-ec");
            assertAllowed(jwksMapPlugin, es512Tok, "u-es512");
            assertAllowed(jwksJsonPlugin, rsaTok, "u-rsa");
            assertAllowed(jwksJsonPlugin, ecTok, "u-ec");

            // 白名单外算法（如 RS384）必须拒绝
            String rs384Tok = signAsymmetricJwt(
                    Map.of("alg", "RS384", "kid", "rsa-k1"),
                    Map.of("sub", "u-rsa", "exp", now + 300),
                    JwtAlgorithm.RS384,
                    rsaKey1.getPrivate());
            assertRejected(jwksMapPlugin, rs384Tok);
        } finally {
            jwksMapPlugin.close();
            jwksJsonPlugin.close();
        }
    }

    @Test
    void rejectsTamperingMalformedP1363AlgorithmConfusionAndInvalidConfigs() throws Exception {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        long now = Instant.now().getEpochSecond();
        String rsaPem = toPublicKeyPem(rsaKey1.getPublic().getEncoded());
        String ecPem = toPublicKeyPem(ecP256Key1.getPublic().getEncoded());

        // 编译期配置安全校验
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("publicKey", rsaPem, "algorithm", "HS256")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("publicKey", rsaPem, "algorithm", "ES256")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("publicKey", ecPem, "algorithm", "ES384")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("publicKey", rsaPem, "algorithm", "none")));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("secret", "abc", "publicKey", rsaPem)));
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(Map.of("publicKey", rsaPem, "algorithm", "RS256", "algorithms", List.of("RS256"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "jwks", Map.of("keys", List.of(toRsaJwk("k1", "RS256", (RSAPublicKey) rsaKey1.getPublic()))),
                "algorithms", List.of("RS256", "HS256"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "jwksUri", "http://127.0.0.1:9999/jwks", "algorithm", "HS256")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "oidcIssuer", "http://127.0.0.1:9999", "algorithm", "HS512")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "jwksUri", "file:///etc/passwd")));

        RoutePlugin rsaPlugin = factory.create(Map.of("publicKey", rsaPem, "algorithm", "RS256"));
        RoutePlugin ecPlugin = factory.create(Map.of("publicKey", ecPem, "algorithm", "ES256"));
        try {
            // 1. 经典算法混淆攻击：用 RSA 公钥 PEM 字节与 DER 字节作为 HS256 密钥伪造令牌
            String forgedWithPemBytes = signHmacRawKey(
                    Map.of("alg", "HS256", "typ", "JWT"),
                    Map.of("sub", "attacker", "exp", now + 300),
                    rsaPem.getBytes(StandardCharsets.UTF_8));
            String forgedWithDerBytes = signHmacRawKey(
                    Map.of("alg", "HS256", "typ", "JWT"),
                    Map.of("sub", "attacker", "exp", now + 300),
                    rsaKey1.getPublic().getEncoded());
            assertRejected(rsaPlugin, forgedWithPemBytes);
            assertRejected(rsaPlugin, forgedWithDerBytes);

            // 2. alg:none 攻击
            String algNone = b64(JsonCodec.toJson(Map.of("alg", "none"))) + "."
                    + b64(JsonCodec.toJson(Map.of("sub", "attacker", "exp", now + 300))) + ".";
            assertRejected(rsaPlugin, algNone);
            assertRejected(ecPlugin, algNone);

            // 3. 篡改载荷与篡改签名（RS256 & ES256）
            String validRsa = signAsymmetricJwt(
                    Map.of("alg", "RS256"),
                    Map.of("sub", "alice", "exp", now + 300),
                    JwtAlgorithm.RS256,
                    rsaKey1.getPrivate());
            String[] rsaParts = validRsa.split("\\.");
            String tamperedPayload = b64(JsonCodec.toJson(Map.of("sub", "admin", "exp", now + 300)));
            assertRejected(rsaPlugin, rsaParts[0] + "." + tamperedPayload + "." + rsaParts[2]);
            assertRejected(rsaPlugin, flipLastChar(validRsa));

            // 错误密钥签发
            String wrongRsaKey = signAsymmetricJwt(
                    Map.of("alg", "RS256"),
                    Map.of("sub", "alice", "exp", now + 300),
                    JwtAlgorithm.RS256,
                    rsaKey2.getPrivate());
            assertRejected(rsaPlugin, wrongRsaKey);

            // 4. 篡改 ES256 载荷/签名与畸形 P1363 签名（截断、超长、全零、直接传 DER 而非 P1363）
            String validEc = signAsymmetricJwt(
                    Map.of("alg", "ES256"),
                    Map.of("sub", "bob", "exp", now + 300),
                    JwtAlgorithm.ES256,
                    ecP256Key1.getPrivate());
            String[] ecParts = validEc.split("\\.");
            assertRejected(ecPlugin, ecParts[0] + "." + tamperedPayload + "." + ecParts[2]);
            assertRejected(ecPlugin, flipLastChar(validEc));
            byte[] tamperedEcSig = Base64.getUrlDecoder().decode(ecParts[2]);
            tamperedEcSig[tamperedEcSig.length / 2] ^= 0x01;
            assertRejected(ecPlugin, ecParts[0] + "." + ecParts[1] + "." + b64(tamperedEcSig));

            String ecSigningInput = ecParts[0] + "." + ecParts[1];
            Signature rawDerSigner = Signature.getInstance("SHA256withECDSA");
            rawDerSigner.initSign(ecP256Key1.getPrivate());
            rawDerSigner.update(ecSigningInput.getBytes(StandardCharsets.US_ASCII));
            byte[] derBytes = rawDerSigner.sign();
            // 直接把 ASN.1 DER 签名当作 JWT 签名段（违反 RFC 7515 P1363 规范）必须拒绝
            assertRejected(ecPlugin, ecSigningInput + "." + b64(derBytes));
            // 截断为 63 字节或填充为 65 字节必须拒绝
            byte[] validP1363 = EcSignatureCodec.derToIeeeP1363(derBytes, JwtAlgorithm.ES256);
            assertRejected(ecPlugin, ecSigningInput + "." + b64(Arrays.copyOf(validP1363, 63)));
            assertRejected(ecPlugin, ecSigningInput + "." + b64(Arrays.copyOf(validP1363, 65)));
            // 全零签名必须拒绝
            assertRejected(ecPlugin, ecSigningInput + "." + b64(new byte[64]));

            // 5. 重复 alg 字段的 Header JSON 必须拒绝
            String dupAlgHeader = b64("{\"alg\":\"HS256\",\"alg\":\"RS256\"}");
            assertRejected(rsaPlugin, dupAlgHeader + "." + rsaParts[1] + "." + rsaParts[2]);
        } finally {
            rsaPlugin.close();
            ecPlugin.close();
        }
    }

    @Test
    void asymmetricVerifiedTokenCacheHitsAndRevalidatesExpAndNbf() throws Exception {
        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        AtomicLong epochClock = new AtomicLong(1_700_000_000L);
        JwtAuthPluginFactory.JwtAuthPlugin plugin = (JwtAuthPluginFactory.JwtAuthPlugin) factory.create(
                Map.of(
                        "publicKey", toPublicKeyPem(ecP256Key1.getPublic().getEncoded()),
                        "algorithm", "ES256",
                        "clockSkewSeconds", 5),
                epochClock::get);
        try {
            long exp = epochClock.get() + 60;
            String token = signAsymmetricJwt(
                    Map.of("alg", "ES256"),
                    Map.of("sub", "ec-cached", "exp", exp, "nbf", epochClock.get() - 5),
                    JwtAlgorithm.ES256,
                    ecP256Key1.getPrivate());
            assertEquals(0, plugin.cachedTokenCount());
            assertAllowed(plugin, token, "ec-cached");
            assertEquals(1, plugin.cachedTokenCount());

            // 边界前 1 秒命中缓存放行
            epochClock.set(exp + 4);
            assertAllowed(plugin, token, "ec-cached");
            assertEquals(1, plugin.cachedTokenCount());

            // 过期边界立即剔除并拒绝
            epochClock.set(exp + 5);
            assertRejected(plugin, token);
            assertEquals(0, plugin.cachedTokenCount());
        } finally {
            plugin.close();
        }
    }

    @Test
    void remoteJwksSupportsSingleFlightRotationRevocationAndUnknownKidRateLimit() throws Exception {
        AtomicReference<String> jwksBody = new AtomicReference<>(JsonCodec.toJson(Map.of(
                "keys", List.of(toRsaJwk("k1", "RS256", (RSAPublicKey) rsaKey1.getPublic())))));
        AtomicInteger jwksStatus = new AtomicInteger(200);
        AtomicInteger jwksHitCount = new AtomicInteger(0);
        AtomicLong responseDelayMs = new AtomicLong(0L);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks.json", exchange -> {
            jwksHitCount.incrementAndGet();
            long delay = responseDelayMs.get();
            if (delay > 0L) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            int status = jwksStatus.get();
            byte[] payload = jwksBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        AtomicLong nanoClock = new AtomicLong(1_000_000_000_000L);
        long now = Instant.now().getEpochSecond();
        String jwksUri = "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks.json";

        JwtAuthPluginFactory.JwtAuthPlugin plugin = (JwtAuthPluginFactory.JwtAuthPlugin) factory.create(
                Map.of(
                        "jwksUri", jwksUri,
                        "algorithms", List.of("RS256", "ES256"),
                        "jwksRefreshSeconds", 300,
                        "jwksTimeoutMs", 3000,
                        "jwksMinUnknownKidRefreshSeconds", 15),
                () -> now,
                nanoClock::get);
        try {
            // 1. 首次拉取 k1 并放行
            String tokK1 = signAsymmetricJwt(
                    Map.of("alg", "RS256", "kid", "k1"),
                    Map.of("sub", "user-k1", "exp", now + 300),
                    JwtAlgorithm.RS256,
                    rsaKey1.getPrivate());
            assertAllowed(plugin, tokK1, "user-k1");
            assertEquals(1, jwksHitCount.get(), "启动首次加载应仅发起 1 次 JWKS HTTP 请求");

            // 2. 运行时密钥轮转（服务端切换为 k2，并移除 k1），16 并发请求触发单飞刷新仅发 1 次 HTTP
            jwksBody.set(JsonCodec.toJson(Map.of(
                    "keys", List.of(toEcJwk("k2", "P-256", (ECPublicKey) ecP256Key1.getPublic())))));
            responseDelayMs.set(80L);
            String tokK2 = signAsymmetricJwt(
                    Map.of("alg", "ES256", "kid", "k2"),
                    Map.of("sub", "user-k2", "exp", now + 300),
                    JwtAlgorithm.ES256,
                    ecP256Key1.getPrivate());

            int concurrency = 16;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            List<CompletableFuture<Boolean>> futures = new ArrayList<>(concurrency);
            try {
                for (int i = 0; i < concurrency; i++) {
                    futures.add(CompletableFuture.supplyAsync(() -> {
                        ready.countDown();
                        try {
                            go.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                        StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + tokK2);
                        plugin.execute(ctx, ctx.trackingChain()).join();
                        return ctx.chainInvoked()
                                && "user-k2".equals(ctx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
                    }, pool));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                for (CompletableFuture<Boolean> f : futures) {
                    assertTrue(f.get(5, TimeUnit.SECONDS), "并发轮转期间全部 k2 合法请求均应平滑放行");
                }
            } finally {
                pool.shutdownNow();
            }
            responseDelayMs.set(0L);
            assertEquals(2, jwksHitCount.get(), "16 并发未知 kid 轮转必须单飞合并为仅 1 次远程刷新");

            // 3. k1 已被服务端移除，旧缓存版本号自动失效，k1 令牌立即被拒绝
            assertRejected(plugin, tokK1);

            // 4. 恶意随机 kid 洪水攻击：在 15 秒冷却窗口内必须 0 次穿透到远端 JWKS
            int hitsBeforeFlood = jwksHitCount.get();
            for (int i = 0; i < 40; i++) {
                String evilTok = signAsymmetricJwt(
                        Map.of("alg", "ES256", "kid", "evil-random-" + i),
                        Map.of("sub", "attacker", "exp", now + 300),
                        JwtAlgorithm.ES256,
                        ecP256Key2.getPrivate());
                assertRejected(plugin, evilTok);
            }
            assertEquals(hitsBeforeFlood, jwksHitCount.get(), "冷却期内恶意随机 kid 绝不能触发任何远程 JWKS 请求");

            // 推进 14 秒（仍小于 15 秒冷却），仍不能触发
            nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(14));
            String stillCoolingTok = signAsymmetricJwt(
                    Map.of("alg", "ES256", "kid", "evil-still-cooling"),
                    Map.of("sub", "attacker", "exp", now + 300),
                    JwtAlgorithm.ES256,
                    ecP256Key2.getPrivate());
            assertRejected(plugin, stillCoolingTok);
            assertEquals(hitsBeforeFlood, jwksHitCount.get());

            // 5. 冷却过期后远端返回 500 故障：保留旧密钥表 k2 降级兜底，已有 k2 合法令牌仍放行
            nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(2));
            jwksStatus.set(500);
            String tokK3 = signAsymmetricJwt(
                    Map.of("alg", "ES256", "kid", "k3"),
                    Map.of("sub", "user-k3", "exp", now + 300),
                    JwtAlgorithm.ES256,
                    ecP256Key2.getPrivate());
            assertRejected(plugin, tokK3);
            assertEquals(hitsBeforeFlood + 1, jwksHitCount.get());
            assertAllowed(plugin, tokK2, "user-k2");

            // 6. 远端恢复 200 并上线 k3，再过冷却后平滑拉取并放行 k3
            jwksStatus.set(200);
            jwksBody.set(JsonCodec.toJson(Map.of(
                    "keys", List.of(
                            toEcJwk("k2", "P-256", (ECPublicKey) ecP256Key1.getPublic()),
                            toEcJwk("k3", "P-256", (ECPublicKey) ecP256Key2.getPublic())))));
            nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(16));
            assertAllowed(plugin, tokK3, "user-k3");
            assertEquals(hitsBeforeFlood + 2, jwksHitCount.get());

            // 7. close() 回收资源并清空缓存
            plugin.close();
            assertEquals(0, plugin.cachedTokenCount());
        } finally {
            plugin.close();
            server.stop(0);
        }
    }

    @Test
    void oidcIssuerAutoDiscoversJwksUriAndVerifiesTokens() throws Exception {
        AtomicInteger discoveryHits = new AtomicInteger(0);
        AtomicInteger jwksHits = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuerBase = "http://127.0.0.1:" + port + "/realms/demo";
        String jwksUrl = "http://127.0.0.1:" + port + "/realms/demo/protocol/openid-connect/certs";

        server.createContext("/realms/demo/.well-known/openid-configuration", exchange -> {
            discoveryHits.incrementAndGet();
            byte[] payload = JsonCodec.toJson(Map.of(
                    "issuer", issuerBase,
                    "jwks_uri", jwksUrl)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.createContext("/realms/demo/protocol/openid-connect/certs", exchange -> {
            jwksHits.incrementAndGet();
            byte[] payload = JsonCodec.toJson(Map.of(
                    "keys", List.of(
                            toRsaJwk("oidc-rsa-1", "RS256", (RSAPublicKey) rsaKey1.getPublic()),
                            toEcJwk("oidc-ec-1", "P-384", (ECPublicKey) ecP384Key.getPublic()))))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        JwtAuthPluginFactory factory = new JwtAuthPluginFactory();
        long now = Instant.now().getEpochSecond();
        RoutePlugin plugin = factory.create(Map.of(
                "oidcIssuer", issuerBase + "/",
                "issuer", issuerBase,
                "algorithms", List.of("RS256", "ES384"),
                "jwksRefreshSeconds", 300,
                "jwksTimeoutMs", 3000));
        try {
            String rsaTok = signAsymmetricJwt(
                    Map.of("alg", "RS256", "kid", "oidc-rsa-1"),
                    Map.of("sub", "oidc-user-1", "iss", issuerBase, "exp", now + 300),
                    JwtAlgorithm.RS256,
                    rsaKey1.getPrivate());
            String ecTok = signAsymmetricJwt(
                    Map.of("alg", "ES384", "kid", "oidc-ec-1"),
                    Map.of("sub", "oidc-user-2", "iss", issuerBase, "exp", now + 300),
                    JwtAlgorithm.ES384,
                    ecP384Key.getPrivate());

            assertAllowed(plugin, rsaTok, "oidc-user-1");
            assertAllowed(plugin, ecTok, "oidc-user-2");
            assertEquals(1, discoveryHits.get(), "OIDC 发现文档应仅拉取 1 次并缓存 jwks_uri");
            assertEquals(1, jwksHits.get(), "发现 jwks_uri 后应仅拉取 1 次 JWKS");

            // 算法混淆攻击同样在 OIDC 模式下被彻底拦截
            String forgedHs256 = signHmacRawKey(
                    Map.of("alg", "HS256", "kid", "oidc-rsa-1"),
                    Map.of("sub", "attacker", "iss", issuerBase, "exp", now + 300),
                    rsaKey1.getPublic().getEncoded());
            assertRejected(plugin, forgedHs256);
        } finally {
            plugin.close();
            server.stop(0);
        }
    }

    private static void verifyEcWithPem(
            JwtAuthPluginFactory factory,
            JwtAlgorithm alg,
            KeyPair keyPair,
            long now) throws Exception {
        RoutePlugin plugin = factory.create(Map.of(
                "publicKey", toPublicKeyPem(keyPair.getPublic().getEncoded()),
                "algorithm", alg.jwtName()));
        try {
            String token = signAsymmetricJwt(
                    Map.of("alg", alg.jwtName(), "typ", "JWT"),
                    Map.of("sub", "ec-user-" + alg.jwtName(), "exp", now + 300),
                    alg,
                    keyPair.getPrivate());
            assertAllowed(plugin, token, "ec-user-" + alg.jwtName());
        } finally {
            plugin.close();
        }
    }

    private static void assertAllowed(RoutePlugin plugin, String token, String expectedSubject) {
        StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + token);
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertTrue(ctx.chainInvoked(), "预期放行合法 JWT");
        assertEquals(expectedSubject, ctx.getAttribute(JwtAuthPluginFactory.ATTR_SUBJECT));
        assertNotNull(ctx.getAttribute(JwtAuthPluginFactory.ATTR_CLAIMS));
    }

    private static void assertRejected(RoutePlugin plugin, String token) {
        StubRequestContext ctx = new StubRequestContext().header("Authorization", "Bearer " + token);
        plugin.execute(ctx, ctx.trackingChain()).join();
        assertFalse(ctx.chainInvoked(), "预期拒绝非法 JWT");
        assertEquals(401, ctx.responseStatus());
    }

    private static KeyPair generateEcKey(String curveName) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec(curveName));
        return gen.generateKeyPair();
    }

    private static String signAsymmetricJwt(
            Map<String, Object> header,
            Map<String, Object> payload,
            JwtAlgorithm alg,
            PrivateKey privateKey) throws Exception {
        String signingInput = b64(JsonCodec.toJson(header)) + "." + b64(JsonCodec.toJson(payload));
        Signature signer = Signature.getInstance(alg.jcaName());
        signer.initSign(privateKey);
        signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        byte[] sig = signer.sign();
        if (alg.family() == JwtAlgorithm.KeyFamily.EC) {
            sig = EcSignatureCodec.derToIeeeP1363(sig, alg);
        }
        return signingInput + "." + b64(sig);
    }

    private static String signHmacRawKey(
            Map<String, Object> header,
            Map<String, Object> payload,
            byte[] secretBytes) throws Exception {
        String signingInput = b64(JsonCodec.toJson(header)) + "." + b64(JsonCodec.toJson(payload));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
        byte[] sig = mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + b64(sig);
    }

    private static Map<String, Object> toRsaJwk(String kid, String alg, RSAPublicKey publicKey) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("use", "sig");
        jwk.put("kid", kid);
        if (alg != null) {
            jwk.put("alg", alg);
        }
        jwk.put("n", b64Unsigned(publicKey.getModulus()));
        jwk.put("e", b64Unsigned(publicKey.getPublicExponent()));
        return jwk;
    }

    private static Map<String, Object> toEcJwk(String kid, String crv, ECPublicKey publicKey) {
        int coordSize = JwtAlgorithm.EcCurve.fromJwkName(crv).coordinateSizeBytes();
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "EC");
        jwk.put("use", "sig");
        jwk.put("kid", kid);
        jwk.put("crv", crv);
        jwk.put("x", b64Fixed(publicKey.getW().getAffineX(), coordSize));
        jwk.put("y", b64Fixed(publicKey.getW().getAffineY(), coordSize));
        return jwk;
    }

    private static String toPublicKeyPem(byte[] x509Der) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(x509Der)
                + "\n-----END PUBLIC KEY-----";
    }

    private static String b64Unsigned(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            raw = Arrays.copyOfRange(raw, 1, raw.length);
        }
        return b64(raw);
    }

    private static String b64Fixed(BigInteger value, int size) {
        byte[] raw = value.toByteArray();
        byte[] fixed = new byte[size];
        int srcPos = raw[0] == 0 ? 1 : 0;
        int len = raw.length - srcPos;
        System.arraycopy(raw, srcPos, fixed, size - len, len);
        return b64(fixed);
    }

    private static String flipLastChar(String token) {
        return token.substring(0, token.length() - 1) + (token.endsWith("A") ? "B" : "A");
    }

    private static String b64(String text) {
        return b64(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
