package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.SharedRedisClientRegistry;
import com.rover.gateway.core.route.RouteConfig;
import io.lettuce.core.resource.ClientResources;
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
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 验证 Redis 分布式限流插件：
 * <ul>
 *   <li>20 个同端点插件共享同一 {@link AsyncRedisClient} 与同一全局 {@link ClientResources}，
 *       依次关闭前 19 个不关闭底层客户端，第 20 个关闭后归零回收并可重建；</li>
 *   <li>Redis 不可达时自动无感降级本地 GCRA、failOpen / failClosed 策略与绝不返回 500；</li>
 *   <li>异步完成回调切回客户端 {@link EventLoop} 安全推进链路；</li>
 *   <li>非法参数快速拦截。</li>
 * </ul>
 */
class DistributedRedisRateLimiterTest {

    @Test
    void twentyRedisRateLimitPluginsShareOneClientAndResourcesAndCloseCleanlyOnZeroRefCount() {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        Map<String, Object> config = Map.ofEntries(
                Map.entry("policy", "redis"),
                Map.entry("algorithm", "token_bucket"),
                Map.entry("key", "ip"),
                Map.entry("permitsPerSecond", 10),
                Map.entry("burst", 20),
                Map.entry("redisHost", "127.0.0.1"),
                Map.entry("redisPort", 26379),
                Map.entry("redisDatabase", 7),
                Map.entry("redisTimeoutMs", 200));

        List<RateLimitPluginFactory.DistributedRateLimitPlugin> plugins = new ArrayList<>(20);
        for (int i = 0; i < 20; i++) {
            RoutePlugin created = factory.create(config);
            plugins.add(assertInstanceOf(RateLimitPluginFactory.DistributedRateLimitPlugin.class, created));
        }

        AsyncRedisClient sharedClient = plugins.get(0).redisClient();
        ClientResources sharedResources = sharedClient.clientResources();
        assertSame(SharedRedisClientRegistry.sharedClientResources(), sharedResources);
        for (int i = 1; i < plugins.size(); i++) {
            assertSame(sharedClient, plugins.get(i).redisClient(),
                    "同端点 20 个 rate-limit 插件必须共享同一个底层 AsyncRedisClient");
            assertSame(sharedResources, plugins.get(i).redisClient().clientResources(),
                    "所有 Redis 插件必须共享同一份全局 ClientResources");
        }

        for (int i = 0; i < 19; i++) {
            plugins.get(i).close();
            assertFalse(sharedClient.isClosed(), "关闭前 19 个插件时不得关闭共享 AsyncRedisClient");
        }

        plugins.get(19).close();
        assertTrue(sharedClient.isClosed(), "第 20 个插件关闭后引用计数归零，底层客户端必须干净关闭");

        // 归零关闭后可再次透明创建全新客户端实例
        RateLimitPluginFactory.DistributedRateLimitPlugin reopened =
                assertInstanceOf(RateLimitPluginFactory.DistributedRateLimitPlugin.class, factory.create(config));
        try {
            assertNotSame(sharedClient, reopened.redisClient());
            assertFalse(reopened.redisClient().isClosed());
            assertSame(sharedResources, reopened.redisClient().clientResources());
        } finally {
            reopened.close();
        }
        assertTrue(reopened.redisClient().isClosed());
    }

    @Test
    void degradesToLocalGcraWhenRedisUnreachableWithout500() throws Exception {
        int deadPort = allocateUnusedPort();
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        RoutePlugin plugin = factory.create(Map.of(
                "policy", "redis",
                "algorithm", "token_bucket",
                "key", "ip",
                "permitsPerSecond", 0.01,
                "burst", 2,
                "redisHost", "127.0.0.1",
                "redisPort", deadPort,
                "redisTimeoutMs", 100,
                "fallbackToLocal", true,
                "failOpen", false));
        try {
            assertAllowed(plugin, new StubRequestContext().clientIp("10.9.0.1"));
            assertAllowed(plugin, new StubRequestContext().clientIp("10.9.0.1"));
            assertRejected(plugin, new StubRequestContext().clientIp("10.9.0.1"), 429);
            assertAllowed(plugin, new StubRequestContext().clientIp("10.9.0.2"));
        } finally {
            plugin.close();
        }
    }

    @Test
    void respectsFallbackToLocalFalseWithFailOpenAndFailClosedModes() throws Exception {
        RateLimitPluginFactory factory = new RateLimitPluginFactory();
        int deadPort = allocateUnusedPort();

        // 1. fallbackToLocal=false 且 failOpen=true -> 直接放行，绝不报 500
        RoutePlugin failOpenPlugin = factory.create(Map.of(
                "policy", "redis",
                "redisHost", "127.0.0.1",
                "redisPort", deadPort,
                "redisTimeoutMs", 100,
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
                "redisTimeoutMs", 100,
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
        int deadPort = allocateUnusedPort();
        try {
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
                    "redisPort", deadPort,
                    "redisTimeoutMs", 100,
                    "fallbackToLocal", true));
            try {
                AtomicBoolean resumedOnClientLoop = new AtomicBoolean();
                plugin.execute(gwCtx, ctx -> {
                    resumedOnClientLoop.set(clientLoop.inEventLoop());
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertTrue(resumedOnClientLoop.get(),
                        "Redis 异步回调（含故障降级）必须切回客户端通道所在 EventLoop 执行后续链路");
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
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisUri", "http://bad-uri")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "policy", "redis", "redisClusterNodes", List.of("invalid-node-no-port"))));
    }

    private static int allocateUnusedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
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
