package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.ProxyCachePluginFactory.ProxyCachePlugin;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.CachedResponse;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.MemoryStore;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.Store;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.SharedRedisClientRegistry;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import io.lettuce.core.resource.ClientResources;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ProxyCachePluginFactory} 单测与端到端集成测试：
 * 覆盖内存 LRU+TTL、Redis 分布式存储与故障 BYPASS 降级、HTTP Cache-Control 语义、
 * varyHeaders、大响应体截断放弃缓存以及真实 GatewayHttpServer 端到端缓存命中。
 */
class ProxyCachePluginTest {

    @TempDir
    Path tempDir;

    @Test
    void validatesConfigurationAndBinaryCodec() {
        ProxyCachePluginFactory factory = new ProxyCachePluginFactory();
        assertEquals("proxy-cache", factory.name());
        assertEquals(80, factory.defaultPriority());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("store", "disk")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("maxEntries", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("maxBodyBytes", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("ttlSeconds", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("cacheStatuses", List.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("cacheStatuses", List.of(999))));

        CachedResponse original = new CachedResponse(
                200,
                "application/json; charset=UTF-8",
                Map.of("X-Upstream", "demo", "ETag", "\"v1\""),
                "{\"hello\":\"rover\"}".getBytes(StandardCharsets.UTF_8));
        byte[] encoded = original.encode();
        CachedResponse decoded = CachedResponse.decode(encoded);
        assertNotNull(decoded);
        assertEquals(200, decoded.status());
        assertEquals("application/json; charset=UTF-8", decoded.contentType());
        assertEquals("demo", decoded.headers().get("X-Upstream"));
        assertArrayEquals(original.body(), decoded.body());
        assertNull(CachedResponse.decode(new byte[]{1, 2, 3}));
    }

    @Test
    void memoryStoreEnforcesLruBoundAndTtlExpiry() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        MemoryStore store = new MemoryStore(2, clock::get);

        CachedResponse r1 = new CachedResponse(200, "text/plain", Map.of(), "v1".getBytes(StandardCharsets.UTF_8));
        CachedResponse r2 = new CachedResponse(200, "text/plain", Map.of(), "v2".getBytes(StandardCharsets.UTF_8));
        CachedResponse r3 = new CachedResponse(200, "text/plain", Map.of(), "v3".getBytes(StandardCharsets.UTF_8));

        store.putSync("k1", r1, 10);
        store.putSync("k2", r2, 10);
        // 访问 k1 刷新 LRU 顺序，随后插入 k3 应淘汰最久未用的 k2
        assertNotNull(store.getSync("k1"));
        store.putSync("k3", r3, 10);
        assertEquals(2, store.size());
        assertNotNull(store.getSync("k1"));
        assertNull(store.getSync("k2"));
        assertNotNull(store.getSync("k3"));

        // 推进 11 秒后 TTL 过期
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
        assertNull(store.getSync("k1"));
        assertNull(store.getSync("k3"));
    }

    @Test
    void enforcesHttpCacheSemanticsVaryHeadersAndMaxBodyBytes() {
        AtomicLong clock = new AtomicLong(10_000_000_000L);
        ProxyCachePlugin plugin = ProxyCachePluginFactory.createMemoryWithClock(
                Map.of(
                        "store", "memory",
                        "ttlSeconds", 30,
                        "maxBodyBytes", 32,
                        "varyHeaders", List.of("Accept-Language")),
                clock::get);

        // 1. 首次 GET MISS -> 捕获并写入缓存，随后同键二次 GET HIT 直接短路
        AtomicInteger upstreamHits = new AtomicInteger();
        FullHttpResponse first = runEmbeddedGet(plugin, "/api/items?id=1", Map.of("Accept-Language", "zh-CN"),
                upstreamHits, 200, Map.of(), "{\"lang\":\"zh\"}");
        try {
            assertEquals(200, first.status().code());
            assertEquals("MISS", first.headers().get("X-Cache-Status"));
            assertEquals(1, upstreamHits.get());
        } finally {
            first.release();
        }

        FullHttpResponse second = runEmbeddedGet(plugin, "/api/items?id=1", Map.of("Accept-Language", "zh-CN"),
                upstreamHits, 200, Map.of(), "{\"lang\":\"should-not-hit\"}");
        try {
            assertEquals(200, second.status().code());
            assertEquals("HIT", second.headers().get("X-Cache-Status"));
            assertEquals("{\"lang\":\"zh\"}", second.content().toString(StandardCharsets.UTF_8));
            assertEquals(1, upstreamHits.get());
        } finally {
            second.release();
        }

        // 2. 不同 varyHeader (en-US) 走独立缓存键 -> MISS
        FullHttpResponse enResp = runEmbeddedGet(plugin, "/api/items?id=1", Map.of("Accept-Language", "en-US"),
                upstreamHits, 200, Map.of(), "{\"lang\":\"en\"}");
        try {
            assertEquals("MISS", enResp.headers().get("X-Cache-Status"));
            assertEquals(2, upstreamHits.get());
        } finally {
            enResp.release();
        }

        // 3. 请求携带 Cache-Control: no-cache -> BYPASS，直达上游
        FullHttpResponse noCache = runEmbeddedGet(plugin, "/api/items?id=1",
                Map.of("Accept-Language", "zh-CN", "Cache-Control", "no-cache"),
                upstreamHits, 200, Map.of(), "{\"fresh\":true}");
        try {
            assertEquals(3, upstreamHits.get());
        } finally {
            noCache.release();
        }

        // 4. 响应携带 Cache-Control: private 或 no-store 或非缓存状态码 500 -> BYPASS 且不入库
        FullHttpResponse priv = runEmbeddedGet(plugin, "/api/private", Map.of(),
                upstreamHits, 200, Map.of("Cache-Control", "private, max-age=60"), "{\"p\":1}");
        try {
            assertEquals("BYPASS", priv.headers().get("X-Cache-Status"));
        } finally {
            priv.release();
        }
        FullHttpResponse err500 = runEmbeddedGet(plugin, "/api/fail", Map.of(),
                upstreamHits, 500, Map.of(), "{\"err\":true}");
        try {
            assertEquals("BYPASS", err500.headers().get("X-Cache-Status"));
        } finally {
            err500.release();
        }

        // 5. 流式响应中途超 maxBodyBytes(32B) 立刻放弃缓存并自摘除
        EmbeddedChannel streamCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            ChannelHandlerContext ctx = streamCh.pipeline().lastContext();
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/large");
            GatewayRequestContext gw = new GatewayRequestContext(ctx, req, "/api/large");
            plugin.execute(gw, c -> {
                DefaultHttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                head.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain");
                ctx.write(head);
                ctx.write(new DefaultHttpContent(Unpooled.copiedBuffer("01234567890123456789", StandardCharsets.UTF_8)));
                ctx.writeAndFlush(new DefaultLastHttpContent(
                        Unpooled.copiedBuffer("01234567890123456789", StandardCharsets.UTF_8)));
                return CompletableFuture.completedFuture(null);
            }).join();
            assertNull(streamCh.pipeline().get(ProxyCachePluginFactory.CAPTURE_HANDLER_NAME), "完成后必须自摘除");
            assertNull(plugin.store().getSync(plugin.buildCacheKey(gw, "GET")), "超 maxBodyBytes 不得写入缓存");
            req.release();
        } finally {
            streamCh.finishAndReleaseAll();
        }

        // 6. 非 GET/HEAD (POST) -> BYPASS
        EmbeddedChannel postCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultFullHttpRequest postReq = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/items");
            GatewayRequestContext postGw = new GatewayRequestContext(postCh.pipeline().lastContext(), postReq, "/api/items");
            plugin.execute(postGw, c -> CompletableFuture.completedFuture(null)).join();
            assertTrue(postGw.responseHeaderOps().stream()
                    .anyMatch(op -> "X-Cache-Status".equals(op.name()) && "BYPASS".equals(op.value())));
            postReq.release();
        } finally {
            postCh.finishAndReleaseAll();
        }
    }

    @Test
    void redisStoreSharesClientViaRegistryAndReleasesOnZeroRefCount() {
        ProxyCachePluginFactory factory = new ProxyCachePluginFactory();
        Map<String, Object> config = Map.of(
                "store", "redis",
                "redisHost", "127.0.0.1",
                "redisPort", 26389,
                "redisDatabase", 5,
                "redisTimeoutMs", 150,
                "ttlSeconds", 30);

        List<ProxyCachePlugin> plugins = new ArrayList<>(10);
        for (int i = 0; i < 10; i++) {
            plugins.add(assertInstanceOf(ProxyCachePlugin.class, factory.create(config)));
        }

        AsyncRedisClient sharedClient = plugins.get(0).redisClient();
        assertNotNull(sharedClient);
        ClientResources sharedResources = sharedClient.clientResources();
        assertSame(SharedRedisClientRegistry.sharedClientResources(), sharedResources);
        for (int i = 1; i < plugins.size(); i++) {
            assertSame(sharedClient, plugins.get(i).redisClient(),
                    "同端点 proxy-cache 插件必须复用同一个共享 AsyncRedisClient");
            assertSame(sharedResources, plugins.get(i).redisClient().clientResources(),
                    "所有 Redis 插件必须共享同一份全局 ClientResources");
        }

        for (int i = 0; i < 9; i++) {
            plugins.get(i).close();
            assertFalse(sharedClient.isClosed(), "关闭前 9 个插件时不得关闭共享 AsyncRedisClient");
        }
        plugins.get(9).close();
        assertTrue(sharedClient.isClosed(), "最后一个插件关闭后引用计数归零，共享客户端必须干净关闭");

        // 归零回收后可透明重建，同时验证 redisUri / redisTls 透传
        ProxyCachePlugin tlsPlugin = assertInstanceOf(ProxyCachePlugin.class, factory.create(Map.of(
                "store", "redis",
                "redisUri", "rediss://127.0.0.1:26390/2",
                "redisTls", true,
                "redisTimeoutMs", 150,
                "ttlSeconds", 30)));
        try {
            assertNotSame(sharedClient, tlsPlugin.redisClient());
            assertTrue(tlsPlugin.redisClient().options().tls());
            assertEquals("rediss://127.0.0.1:26390/2", tlsPlugin.redisClient().options().uri());
            assertSame(sharedResources, tlsPlugin.redisClient().clientResources());
        } finally {
            tlsPlugin.close();
        }
        assertTrue(tlsPlugin.redisClient().isClosed());
    }

    @Test
    void asyncStoreCachesAcrossRequestsAndRedisStoreGracefullyBypassesWhenUnreachable() throws Exception {
        // 1. 异步 Store 完整覆盖 MISS -> 捕获写入 -> 二次 HIT 短路链路
        Map<String, byte[]> backing = new ConcurrentHashMap<>();
        Store asyncStubStore = new Store() {
            @Override
            public CompletableFuture<CachedResponse> getAsync(String key) {
                byte[] raw = backing.get(key);
                return CompletableFuture.completedFuture(raw == null ? null : CachedResponse.decode(raw));
            }

            @Override
            public CompletableFuture<Void> putAsync(String key, CachedResponse response, int ttlSeconds) {
                backing.put(key, response.encode());
                return CompletableFuture.completedFuture(null);
            }
        };
        ProxyCachePlugin asyncPlugin = ProxyCachePluginFactory.createWithStore(
                Map.of("store", "redis", "ttlSeconds", 30), asyncStubStore);
        AtomicInteger upstreamHits = new AtomicInteger();
        FullHttpResponse first = runEmbeddedGet(asyncPlugin, "/api/redis-item", Map.of(),
                upstreamHits, 200, Map.of(), "{\"source\":\"origin\"}");
        try {
            assertEquals("MISS", first.headers().get("X-Cache-Status"));
            assertEquals(1, upstreamHits.get());
        } finally {
            first.release();
        }

        FullHttpResponse second = runEmbeddedGet(asyncPlugin, "/api/redis-item", Map.of(),
                upstreamHits, 200, Map.of(), "{\"source\":\"origin-2\"}");
        try {
            assertEquals("HIT", second.headers().get("X-Cache-Status"));
            assertEquals("{\"source\":\"origin\"}", second.content().toString(StandardCharsets.UTF_8));
            assertEquals(1, upstreamHits.get());
        } finally {
            second.release();
        }

        // 2. 真实 Lettuce RedisStore 指向不可达端口时必须优雅 BYPASS 到上游，绝不返回 500
        int deadPort = freePort();
        ProxyCachePluginFactory factory = new ProxyCachePluginFactory();
        ProxyCachePlugin redisPlugin = assertInstanceOf(ProxyCachePlugin.class, factory.create(Map.of(
                "store", "redis",
                "redisHost", "127.0.0.1",
                "redisPort", deadPort,
                "redisTimeoutMs", 100,
                "ttlSeconds", 30)));
        try {
            EmbeddedChannel bypassCh = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            try {
                DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/redis-item");
                GatewayRequestContext gw = new GatewayRequestContext(
                        bypassCh.pipeline().lastContext(), req, "/api/redis-item");
                AtomicInteger fallbackUpstream = new AtomicInteger();
                redisPlugin.execute(gw, c -> {
                    fallbackUpstream.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);
                assertEquals(1, fallbackUpstream.get());
                assertTrue(gw.responseHeaderOps().stream()
                        .anyMatch(op -> "X-Cache-Status".equals(op.name()) && "BYPASS".equals(op.value())));
                req.release();
            } finally {
                bypassCh.finishAndReleaseAll();
            }
        } finally {
            redisPlugin.close();
        }
        assertTrue(redisPlugin.redisClient().isClosed());
    }

    @Test
    void endToEndGatewayServesCachedResponseWithoutHittingOriginAgain() throws Exception {
        AtomicInteger originCalls = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/cache", exchange -> {
            int n = originCalls.incrementAndGet();
            byte[] body = ("{\"call\":" + n + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        upstream.start();

        int upstreamPort = upstream.getAddress().getPort();
        int gatewayPort = freePort();
        RouteConfig route = new RouteConfig();
        route.setId("cache-e2e");
        route.setBusinessPrefix("/cache");
        route.setTargetUrl("http://127.0.0.1:" + upstreamPort);
        route.setPlugins(Map.of("proxy-cache", Map.of("store", "memory", "ttlSeconds", 30)));

        DatabaseConfig storage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("cache-e2e.db").toString(), null, null, null, 1);
        GatewayHttpServer gateway = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .adminEnabled(false)
                .routeOverlayPath(tempDir.resolve("cache-routes.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder().storage(storage).build())
                .build();
        try {
            gateway.start();
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            URI uri = URI.create("http://127.0.0.1:" + gatewayPort + "/cache/data");

            java.net.http.HttpResponse<String> r1 = client.send(
                    HttpRequest.newBuilder(uri).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r1.statusCode());
            assertEquals("MISS", r1.headers().firstValue("X-Cache-Status").orElse(null));
            assertEquals("{\"call\":1}", r1.body());

            java.net.http.HttpResponse<String> r2 = client.send(
                    HttpRequest.newBuilder(uri).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r2.statusCode());
            assertEquals("HIT", r2.headers().firstValue("X-Cache-Status").orElse(null));
            assertEquals("{\"call\":1}", r2.body());
            assertEquals(1, originCalls.get());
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

    private static FullHttpResponse runEmbeddedGet(
            RoutePlugin plugin,
            String uri,
            Map<String, String> reqHeaders,
            AtomicInteger upstreamHits,
            int status,
            Map<String, String> respHeaders,
            String respBody) {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
            reqHeaders.forEach((k, v) -> req.headers().set(k, v));
            GatewayRequestContext gw = new GatewayRequestContext(ctx, req, uri);
            FilterChain chain = c -> {
                upstreamHits.incrementAndGet();
                DefaultFullHttpResponse resp = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1,
                        HttpResponseStatus.valueOf(status),
                        Unpooled.copiedBuffer(respBody, StandardCharsets.UTF_8));
                resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
                respHeaders.forEach((k, v) -> resp.headers().set(k, v));
                ctx.writeAndFlush(resp);
                return CompletableFuture.completedFuture(null);
            };
            plugin.execute(gw, chain).join();
            ch.runPendingTasks();
            Object out = ch.readOutbound();
            req.release();
            assertNotNull(out, "期望输出 HTTP 响应");
            return (FullHttpResponse) out;
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
