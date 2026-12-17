package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.EmbeddedMockRedisServer;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.route.RouteConfig;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 验证 Redis 分布式集群限流（多实例共享配额、令牌桶与滑动窗口、Redis 宕机/超时无感降级本地 GCRA、
 * 恢复后自动切回 Redis、failOpen/failClosed 策略与回调切回客户端 EventLoop 安全推进链路）。
 */
class DistributedRedisRateLimiterTest {

    @Test
    void multiplePluginInstancesShareExactClusterQuotaForTokenBucketAndSlidingWindow() throws Exception {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        try (EmbeddedMockRedisServer redis = new EmbeddedMockRedisServer()) {
            // 1. 两个独立插件实例模拟两个网关节点，共享同一 Redis 令牌桶配额（burst=3）
            Map<String, Object> tbConfig = Map.ofEntries(
                    Map.entry("policy", "redis"),
                    Map.entry("algorithm", "token_bucket"),
                    Map.entry("key", "ip"),
                    Map.entry("permitsPerSecond", 0.01),
                    Map.entry("burst", 3),
                    Map.entry("status", 429),
                    Map.entry("message", "Cluster Rate Limited"),
                    Map.entry("redisHost", "127.0.0.1"),
                    Map.entry("redisPort", redis.port()),
                    Map.entry("redisTimeoutMs", 300),
                    Map.entry("redisKeyPrefix", "rover:test:tb:"));
            RoutePlugin nodeA = factory.create(tbConfig);
            RoutePlugin nodeB = factory.create(tbConfig);
            try {
                assertAllowed(nodeA, new StubRequestContext().clientIp("10.1.0.1"));
                assertAllowed(nodeB, new StubRequestContext().clientIp("10.1.0.1"));
                assertAllowed(nodeA, new StubRequestContext().clientIp("10.1.0.1"));

                // 第 4 次跨节点请求必须精准触发 429 与 Retry-After
                StubRequestContext fourth = new StubRequestContext().clientIp("10.1.0.1");
                nodeB.execute(fourth, fourth.trackingChain()).get(3, TimeUnit.SECONDS);
                assertFalse(fourth.chainInvoked());
                assertEquals(429, fourth.responseStatus());
                assertEquals("Cluster Rate Limited", fourth.responseBody());
                assertNotNull(fourth.responseHeaders().get("Retry-After"));

                // 不同 IP 拥有独立集群配额
                assertAllowed(nodeB, new StubRequestContext().clientIp("10.1.0.2"));
            } finally {
                nodeA.close();
                nodeB.close();
            }

            // 2. 滑动窗口跨节点共享配额（limit=2, windowSeconds=60）
            Map<String, Object> swConfig = Map.of(
                    "policy", "redis",
                    "algorithm", "sliding_window",
                    "key", "header:X-Tenant",
                    "limit", 2,
                    "windowSeconds", 60,
                    "redisHost", "127.0.0.1",
                    "redisPort", redis.port(),
                    "redisTimeoutMs", 300,
                    "redisKeyPrefix", "rover:test:sw:");
            RoutePlugin swNodeA = factory.create(swConfig);
            RoutePlugin swNodeB = factory.create(swConfig);
            try {
                assertAllowed(swNodeA, new StubRequestContext().header("X-Tenant", "t-alpha"));
                assertAllowed(swNodeB, new StubRequestContext().header("X-Tenant", "t-alpha"));
                assertRejected(swNodeA, new StubRequestContext().header("X-Tenant", "t-alpha"), 429);
                assertAllowed(swNodeB, new StubRequestContext().header("X-Tenant", "t-beta"));
            } finally {
                swNodeA.close();
                swNodeB.close();
            }
        }
    }

