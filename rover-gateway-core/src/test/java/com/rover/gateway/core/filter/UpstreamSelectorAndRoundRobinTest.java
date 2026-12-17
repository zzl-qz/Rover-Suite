package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.loadbalance.IpHashLoadBalancer;
import com.rover.gateway.core.loadbalance.RoundRobinLoadBalancer;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.proxy.ProxyOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteTarget;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 验证 UpstreamSelector 单实例快路径/静态缓存/hasSibling、RoundRobinLoadBalancer 分片轮询
 * 以及 ProxyForwardFilter 直连无重试路径与 StreamOwner 缓存的语义一致性。
 */
class UpstreamSelectorAndRoundRobinTest {

    @Test
    void singleInstanceStaticRouteBypassesLoadBalancerAndReusesCachedResult() {
        RouteConfig route = staticRoute("single-svc", "/api/single", "http://127.0.0.1:18081");
        StaticUpstreamCluster.rebuild(List.of(route));

        AtomicInteger lbChooseCalls = new AtomicInteger();
        LoadBalancer spyLb = new LoadBalancer() {
            @Override
            public String name() {
                return "spy";
            }

            @Override
            public ServiceInstance choose(LoadBalanceContext context) {
                lbChooseCalls.incrementAndGet();
                return context.getInstances().get(0);
            }
        };

        UpstreamSelector selector = new UpstreamSelector(DiscoveryType.STATIC, null, spyLb, null, null);
        GatewayRequestContext ctx = createContext("/api/single", false);

        ChosenUpstream first = selector.select(route, null, ctx, Set.of());
        ChosenUpstream second = selector.select(route, null, ctx, Set.of());

        assertNotNull(first);
        assertSame(first, second, "静态单实例路由应复用预构造的 ChosenUpstream");
        assertEquals("http://127.0.0.1:18081", first.baseUrl());
        assertEquals("127.0.0.1:18081", UpstreamSelector.hostPortOf(first.instance()));
        assertEquals(0, lbChooseCalls.get(), "单候选实例应短路跳过 LoadBalancer.choose()");
        assertFalse(selector.hasSibling(route, null, first.instance()), "单实例路由 hasSibling 必为 false");
        assertTrue(ctx.phaseCostsMillis().isEmpty(), "trace 关闭时不得记录阶段耗时");
    }

    @Test
    void multiInstanceSelectorBalancesAcrossInstancesAndDetectsSiblings() {
        RouteConfig route = new RouteConfig();
        route.setId("multi-svc");
        route.setBusinessPrefix("/api/multi");
        route.setTargetUrls(List.of("http://127.0.0.1:18081", "http://127.0.0.1:18082", "http://127.0.0.1:18083"));
        StaticUpstreamCluster.rebuild(List.of(route));

        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null);
        GatewayRequestContext ctx = createContext("/api/multi", false);

        ChosenUpstream c1 = selector.select(route, null, ctx, Set.of());
        ChosenUpstream c2 = selector.select(route, null, ctx, Set.of());
        ChosenUpstream c3 = selector.select(route, null, ctx, Set.of());
        assertNotNull(c1);
        assertNotNull(c2);
        assertNotNull(c3);
        assertEquals(3, Set.of(c1.baseUrl(), c2.baseUrl(), c3.baseUrl()).size(),
                "3 实例轮询连续 3 次应覆盖全部 3 个实例");
        assertTrue(selector.hasSibling(route, null, c1.instance()));

        // exclude 掉前两台后只剩第三台，应走单候选快路径直接命中剩余实例
        ChosenUpstream remaining = selector.select(
                route, null, ctx,
                Set.of(UpstreamSelector.hostPortOf(c1.instance()), UpstreamSelector.hostPortOf(c2.instance())));
        assertNotNull(remaining);
        assertEquals(c3.baseUrl(), remaining.baseUrl());

