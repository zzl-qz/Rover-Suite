package com.rover.gateway.core.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.filter.GatewayContextKeys;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.filter.RouteMatchFilter;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * 压缩段基数树（RadixRouteTree）、RouteMatcher 与 RouteMatchFilter 全维度匹配与性能基准测试。
 */
class RadixRouteTreeTest {

    @Test
    void exactPathMatchesOnlyExactString() {
        RouteConfig exactHealth = route("exact-health", "=/api/health");
        RouteConfig exactRoot = route("exact-root", "=/");
        RouteConfig fallbackRoot = route("root-prefix", "/");
        RouteMatcher matcher = new RouteMatcher(List.of(fallbackRoot, exactHealth, exactRoot));

        assertEquals("exact-health", matcher.match("/api/health").getId());
        assertEquals("root-prefix", matcher.match("/api/health/detail").getId());
        assertEquals("root-prefix", matcher.match("/api/health/").getId());
        assertEquals("exact-root", matcher.match("/").getId());
        assertEquals("root-prefix", matcher.match("/other").getId());
    }

    @Test
    void legacyPrefixMatchingStaysFullyCompatible() {
        RouteConfig root = route("root", "/");
        RouteConfig api = route("api", "/api");
        RouteConfig order = route("order", "/api/order");
        RouteConfig orderDetail = route("order-detail", "/api/order/detail");
        RouteMatcher matcher = new RouteMatcher(List.of(root, api, order, orderDetail));

        assertEquals("order", matcher.match("/api/order").getId());
        assertEquals("order", matcher.match("/api/order/").getId());
        assertEquals("order", matcher.match("/api/order/123").getId());
        assertEquals("order-detail", matcher.match("/api/order/detail").getId());
        assertEquals("order-detail", matcher.match("/api/order/detail/99").getId());
        assertEquals("api", matcher.match("/api/orders").getId(), "前缀边界必须按段切分，/api/order 不能误匹配 /api/orders");
        assertEquals("root", matcher.match("/unknown").getId());
        assertNull(matcher.match((String) null));
        assertNull(matcher.match((RouteMatchRequest) null));
        assertNull(matcher.match(""));
        assertNull(matcher.match("relative/path"));
    }

    @Test
    void parametricAndMultiParamRoutesExtractPathParams() {
        RouteConfig user = route("user-by-id", "/api/users/:id");
        RouteConfig userOrder = route("user-order", "/api/users/:id/orders/:orderId");
        RouteConfig userProfile = route("user-profile", "/api/users/:userId/profile");
        RouteConfig staticMe = route("user-me", "/api/users/me");
        RouteConfig apiPrefix = route("api-prefix", "/api");
        RouteMatcher matcher = new RouteMatcher(List.of(apiPrefix, user, userOrder, userProfile, staticMe));

        RouteMatchResult r1 = matcher.match(RouteMatchRequest.ofPath("/api/users/42"));
        assertNotNull(r1);
        assertEquals("user-by-id", r1.route().getId());
        assertEquals(Map.of("id", "42"), r1.pathParams());

        RouteMatchResult r2 = matcher.match(RouteMatchRequest.ofPath("/api/users/42/orders/ord-99"));
        assertNotNull(r2);
        assertEquals("user-order", r2.route().getId());
        assertEquals(Map.of("id", "42", "orderId", "ord-99"), r2.pathParams());

        // 同层级不同参数名（:id 与 :userId）互不冲突
        RouteMatchResult r3 = matcher.match(RouteMatchRequest.ofPath("/api/users/u-7/profile"));
        assertNotNull(r3);
        assertEquals("user-profile", r3.route().getId());
        assertEquals(Map.of("userId", "u-7"), r3.pathParams());

        // 静态段优先于参数段
        RouteMatchResult r4 = matcher.match(RouteMatchRequest.ofPath("/api/users/me"));
        assertNotNull(r4);
        assertEquals("user-me", r4.route().getId());
        assertSame(Map.of(), r4.pathParams(), "无路径参数时应复用 Map.of() 零分配");

        // 尾斜杠不匹配 :id，回落到 /api 前缀
        RouteMatchResult r5 = matcher.match(RouteMatchRequest.ofPath("/api/users/"));
        assertNotNull(r5);
        assertEquals("api-prefix", r5.route().getId());
    }