    @Test
    void fallsBackToLocalGcraOnRedisCrashAndTimeoutWithout500AndAutoRecovers() throws Exception {
        try (EmbeddedMockRedisServer redis = new EmbeddedMockRedisServer();
             AsyncRedisClient client = new AsyncRedisClient(RedisClientOptions.builder()
                     .host("127.0.0.1")
                     .port(redis.port())
                     .commandTimeoutMillis(60)
                     .connectTimeoutMillis(80)
                     .build())) {

            RouteRateLimiter localGcra = new RouteRateLimiter.TokenBucket(0.01d, 2);
            DistributedRedisRateLimiter limiter = DistributedRedisRateLimiter.tokenBucket(
                    client, false, 0.01d, 2, "rover:rl:recover:", localGcra, true, false);

            // 阶段 1：Redis 正常 -> 消耗 2 个集群令牌，第 3 个被 Redis 限流
            DistributedRedisRateLimiter.Decision d1 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision d2 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision d3 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            assertTrue(d1.allowed() && !d1.degraded());
            assertTrue(d2.allowed() && !d2.degraded());
            assertFalse(d3.allowed());
            assertFalse(d3.degraded());
            assertTrue(d3.retryAfterMillis() > 0L);
            assertEquals(3L, limiter.redisSuccessCount());
            assertEquals(0L, limiter.fallbackCount());

            // 阶段 2：Redis 宕机 -> 无感降级到本地 GCRA（burst=2），绝不抛异常/500
            redis.stopAccepting();
            DistributedRedisRateLimiter.Decision fb1 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision fb2 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision fb3 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            assertTrue(fb1.allowed() && fb1.degraded());
            assertTrue(fb2.allowed() && fb2.degraded());
            assertFalse(fb3.allowed());
            assertTrue(fb3.degraded());
            assertEquals(3L, limiter.fallbackCount());

            // 阶段 3：Redis 重启恢复（清空状态） -> 自动切回 Redis 集群限流
            redis.flushAll();
            redis.restart();
            DistributedRedisRateLimiter.Decision rec1 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision rec2 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision rec3 = limiter.tryAcquireAsync("k1").get(3, TimeUnit.SECONDS);
            assertTrue(rec1.allowed() && !rec1.degraded());
            assertTrue(rec2.allowed() && !rec2.degraded());
            assertFalse(rec3.allowed());
            assertFalse(rec3.degraded());
            assertEquals(6L, limiter.redisSuccessCount());

            // 阶段 4：Redis 慢响应超时 -> 迅速降级本地 GCRA（使用新 key k2，本地 burst=2）
            redis.setArtificialDelayMillis(300L);
            DistributedRedisRateLimiter.Decision to1 = limiter.tryAcquireAsync("k2").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision to2 = limiter.tryAcquireAsync("k2").get(3, TimeUnit.SECONDS);
            DistributedRedisRateLimiter.Decision to3 = limiter.tryAcquireAsync("k2").get(3, TimeUnit.SECONDS);
            assertTrue(to1.allowed() && to1.degraded());
            assertTrue(to2.allowed() && to2.degraded());
            assertFalse(to3.allowed());
            assertTrue(to3.degraded());

            // 5. 取消延迟 -> 再次自动切回 Redis
            redis.setArtificialDelayMillis(0L);
            DistributedRedisRateLimiter.Decision healthyAgain = limiter.tryAcquireAsync("k2").get(3, TimeUnit.SECONDS);
            assertTrue(healthyAgain.allowed() && !healthyAgain.degraded());
        }
    }

    @Test
    void pluginWithAuthAndDatabaseClosesOwnedRedisClientCleanly() throws Exception {
        try (EmbeddedMockRedisServer redis = new EmbeddedMockRedisServer()) {
            redis.requireAuth("gw-user", "gw-pass");
            RoutePlugin plugin = new RateLimitPluginFactory().create(Map.ofEntries(
                    Map.entry("policy", "redis"),
                    Map.entry("algorithm", "token_bucket"),
                    Map.entry("key", "path"),
                    Map.entry("permitsPerSecond", 0.01),
                    Map.entry("burst", 1),
                    Map.entry("redisHost", "127.0.0.1"),
                    Map.entry("redisPort", redis.port()),
                    Map.entry("redisUsername", "gw-user"),
                    Map.entry("redisPassword", "gw-pass"),
                    Map.entry("redisDatabase", 3),
                    Map.entry("redisTimeoutMs", 300)));
            try {
                assertAllowed(plugin, new StubRequestContext().path("/v1/pay"));
                assertRejected(plugin, new StubRequestContext().path("/v1/pay"), 429);
                assertAllowed(plugin, new StubRequestContext().path("/v1/order"));
            } finally {
                plugin.close();
            }

            // 验证 DistributedRedisRateLimiter.close() 在 ownsClient=true 时关闭内部 AsyncRedisClient
            AsyncRedisClient owned = new AsyncRedisClient(RedisClientOptions.builder()
                    .host("127.0.0.1")
                    .port(redis.port())
                    .username("gw-user")
                    .password("gw-pass")
                    .database(3)
                    .commandTimeoutMillis(300)
                    .build());
            DistributedRedisRateLimiter limiter = DistributedRedisRateLimiter.slidingWindow(
                    owned, true, 10, 60, "rover:rl:", null, false, true);
            assertFalse(owned.isClosed());
            limiter.close();
            assertTrue(owned.isClosed());
        }
    }