        // IpHashLoadBalancer 多实例场景必须正常收到客户端 IP 语义而不抛出空指针
        UpstreamSelector ipHashSelector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new IpHashLoadBalancer(), null, null);
        ChosenUpstream ipChosen1 = ipHashSelector.select(route, null, ctx, Set.of());
        ChosenUpstream ipChosen2 = ipHashSelector.select(route, null, ctx, Set.of());
        assertNotNull(ipChosen1);
        assertEquals(ipChosen1.baseUrl(), ipChosen2.baseUrl());
    }

    @Test
    void singleTargetResolveAndMutationInvalidationStayExact() {
        RouteConfig singleTargetRoute = new RouteConfig();
        singleTargetRoute.setId("dyn-single");
        singleTargetRoute.setBusinessPrefix("/api/dyn");
        RouteTarget v1 = new RouteTarget("order-svc", "v1", 100);
        singleTargetRoute.setTargets(List.of(v1));

        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null);
        // channelContext 为 null 仍可安全解析单目标（无需读取客户端 IP）
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/dyn");
        GatewayRequestContext nullChanCtx = new GatewayRequestContext(null, req, "/api/dyn");
        assertSame(v1, selector.resolveTarget(singleTargetRoute, nullChanCtx));

        RouteConfig zeroWeightRoute = new RouteConfig();
        zeroWeightRoute.setId("dyn-zero");
        zeroWeightRoute.setBusinessPrefix("/api/zero");
        zeroWeightRoute.setTargets(List.of(new RouteTarget("order-svc", "v1", 0)));
        assertNull(selector.resolveTarget(zeroWeightRoute, nullChanCtx));

        // 验证 StaticRouteEntry 与 hostPortOf 缓存在字段变更后自动失效刷新
        RouteConfig mutableRoute = staticRoute("mut-svc", "/api/mut", "http://127.0.0.1:19001");
        StaticUpstreamCluster.rebuild(List.of(mutableRoute));
        ChosenUpstream before = selector.select(mutableRoute, null, nullChanCtx, Set.of());
        assertEquals("http://127.0.0.1:19001", before.baseUrl());

        mutableRoute.setTargetUrl("http://127.0.0.1:19002");
        StaticUpstreamCluster.rebuild(List.of(mutableRoute));
        ChosenUpstream after = selector.select(mutableRoute, null, nullChanCtx, Set.of());
        assertEquals("http://127.0.0.1:19002", after.baseUrl());

        ServiceInstance mutableInst = new ServiceInstance();
        mutableInst.setHost("10.0.0.1");
        mutableInst.setPort(8080);
        assertEquals("10.0.0.1:8080", UpstreamSelector.hostPortOf(mutableInst));
        mutableInst.setPort(9090);
        assertEquals("10.0.0.1:9090", UpstreamSelector.hostPortOf(mutableInst));
    }

    @Test
    void roundRobinLoadBalancerSingleShortCircuitAndConcurrentBalance() throws Exception {
        RoundRobinLoadBalancer lb = new RoundRobinLoadBalancer();
        ServiceInstance i1 = instance("10.0.0.1", 8081);
        ServiceInstance i2 = instance("10.0.0.2", 8082);
        ServiceInstance i3 = instance("10.0.0.3", 8083);

        // 单实例直接短路
        LoadBalanceContext singleCtx = LoadBalanceContext.of("single", List.of(i1), null, null);
        for (int i = 0; i < 10; i++) {
            assertSame(i1, lb.choose(singleCtx));
        }

        // 多线程高并发轮询分布均衡
        List<ServiceInstance> cluster = List.of(i1, i2, i3);
        LoadBalanceContext multiCtx = LoadBalanceContext.of("cluster-a", cluster, null, null);
        int threads = 4;
        int perThread = 3_000;
        AtomicInteger[] hits = new AtomicInteger[] {
                new AtomicInteger(), new AtomicInteger(), new AtomicInteger()
        };
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        for (int k = 0; k < perThread; k++) {
                            ServiceInstance chosen = lb.choose(multiCtx);
                            hits[chosen.getPort() - 8081].incrementAndGet();
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        int expectedPerInstance = (threads * perThread) / cluster.size();
        for (AtomicInteger hit : hits) {
            assertEquals(expectedPerInstance, hit.get(), "每个线程完整轮询整数倍时各实例命中应严格均衡");
        }
    }

    @Test
    void proxyForwardDirectPathCachesStreamOwnerAndPropagatesErrors() {
        RouteConfig route = staticRoute("direct-svc", "/api/direct", "http://127.0.0.1:18090");
        route.setResourceUid("uid-1");
        route.setGeneration(1L);
        StaticUpstreamCluster.rebuild(List.of(route));

        List<ProxyOptions.StreamOwner> capturedOwners = new ArrayList<>();
        AtomicReference<RuntimeException> failureToThrow = new AtomicReference<>();
        HttpProxyClient stubProxy = new HttpProxyClient((Void) null) {
            @Override
            public CompletableFuture<ProxyResult> forwardAsync(
                    ChannelHandlerContext clientCtx,
                    HttpRequest request,
                    String targetUrl,
                    InboundBodyPipe body,
                    boolean writeClientError,
                    ProxyOptions options) {
                capturedOwners.add(options.owner());
                RuntimeException fail = failureToThrow.get();
                if (fail != null) {
                    return CompletableFuture.failedFuture(fail);
                }
                return CompletableFuture.completedFuture(ProxyResult.upstream(200, 2L));
            }
        };

        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null);
        ProxyForwardFilter filter = new ProxyForwardFilter(
                stubProxy, selector, new RoundRobinLoadBalancer(), null, null, null);

        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            GatewayRequestContext ctx1 = createContext(ch.pipeline().firstContext(), "/api/direct/a", false);
            ctx1.setRoute(route);
            ctx1.setChosenUpstream(selector.select(route, null, ctx1, Set.of()));
            filter.doFilter(ctx1, c -> CompletableFuture.completedFuture(null)).join();

            GatewayRequestContext ctx2 = createContext(ch.pipeline().firstContext(), "/api/direct/b", false);
            ctx2.setRoute(route);
            ctx2.setChosenUpstream(selector.select(route, null, ctx2, Set.of()));
            filter.doFilter(ctx2, c -> CompletableFuture.completedFuture(null)).join();

            assertEquals(2, capturedOwners.size());
            assertSame(capturedOwners.get(0), capturedOwners.get(1), "同路由同实例应复用缓存的 StreamOwner");
            assertNotNull(capturedOwners.get(0).isolationKey());
            assertTrue(ctx1.phaseCostsMillis().isEmpty(), "trace 关闭时 ProxyForwardFilter 不记录阶段耗时");

            // generation 变更后缓存失效重建
            route.setGeneration(2L);
            GatewayRequestContext ctx3 = createContext(ch.pipeline().firstContext(), "/api/direct/c", false);
            ctx3.setRoute(route);
            ctx3.setChosenUpstream(selector.select(route, null, ctx3, Set.of()));
            filter.doFilter(ctx3, c -> CompletableFuture.completedFuture(null)).join();
            assertNotSame(capturedOwners.get(0), capturedOwners.get(2));
            assertEquals(2L, capturedOwners.get(2).generation());

            // 异常传播一致性验证
            IllegalStateException expected = new IllegalStateException("upstream boom");
            failureToThrow.set(expected);
            GatewayRequestContext failCtx = createContext(ch.pipeline().firstContext(), "/api/direct/err", false);
            failCtx.setRoute(route);
            failCtx.setChosenUpstream(selector.select(route, null, failCtx, Set.of()));
            CompletionException thrown = assertThrows(CompletionException.class,
                    () -> filter.doFilter(failCtx, c -> CompletableFuture.completedFuture(null)).join());
            assertSame(expected, thrown.getCause());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void proxyForwardJoinUrlCachesHotTargetsAndPreservesEdgeSemantics() {
        // 1. 热路径拼接结果缓存复用（含普通路径、带 query 与带 stripPrefix）
        String base = "http://127.0.0.1:8081";
        String first = ProxyForwardFilter.joinUrl(base, "/api/orders", "/api/orders", null);
        String second = ProxyForwardFilter.joinUrl(base, new String("/api/orders"), new String("/api/orders"), null);
        assertEquals("http://127.0.0.1:8081/api/orders", first);
        assertSame(first, second, "重复热路径 joinUrl 应返回同一缓存字符串");

        String rewritten1 = ProxyForwardFilter.joinRewrittenUrl(base, "/v2/orders?page=1");
        String rewritten2 = ProxyForwardFilter.joinRewrittenUrl(base, new String("/v2/orders?page=1"));
        assertEquals("http://127.0.0.1:8081/v2/orders?page=1", rewritten1);
        assertSame(rewritten1, rewritten2, "重复热路径 joinRewrittenUrl 应返回同一缓存字符串");

        // 2. 边界语义 100% 精确：尾斜杠、缺前导斜杠、空路径、stripPrefix 精确剥离/非完整段不剥离、多协议
        assertEquals("http://127.0.0.1:8081/users/1?a=1",
                ProxyForwardFilter.joinUrl("http://127.0.0.1:8081/", "/api/users/1?a=1", "/api/users/1", "/api"));
        assertEquals("http://127.0.0.1:8081/?debug=1",
                ProxyForwardFilter.joinUrl("http://127.0.0.1:8081", "/api?debug=1", "/api", " /api/ "));
        assertEquals("http://127.0.0.1:8081/api2/items",
                ProxyForwardFilter.joinUrl("http://127.0.0.1:8081", "/api2/items", "/api2/items", "/api"));
        assertEquals("http://127.0.0.1:8081/",
                ProxyForwardFilter.joinUrl("http://127.0.0.1:8081/", "", "", null));
        assertEquals("http://127.0.0.1:8081/no-slash",
                ProxyForwardFilter.joinUrl("http://127.0.0.1:8081/", "no-slash", "no-slash", null));
        assertEquals("http://127.0.0.1:8081/rewritten",
                ProxyForwardFilter.joinRewrittenUrl("http://127.0.0.1:8081/", "rewritten"));
        assertEquals("h2c://127.0.0.1:9090/grpc.Echo/Say",
                ProxyForwardFilter.joinUrl("h2c://127.0.0.1:9090", "/grpc.Echo/Say", "/grpc.Echo/Say", null));
        assertEquals("grpcs://backend.local:9443/pkg.Svc/Call?x=1",
                ProxyForwardFilter.joinUrl("grpcs://backend.local:9443", "/pkg.Svc/Call?x=1", "/pkg.Svc/Call", null));
    }

    @Test
    void upstreamSelectorCachesStaticMultiInstanceAndDynamicSchemeBaseUrls() {
        // 1. 静态多实例路由复用预构建 ChosenUpstream，消除每请求对象分配
        RouteConfig route = new RouteConfig();
        route.setId("multi-cache-svc");
        route.setBusinessPrefix("/api/mc");
        route.setTargetUrls(List.of("http://127.0.0.1:18101", "http://127.0.0.1:18102"));
        StaticUpstreamCluster.rebuild(List.of(route));

        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null);
        GatewayRequestContext ctx = createContext("/api/mc", false);
        ChosenUpstream r1 = selector.select(route, null, ctx, Set.of());
        ChosenUpstream r2 = selector.select(route, null, ctx, Set.of());
        ChosenUpstream r3 = selector.select(route, null, ctx, Set.of());
        ChosenUpstream r4 = selector.select(route, null, ctx, Set.of());
        assertNotSame(r1, r2);
        assertSame(r1, r3, "静态多实例轮询回绕到同实例时应复用预构建 ChosenUpstream");
        assertSame(r2, r4);

        // 2. 动态发现实例带 metadata（scheme/protocol/普通标签）缓存 baseUrl 且随变更自动失效
        ServiceInstance h2cInst = instance("10.1.0.2", 9090);
        h2cInst.getMetadata().put("scheme", "h2c");
        String h2cBase1 = UpstreamSelector.cachedBaseUrlOf(h2cInst);
        String h2cBase2 = UpstreamSelector.cachedBaseUrlOf(h2cInst);
        assertEquals("h2c://10.1.0.2:9090", h2cBase1);
        assertSame(h2cBase1, h2cBase2, "动态发现 scheme=h2c 实例应缓存 baseUrl 零重复拼接");

        h2cInst.getMetadata().put("scheme", "grpcs");
        assertEquals("grpcs://10.1.0.2:9090", UpstreamSelector.cachedBaseUrlOf(h2cInst));

        ServiceInstance taggedHttp = instance("10.1.0.3", 8080);
        taggedHttp.getMetadata().put("version", "v1");
        String taggedBase1 = UpstreamSelector.cachedBaseUrlOf(taggedHttp);
        String taggedBase2 = UpstreamSelector.cachedBaseUrlOf(taggedHttp);
        assertEquals("http://10.1.0.3:8080", taggedBase1);
        assertSame(taggedBase1, taggedBase2, "含普通 metadata 标签的 HTTP 实例应复用 httpBaseUrl");
    }

    private static RouteConfig staticRoute(String id, String prefix, String targetUrl) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl(targetUrl);
        return route;
    }

    private static ServiceInstance instance(String host, int port) {
        ServiceInstance inst = new ServiceInstance();
        inst.setHost(host);
        inst.setPort(port);
        inst.setInstanceId(host + ":" + port);
        return inst;
    }

    private static GatewayRequestContext createContext(String path, boolean traceEnabled) {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            return createContext(ch.pipeline().firstContext(), path, traceEnabled);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static GatewayRequestContext createContext(
            ChannelHandlerContext channelCtx, String path, boolean traceEnabled) {
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
        GatewayRequestContext ctx = new GatewayRequestContext(channelCtx, req, path);
        ctx.setTraceEnabled(traceEnabled);
        return ctx;
    }
}