    @Test
    void wildcardCatchAllAndCombinedParamWildcardCaptureRemainder() {
        RouteConfig staticFiles = route("static-files", "/static/*filepath");
        RouteConfig staticCss = route("static-css", "/static/css/main.css");
        RouteConfig tenantFiles = route("tenant-files", "/tenants/:tenantId/files/*path");
        RouteMatcher matcher = new RouteMatcher(List.of(staticFiles, staticCss, tenantFiles));

        RouteMatchResult r1 = matcher.match(RouteMatchRequest.ofPath("/static/js/app/bundle.js"));
        assertNotNull(r1);
        assertEquals("static-files", r1.route().getId());
        assertEquals(Map.of("filepath", "js/app/bundle.js"), r1.pathParams());

        RouteMatchResult r2 = matcher.match(RouteMatchRequest.ofPath("/static/"));
        assertNotNull(r2);
        assertEquals("static-files", r2.route().getId());
        assertEquals(Map.of("filepath", ""), r2.pathParams());

        // /static 缺少尾部斜杠，不匹配 /static/*filepath
        assertNull(matcher.match(RouteMatchRequest.ofPath("/static")));

        // 更具体的静态路径优先于通配符
        RouteMatchResult r3 = matcher.match(RouteMatchRequest.ofPath("/static/css/main.css"));
        assertNotNull(r3);
        assertEquals("static-css", r3.route().getId());

        // 参数段 + 通配符组合捕获
        RouteMatchResult r4 = matcher.match(RouteMatchRequest.ofPath("/tenants/acme/files/2026/q1/report.pdf"));
        assertNotNull(r4);
        assertEquals("tenant-files", r4.route().getId());
        assertEquals(Map.of("tenantId", "acme", "path", "2026/q1/report.pdf"), r4.pathParams());
    }

    @Test
    void hostExactWildcardAndPortStripping() {
        RouteConfig exactHost = route("exact-host", "/api");
        exactHost.setHosts(List.of("api.example.com"));
        RouteConfig wildHost = route("wild-host", "/api");
        wildHost.setHosts(List.of("*.example.com"));
        RouteConfig ipv6Host = route("ipv6-host", "/api");
        ipv6Host.setHosts(List.of("[::1]"));
        RouteMatcher matcher = new RouteMatcher(List.of(wildHost, exactHost, ipv6Host));

        // 大小写不敏感 + 剥离 :port，精确 Host 优于通配 Host
        assertEquals("exact-host", matcher.match(req("/api", "GET", "API.Example.COM:8080", Map.of(), Map.of()))
                .route().getId());
        assertEquals("wild-host", matcher.match(req("/api", "GET", "v2.Example.com:443", Map.of(), Map.of()))
                .route().getId());
        assertEquals("wild-host", matcher.match(req("/api", "GET", "a.b.example.com", Map.of(), Map.of()))
                .route().getId());
        assertEquals("ipv6-host", matcher.match(req("/api", "GET", "[::1]:8080", Map.of(), Map.of()))
                .route().getId());

        // 裸域与后缀伪装不得命中 *.example.com
        assertNull(matcher.match(req("/api", "GET", "example.com", Map.of(), Map.of())));
        assertNull(matcher.match(req("/api", "GET", "evil-example.com", Map.of(), Map.of())));
        // 旧版纯路径调用不命中带 Host 限制的路由
        assertNull(matcher.match("/api"));
    }