    @Test
    void respectsFallbackToLocalFalseWithFailOpenAndFailClosedModes() throws Exception {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        // 使用不可达端口（启动后立即关闭拿到空闲端口）
        int deadPort;
        try (EmbeddedMockRedisServer temp = new EmbeddedMockRedisServer()) {
            deadPort = temp.port();
        }

        // 1. fallbackToLocal=false 且 failOpen=true -> 直接放行，绝不报 500
        RoutePlugin failOpenPlugin = factory.create(Map.of(
                "policy", "redis",
                "redisHost", "127.0.0.1",
                "redisPort", deadPort,
                "redisTimeoutMs", 50,
                "fallbackToLocal", false,
                "failOpen", true));
        try {
            assertAllowed(failOpenPlugin, new StubRequestContext());
            assertAllowed(failOpenPlugin, new StubRequestContext());
        } finally {
            failOpenPlugin.close();
        }

        // 2. fallbackToLocal=false 且 failOpen=false -> 限流拒绝（429），绝不报 500
        RoutePlugin failClosedPlugin = factory.create(Map.of(
                "policy", "redis",
                "redisHost", "127.0.0.1",
                "redisPort", deadPort,
                "redisTimeoutMs", 50,
                "fallbackToLocal", false,
                "failOpen", false,
                "status", 429,
                "message", "Redis Down Reject"));
        try {
            StubRequestContext ctx = new StubRequestContext();
            failClosedPlugin.execute(ctx, ctx.trackingChain()).get(3, TimeUnit.SECONDS);
            assertFalse(ctx.chainInvoked());
            assertEquals(429, ctx.responseStatus());
            assertEquals("Redis Down Reject", ctx.responseBody());
        } finally {
            failClosedPlugin.close();
        }
    }

    @Test
    void resumesFilterChainBackOnClientEventLoopThread() throws Exception {
        NioEventLoopGroup clientGroup = new NioEventLoopGroup(1);
        NioEventLoopGroup serverGroup = new NioEventLoopGroup(1);
        Channel dummyServer = null;
        Channel clientChannel = null;
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/orders");
        try (EmbeddedMockRedisServer redis = new EmbeddedMockRedisServer()) {
            AtomicReference<ChannelHandlerContext> capturedCtx = new AtomicReference<>();
            CountDownLatch ctxReady = new CountDownLatch(1);

            dummyServer = new ServerBootstrap()
                    .group(serverGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            // 仅用于建立真实客户端 Netty Channel 与 EventLoop
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
            int dummyPort = ((InetSocketAddress) dummyServer.localAddress()).getPort();

            clientChannel = new Bootstrap()
                    .group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    capturedCtx.set(ctx);
                                    ctxReady.countDown();
                                }
                            });
                        }
                    })
                    .connect("127.0.0.1", dummyPort)
                    .sync()
                    .channel();
            assertTrue(ctxReady.await(3, TimeUnit.SECONDS));

            EventLoop clientLoop = clientChannel.eventLoop();
            GatewayRequestContext gwCtx = new GatewayRequestContext(capturedCtx.get(), req, "/orders");
            RouteConfig route = new RouteConfig();
            route.setId("route-orders");
            gwCtx.setRoute(route);

            RoutePlugin plugin = new RateLimitPluginFactory().create(Map.of(
                    "policy", "redis",
                    "key", "route",
                    "permitsPerSecond", 10,
                    "burst", 5,
                    "redisHost", "127.0.0.1",
                    "redisPort", redis.port(),
                    "redisTimeoutMs", 300));
            try {
                AtomicBoolean resumedOnClientLoop = new AtomicBoolean();
                plugin.execute(gwCtx, ctx -> {
                    resumedOnClientLoop.set(clientLoop.inEventLoop());
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertTrue(resumedOnClientLoop.get(), "Redis 异步回调必须切回客户端通道所在 EventLoop 执行后续链路");
            } finally {
                plugin.close();
            }
        } finally {
            req.release();
            if (clientChannel != null) {
                clientChannel.close().syncUninterruptibly();
            }
            if (dummyServer != null) {
                dummyServer.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0L, 200L, TimeUnit.MILLISECONDS).syncUninterruptibly();
            serverGroup.shutdownGracefully(0L, 200L, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    void rejectsInvalidRedisPolicyConfigs() {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("policy", "memcached")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("policy", "  ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisHost", "  ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisPort", 70_000)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisDatabase", -1)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisTimeoutMs", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisKeyPrefix", "  ")));
    }

    private static void assertAllowed(RoutePlugin plugin, StubRequestContext ctx) throws Exception {
        plugin.execute(ctx, ctx.trackingChain()).get(3, TimeUnit.SECONDS);
        assertTrue(ctx.chainInvoked(), "预期放行但被限流: status=" + ctx.responseStatus());
    }

    private static void assertRejected(RoutePlugin plugin, StubRequestContext ctx, int expectedStatus) throws Exception {
        plugin.execute(ctx, ctx.trackingChain()).get(3, TimeUnit.SECONDS);
        assertFalse(ctx.chainInvoked(), "预期被限流拒绝但放行了");
        assertEquals(expectedStatus, ctx.responseStatus());
    }
}