    @Test
    void httpMethodBitmaskAndFallbackAcrossBranches() {
        RouteConfig getUsers = route("get-users", "/api/users");
        getUsers.setMethods(List.of("GET", "HEAD"));
        RouteConfig postUsers = route("post-users", "/api/users");
        postUsers.setMethods(List.of("post"));
        RouteConfig postMe = route("post-me", "/api/users/me");
        postMe.setMethods(List.of("POST"));
        RouteConfig getAnyUser = route("get-any-user", "/api/users/:id");
        getAnyUser.setMethods(List.of("GET"));
        RouteConfig anyMethod = route("any-method", "/api/items");
        RouteMatcher matcher = new RouteMatcher(List.of(getUsers, postUsers, postMe, getAnyUser, anyMethod));

        assertEquals("get-users", matcher.match(req("/api/users", "GET", null, Map.of(), Map.of())).route().getId());
        assertEquals("get-users", matcher.match(req("/api/users", "head", null, Map.of(), Map.of())).route().getId());
        assertEquals("post-users", matcher.match(req("/api/users", "POST", null, Map.of(), Map.of())).route().getId());
        assertNull(matcher.match(req("/api/users", "DELETE", null, Map.of(), Map.of())));

        // POST /api/users/me 命中静态段；GET /api/users/me 在静态段不满足方法后回退到 :id 分支
        assertEquals("post-me", matcher.match(req("/api/users/me", "POST", null, Map.of(), Map.of())).route().getId());
        RouteMatchResult fallback = matcher.match(req("/api/users/me", "GET", null, Map.of(), Map.of()));
        assertNotNull(fallback);
        assertEquals("get-any-user", fallback.route().getId());
        assertEquals(Map.of("id", "me"), fallback.pathParams());

        // 空 methods 匹配任意方法及纯路径调用
        assertEquals("any-method", matcher.match(req("/api/items", "PATCH", null, Map.of(), Map.of())).route().getId());
        assertEquals("any-method", matcher.match("/api/items").getId());
    }

    @Test
    void headerAndQueryConditionsSupportAllFiveOperators() {
        RouteConfig canary = route("canary", "/api/checkout");
        canary.setConditions(List.of(
                RouteCondition.of("header", "X-Env", "==", "canary"),
                RouteCondition.of("header", "X-Region", "!=", "cn-north"),
                RouteCondition.of("query", "version", "~=", "^v[2-9]\\.[0-9]+$"),
                RouteCondition.in("query", "channel", List.of("ios", "android")),
                RouteCondition.exists("header", "X-User-Id")));
        RouteConfig stable = route("stable", "/api/checkout");
        RouteMatcher matcher = new RouteMatcher(List.of(stable, canary));

        // 全部条件满足 -> 命中 canary（维度分更高）
        Map<String, String> okHeaders = Map.of("X-Env", "canary", "X-Region", "us-east", "X-User-Id", "u100");
        Map<String, String> okQuery = Map.of("version", "v2.5", "channel", "ios");
        assertEquals("canary", matcher.match(req("/api/checkout", "GET", null, okHeaders, okQuery)).route().getId());

        // != 在请求头缺失时也视为不等于 "cn-north"
        Map<String, String> noRegionHeaders = Map.of("X-Env", "canary", "X-User-Id", "u100");
        assertEquals("canary", matcher.match(req("/api/checkout", "GET", null, noRegionHeaders, okQuery))
                .route().getId());

        // != 命中排除值 -> 回退 stable
        Map<String, String> blockedRegion = Map.of("X-Env", "canary", "X-Region", "cn-north", "X-User-Id", "u100");
        assertEquals("stable", matcher.match(req("/api/checkout", "GET", null, blockedRegion, okQuery))
                .route().getId());

        // ~= 不匹配 -> 回退 stable
        Map<String, String> badVersion = Map.of("version", "v1.0", "channel", "ios");
        assertEquals("stable", matcher.match(req("/api/checkout", "GET", null, okHeaders, badVersion))
                .route().getId());

        // in 不匹配 -> 回退 stable
        Map<String, String> badChannel = Map.of("version", "v2.5", "channel", "web");
        assertEquals("stable", matcher.match(req("/api/checkout", "GET", null, okHeaders, badChannel))
                .route().getId());

        // exists 空白值不通过 -> 回退 stable
        Map<String, String> blankUser = Map.of("X-Env", "canary", "X-User-Id", "   ");
        assertEquals("stable", matcher.match(req("/api/checkout", "GET", null, blankUser, okQuery))
                .route().getId());

        // 纯路径调用不命中带条件的路由，安全落入无条件 stable
        assertEquals("stable", matcher.match("/api/checkout").getId());
    }

    @Test
    void explicitPriorityOverridesPathSpecificity() {
        RouteConfig highPriorityPrefix = route("high-priority", "/api");
        highPriorityPrefix.setPriority(100);
        highPriorityPrefix.setConditions(List.of(RouteCondition.of("header", "X-Force-Maintenance", "==", "1")));

        RouteConfig exactOrder = route("exact-order", "=/api/orders/create");
        exactOrder.setPriority(0);

        RouteConfig lowFallback = route("low-fallback", "/api/orders");
        lowFallback.setPriority(-10);

        RouteMatcher matcher = new RouteMatcher(List.of(exactOrder, highPriorityPrefix, lowFallback));

        // 携带维护头时，高 priority 覆盖精确路径
        assertEquals("high-priority",
                matcher.match(req("/api/orders/create", "POST", null,
                        Map.of("X-Force-Maintenance", "1"), Map.of())).route().getId());

        // 未携带维护头时，精确路径胜出
        assertEquals("exact-order",
                matcher.match(req("/api/orders/create", "POST", null, Map.of(), Map.of())).route().getId());

        // 负优先级路由仍可兜底
        assertEquals("low-fallback",
                matcher.match(req("/api/orders/list", "GET", null, Map.of(), Map.of())).route().getId());
    }

    @Test
    void routeMatchFilterWiresMultiDimensionalRequestAndPathParams() {
        RouteConfig detailRoute = route("order-detail", "/api/tenants/:tenant/orders/:orderId");
        detailRoute.setHosts(List.of("*.shop.example.com"));
        detailRoute.setMethods(List.of("GET"));
        detailRoute.setConditions(List.of(
                RouteCondition.of("header", "X-Api-Version", "==", "2"),
                RouteCondition.of("query", "format", "==", "json")));

        RouteConfig plainRoute = route("plain-health", "=/health");
        RouteMatcher matcher = new RouteMatcher(List.of(detailRoute, plainRoute));
        RouteMatchFilter filter = new RouteMatchFilter(matcher);

        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultHttpRequest httpReq = new DefaultHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/tenants/acme/orders/9527?format=json");
            httpReq.headers().set(HttpHeaderNames.HOST, "cn.shop.example.com:8443");
            httpReq.headers().set("X-Api-Version", "2");

            GatewayRequestContext ctx = new GatewayRequestContext(channel.pipeline().firstContext(), httpReq,
                    "/api/tenants/acme/orders/9527");
            AtomicBoolean chainCalled = new AtomicBoolean();
            FilterChain chain = c -> {
                chainCalled.set(true);
                return CompletableFuture.completedFuture(null);
            };

            filter.doFilter(ctx, chain).join();

            assertTrue(chainCalled.get());
            assertNotNull(ctx.getRoute());
            assertEquals("order-detail", ctx.getRoute().getId());
            assertEquals(Map.of("tenant", "acme", "orderId", "9527"), ctx.getPathParams());
            assertEquals(Map.of("tenant", "acme", "orderId", "9527"),
                    ctx.getAttribute(GatewayContextKeys.PATH_PARAMS));

            // 无路径参数的路由不污染 PATH_PARAMS attribute
            DefaultHttpRequest healthReq = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/health");
            GatewayRequestContext healthCtx = new GatewayRequestContext(
                    channel.pipeline().firstContext(), healthReq, "/health");
            filter.doFilter(healthCtx, c -> CompletableFuture.completedFuture(null)).join();
            assertEquals("plain-health", healthCtx.getRoute().getId());
            assertTrue(healthCtx.getPathParams().isEmpty());
            assertNull(healthCtx.getAttribute(GatewayContextKeys.PATH_PARAMS));

            // 不满足方法/条件时短路 404
            DefaultHttpRequest wrongMethod = new DefaultHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/tenants/acme/orders/9527?format=json");
            wrongMethod.headers().set(HttpHeaderNames.HOST, "cn.shop.example.com");
            wrongMethod.headers().set("X-Api-Version", "2");
            GatewayRequestContext missCtx = new GatewayRequestContext(
                    channel.pipeline().firstContext(), wrongMethod, "/api/tenants/acme/orders/9527");
            filter.doFilter(missCtx, c -> CompletableFuture.completedFuture(null)).join();
            assertNull(missCtx.getRoute());
            assertEquals(404, missCtx.getStatusCode());
            assertTrue(missCtx.isCompleted());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void benchmarkOneThousandRoutesOneHundredThousandMatchesSubSecond() {
        List<RouteConfig> routes = new ArrayList<>(1_000);
        for (int i = 0; i < 600; i++) {
            RouteConfig r = route("static-" + i, "/api/v1/svc-" + (i / 10) + "/res-" + (i % 10));
            r.setMethods(List.of("GET", "POST"));
            routes.add(r);
        }
        for (int i = 0; i < 200; i++) {
            RouteConfig r = route("exact-" + i, "=/exact/domain-" + (i / 10) + "/item-" + (i % 10));
            r.setHosts(List.of("api.example.com", "*.bench.example.com"));
            routes.add(r);
        }
        for (int i = 0; i < 150; i++) {
            RouteConfig r = route("param-" + i, "/v2/tenants/:tenant/group-" + i + "/orders/:orderId");
            r.setMethods(List.of("GET"));
            routes.add(r);
        }
        for (int i = 0; i < 50; i++) {
            RouteConfig r = route("wild-" + i, "/assets/bucket-" + i + "/*filepath");
            routes.add(r);
        }

        RadixRouteTree tree = RadixRouteTree.build(routes);
        assertEquals(1_000, tree.size());

        RouteMatchRequest[] probes = new RouteMatchRequest[]{
                req("/api/v1/svc-42/res-7/detail", "GET", "api.example.com", Map.of(), Map.of()),
                req("/exact/domain-12/item-3", "GET", "eu.bench.example.com:443", Map.of(), Map.of()),
                req("/v2/tenants/acme/group-88/orders/ord-12345", "GET", "api.example.com", Map.of(), Map.of()),
                req("/assets/bucket-25/img/2026/logo.png", "GET", "cdn.example.com", Map.of(), Map.of())
        };

        // JIT 预热
        for (int i = 0; i < 10_000; i++) {
            assertNotNull(tree.match(probes[i & 3]));
        }

        int totalMatches = 100_000;
        long startNanos = System.nanoTime();
        int hits = 0;
        for (int i = 0; i < totalMatches; i++) {
            RouteMatchResult res = tree.match(probes[i & 3]);
            if (res != null) {
                hits++;
            }
        }
        long elapsedNanos = System.nanoTime() - startNanos;
        double elapsedMillis = elapsedNanos / 1_000_000.0;
        double opsPerSec = totalMatches / (elapsedNanos / 1_000_000_000.0);

        System.out.printf("RadixRouteTree benchmark: 1,000 routes x %,d matches in %.2f ms (%,.0f ops/sec)%n",
                totalMatches, elapsedMillis, opsPerSec);
        assertEquals(totalMatches, hits);
        assertTrue(elapsedMillis < 1_000.0,
                "1,000 routes x 100,000 matches 应在 1 秒内完成，实际耗时=" + elapsedMillis + " ms");
    }

    @Test
    void skipsHostHeaderLookupWhenTreeHasNoHostRestriction() {
        RouteConfig staticOrders = route("static-orders", "/api/orders");
        RouteConfig exactHealth = route("exact-health", "=/api/health");
        RouteMatcher matcher = new RouteMatcher(List.of(staticOrders, exactHealth));
        assertFalse(matcher.hasHostRestriction());

        AtomicBoolean hostRead = new AtomicBoolean(false);
        RequestContext spyCtx = new StubRequestContext("GET", "/api/health", Map.of(), Map.of(), name -> {
            if ("host".equalsIgnoreCase(name)) {
                hostRead.set(true);
            }
        });

        RouteMatchResult r1 = matcher.match("/api/health", "GET", spyCtx);
        RouteMatchResult r2 = matcher.match("/api/orders/123", "GET", spyCtx);
        assertNotNull(r1);
        assertEquals("exact-health", r1.route().getId());
        assertNotNull(r2);
        assertEquals("static-orders", r2.route().getId());
        assertFalse(hostRead.get(), "全表无 Host 限制时不得读取 Host 请求头");
    }

    @Test
    void staticFastPathMatchesDynamicPriorityAndFallbackEquivalently() {
        RouteConfig rootWildcard = route("root-wild", "/*rest");
        rootWildcard.setPriority(5);
        rootWildcard.setConditions(List.of(RouteCondition.of("header", "X-Catch-All", "==", "1")));

        RouteConfig highParam = route("high-param", "/api/users/:id");
        highParam.setPriority(50);
        highParam.setMethods(List.of("DELETE"));

        RouteConfig exactParam = route("exact-param", "=/api/items/:itemId");
        exactParam.setMethods(List.of("GET"));

        RouteConfig postStaticMe = route("post-me", "/api/users/me");
        postStaticMe.setMethods(List.of("POST"));

        RouteConfig getParamUser = route("get-user", "/api/users/:id");
        getParamUser.setMethods(List.of("GET"));

        RouteConfig exactItemSpecial = route("item-special", "=/api/items/special");
        exactItemSpecial.setMethods(List.of("POST"));

        RouteConfig apiPrefix = route("api-prefix", "/api");
        apiPrefix.setPriority(-5);

        RouteMatcher matcher = new RouteMatcher(List.of(
                rootWildcard, highParam, exactParam, postStaticMe, getParamUser, exactItemSpecial, apiPrefix));

        // 命中高优先级条件通配路由，覆盖低优先级静态路由
        RouteMatchResult wildHit = matcher.match(
                req("/api/users/me", "POST", null, Map.of("X-Catch-All", "1"), Map.of()));
        assertNotNull(wildHit);
        assertEquals("root-wild", wildHit.route().getId());
        assertEquals(Map.of("rest", "api/users/me"), wildHit.pathParams());

        // 命中高优先级 DELETE :id，覆盖静态 /api/users/me
        RouteMatchResult delHit = matcher.match(req("/api/users/me", "DELETE", null, Map.of(), Map.of()));
        assertNotNull(delHit);
        assertEquals("high-param", delHit.route().getId());
        assertEquals(Map.of("id", "me"), delHit.pathParams());

        // POST /api/users/me 命中静态路由
        RouteMatchResult postHit = matcher.match(req("/api/users/me", "POST", null, Map.of(), Map.of()));
        assertNotNull(postHit);
        assertEquals("post-me", postHit.route().getId());
        assertTrue(postHit.pathParams().isEmpty());

        // GET /api/users/me 回落到 :id 参数路由
        RouteMatchResult getHit = matcher.match(req("/api/users/me", "GET", null, Map.of(), Map.of()));
        assertNotNull(getHit);
        assertEquals("get-user", getHit.route().getId());
        assertEquals(Map.of("id", "me"), getHit.pathParams());

        // =/api/items/:itemId（带精确标记的参数路由）在 GET /api/items/special 时不被静态快路径误吞
        RouteMatchResult exactParamHit = matcher.match(req("/api/items/special", "GET", null, Map.of(), Map.of()));
        assertNotNull(exactParamHit);
        assertEquals("exact-param", exactParamHit.route().getId());
        assertEquals(Map.of("itemId", "special"), exactParamHit.pathParams());

        // POST /api/items/special 命中纯静态精确路由
        RouteMatchResult staticSpecial = matcher.match(req("/api/items/special", "POST", null, Map.of(), Map.of()));
        assertNotNull(staticSpecial);
        assertEquals("item-special", staticSpecial.route().getId());

        // PUT /api/items/special 回落到低优先级 /api 前缀
        RouteMatchResult fallback = matcher.match(req("/api/items/special", "PUT", null, Map.of(), Map.of()));
        assertNotNull(fallback);
        assertEquals("api-prefix", fallback.route().getId());
    }

    private static final class StubRequestContext implements RequestContext {
        private final String method;
        private final String path;
        private final Map<String, String> headers;
        private final Map<String, String> queries;
        private final java.util.function.Consumer<String> onHeaderRead;

        StubRequestContext(
                String method,
                String path,
                Map<String, String> headers,
                Map<String, String> queries,
                java.util.function.Consumer<String> onHeaderRead) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.queries = queries;
            this.onHeaderRead = onHeaderRead;
        }

        @Override
        public Object getAttribute(String key) {
            return null;
        }

        @Override
        public void setAttribute(String key, Object value) {
        }

        @Override
        public boolean isCompleted() {
            return false;
        }

        @Override
        public void markCompleted() {
        }

        @Override
        public String requestMethod() {
            return method;
        }

        @Override
        public String getRequestPath() {
            return path;
        }

        @Override
        public String requestPath() {
            return path;
        }

        @Override
        public String requestHeader(String name) {
            if (onHeaderRead != null) {
                onHeaderRead.accept(name);
            }
            return headers.get(name);
        }

        @Override
        public String queryParam(String name) {
            return queries.get(name);
        }
    }

    private static RouteConfig route(String id, String prefix) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:8080");
        return route;
    }

    private static RouteMatchRequest req(
            String path,
            String method,
            String host,
            Map<String, String> headers,
            Map<String, String> query) {
        return new RouteMatchRequest(path, method, host, headers::get, query::get);
    }
}
