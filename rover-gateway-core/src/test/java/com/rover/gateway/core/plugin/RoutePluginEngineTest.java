package com.rover.gateway.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.filter.DefaultFilterChain;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.filter.RouteMatchFilter;
import com.rover.gateway.core.filter.ratelimit.RateLimitFilter;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteMatcher;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 路由插件注册表、编译器、不可变快照、RoutePluginFilter 与全局限流协同测试。 */
class RoutePluginEngineTest {

    @Test
    void registrySupportsProgrammaticRegisterOverrideAndSortedMetadata() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        registry.register("zeta", 300, cfg -> (ctx, chain) -> chain.doFilter(ctx));
        registry.register("alpha", 100, cfg -> (ctx, chain) -> chain.doFilter(ctx));
        registry.register("beta", 100, cfg -> (ctx, chain) -> chain.doFilter(ctx));
        registry.register("alpha", 50, cfg -> (ctx, chain) -> chain.doFilter(ctx));

        assertTrue(registry.find("alpha").isPresent());
        assertEquals(50, registry.find("alpha").orElseThrow().defaultPriority());
        assertTrue(registry.find("missing").isEmpty());

        List<PluginMetadata> metadata = registry.listMetadata();
        assertEquals(List.of("alpha", "beta", "zeta"), metadata.stream().map(PluginMetadata::name).toList());
        assertEquals(RoutePluginConstants.SOURCE_CUSTOM, metadata.get(0).source());
        registry.close();
    }

    @Test
    void compilerMergesTemplateOverridesHandlesDisabledPriorityAndStripsMetaKeys() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        AtomicReference<Map<String, Object>> capturedAuthCfg = new AtomicReference<>();
        AtomicReference<Map<String, Object>> capturedTagCfg = new AtomicReference<>();

        registry.register("auth", 200, cfg -> {
            capturedAuthCfg.set(cfg);
            return (ctx, chain) -> chain.doFilter(ctx);
        });
        registry.register("audit", 300, cfg -> (ctx, chain) -> chain.doFilter(ctx));
        registry.register("tag", 400, cfg -> {
            capturedTagCfg.set(cfg);
            return (ctx, chain) -> chain.doFilter(ctx);
        });

        Map<String, Map<String, Map<String, Object>>> templates = Map.of(
                "standard", Map.of(
                        "auth", Map.of("mode", "template"),
                        "audit", Map.of("level", "info")));

        RouteConfig route = route("r-1", "/api/orders");
        route.setPluginConfigId("standard");
        Map<String, Map<String, Object>> routePlugins = new LinkedHashMap<>();
        routePlugins.put("auth", Map.of("mode", "route-override", "_priority", 500));
        routePlugins.put("audit", Map.of("_disabled", true));
        routePlugins.put("tag", Map.of("env", "canary", "_priority", 100));
        route.setPlugins(routePlugins);

        RoutePluginSnapshot snapshot = new RoutePluginCompiler(registry).compile(List.of(route), templates);
        CompiledPlugin[] compiled = snapshot.pluginsFor(route);

        assertEquals(2, compiled.length);
        assertEquals("tag", compiled[0].name());
        assertEquals(100, compiled[0].priority());
        assertEquals("auth", compiled[1].name());
        assertEquals(500, compiled[1].priority());

        assertEquals("route-override", capturedAuthCfg.get().get("mode"));
        assertFalse(capturedAuthCfg.get().containsKey(RoutePluginConstants.META_PRIORITY));
        assertFalse(capturedAuthCfg.get().containsKey(RoutePluginConstants.META_DISABLED));
        assertEquals("canary", capturedTagCfg.get().get("env"));
        assertFalse(snapshot.hasActivePlugin(route, "audit"));
        assertTrue(snapshot.hasActivePlugin(route, "auth"));
    }

    @Test
    void compilerClosesAlreadyCreatedPluginsOnMidwayFailure() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        AtomicInteger closedCount = new AtomicInteger();

        registry.register("first-ok", 100, cfg -> new RoutePlugin() {
            @Override
            public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
                return chain.doFilter(context);
            }

            @Override
            public void close() {
                closedCount.incrementAndGet();
            }
        });
        registry.register("second-fail", 200, cfg -> {
            PluginConfigReader.requiredString(cfg, "mandatory");
            return (ctx, chain) -> chain.doFilter(ctx);
        });

        RouteConfig route = route("r-fail", "/api/fail");
        Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();
        plugins.put("first-ok", Map.of());
        plugins.put("second-fail", Map.of());
        route.setPlugins(plugins);

        RoutePluginCompiler compiler = new RoutePluginCompiler(registry);
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(List.of(route), Map.of()));
        assertTrue(ex.getMessage().contains("second-fail"));
        assertEquals(1, closedCount.get(), "编译中途失败必须关闭此前已创建的插件实例，杜绝资源泄漏");
    }

    @Test
    void compilerRejectsUnknownPluginAndUnknownPluginConfigId() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        RoutePluginCompiler compiler = new RoutePluginCompiler(registry);

        RouteConfig unknownPlugin = route("r-unknown", "/api/u");
        unknownPlugin.setPlugins(Map.of("no-such-plugin", Map.of()));
        IllegalArgumentException pluginEx = assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(List.of(unknownPlugin), Map.of()));
        assertTrue(pluginEx.getMessage().contains("未知路由插件: no-such-plugin"));

        RouteConfig unknownTemplate = route("r-tpl", "/api/t");
        unknownTemplate.setPluginConfigId("missing-bundle");
        IllegalArgumentException tplEx = assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(List.of(unknownTemplate), Map.of()));
        assertTrue(tplEx.getMessage().contains("missing-bundle"));
    }

    @Test
    void snapshotReturnsSharedEmptyForZeroPluginRouteAndSupportsFallbackLookup() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        registry.register("p1", 100, cfg -> (ctx, chain) -> chain.doFilter(ctx));

        RouteConfig withPlugin = route("r-with", "/api/with");
        withPlugin.setPlugins(Map.of("p1", Map.of()));
        RouteConfig withoutPlugin = route("r-none", "/api/none");

        RoutePluginSnapshot snapshot = new RoutePluginCompiler(registry)
                .compile(List.of(withPlugin, withoutPlugin), Map.of());

        assertSame(RoutePluginSnapshot.EMPTY, snapshot.pluginsFor(withoutPlugin));
        assertEquals(1, snapshot.pluginsFor(withPlugin).length);

        // 复制的 RouteConfig 实例也可通过 id/prefix 兜底 O(1) 命中。
        RouteConfig copiedById = route("r-with", "/api/other");
        assertEquals(1, snapshot.pluginsFor(copiedById).length);
        RouteConfig copiedByPrefix = route(null, "/api/with");
        assertEquals(1, snapshot.pluginsFor(copiedByPrefix).length);
    }

    @Test
    void routePluginFilterExecutesInPriorityOrderSupportsShortCircuitAndZeroPluginFastPath() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        List<String> trace = new ArrayList<>();

        registry.register("first", 100, cfg -> (ctx, chain) -> {
            trace.add("first");
            return chain.doFilter(ctx);
        });
        registry.register("blocker", 200, cfg -> (ctx, chain) -> {
            trace.add("blocker");
            if (PluginConfigReader.boolValue(cfg, "block", false)) {
                ctx.writeResponse(403, "text/plain; charset=UTF-8", Map.of("X-Blocked", "yes"), "denied");
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(ctx);
        });
        registry.register("last", 300, cfg -> (ctx, chain) -> {
            trace.add("last");
            return chain.doFilter(ctx);
        });

        RouteConfig plainRoute = route("r-plain", "/api/plain");
        RouteConfig activeRoute = route("r-active", "/api/active");
        activeRoute.setPlugins(Map.of(
                "last", Map.of(),
                "first", Map.of(),
                "blocker", Map.of("block", false)));
        RouteConfig blockedRoute = route("r-blocked", "/api/blocked");
        blockedRoute.setPlugins(Map.of(
                "first", Map.of(),
                "blocker", Map.of("block", true),
                "last", Map.of()));

        RoutePluginSnapshot snapshot = new RoutePluginCompiler(registry)
                .compile(List.of(plainRoute, activeRoute, blockedRoute), Map.of());
        RouteMatcher matcher = new RouteMatcher(List.of(plainRoute, activeRoute, blockedRoute));
        AtomicInteger downstreamHits = new AtomicInteger();

        Filter terminal = (ctx, chain) -> {
            downstreamHits.incrementAndGet();
            trace.add("downstream");
            ctx.markCompleted();
            return CompletableFuture.completedFuture(null);
        };
        List<Filter> filters = List.of(
                new RouteMatchFilter(matcher),
                new RoutePluginFilter(() -> snapshot),
                terminal);

        // 1. 无插件路由走零分配快速路径直达下游
        execute(filters, "/api/plain", holder -> {
            assertEquals(1, downstreamHits.get());
            assertEquals(List.of("downstream"), trace);
        });

        // 2. 多插件按优先级升序执行并透传下游
        trace.clear();
        execute(filters, "/api/active", holder -> {
            assertEquals(2, downstreamHits.get());
            assertEquals(List.of("first", "blocker", "last", "downstream"), trace);
        });

        // 3. 中途短路直接写回自定义响应，后续插件与下游均不执行
        trace.clear();
        execute(filters, "/api/blocked", holder -> {
            assertEquals(2, downstreamHits.get());
            assertEquals(List.of("first", "blocker"), trace);
            FullHttpResponse response = holder.channel.readOutbound();
            assertNotNull(response);
            try {
                assertEquals(403, response.status().code());
                assertEquals("yes", response.headers().get("X-Blocked"));
                assertEquals("denied", response.content().toString(StandardCharsets.UTF_8));
            } finally {
                response.release();
            }
        });
    }

    @Test
    void globalRateLimitSkipsWhenRouteHasActiveRateLimitPlugin() {
        RoutePluginRegistry registry = RoutePluginRegistry.empty();
        AtomicInteger routeRateLimitHits = new AtomicInteger();
        registry.register(RoutePluginFilter.RATE_LIMIT_PLUGIN_NAME, 300, cfg -> (ctx, chain) -> {
            routeRateLimitHits.incrementAndGet();
            return chain.doFilter(ctx);
        });

        RouteConfig overriddenRoute = route("r-custom-rl", "/api/custom-rl");
        overriddenRoute.setPlugins(Map.of(RoutePluginFilter.RATE_LIMIT_PLUGIN_NAME, Map.of()));
        RouteConfig globalRoute = route("r-global-rl", "/api/global-rl");

        RoutePluginSnapshot snapshot = new RoutePluginCompiler(registry)
                .compile(List.of(overriddenRoute, globalRoute), Map.of());
        RouteMatcher matcher = new RouteMatcher(List.of(overriddenRoute, globalRoute));

        RateLimitSettings globalSettings = new RateLimitSettings();
        globalSettings.setEnabled(true);
        globalSettings.setAlgorithm(RateLimitSettings.SLIDING_WINDOW);
        globalSettings.setKey(RateLimitSettings.GLOBAL);
        globalSettings.setLimit(1);
        globalSettings.setWindowSeconds(60);

        AtomicInteger passedDownstream = new AtomicInteger();
        Filter terminal = (ctx, chain) -> {
            passedDownstream.incrementAndGet();
            ctx.markCompleted();
            return CompletableFuture.completedFuture(null);
        };
        List<Filter> filters = List.of(
                new RouteMatchFilter(matcher),
                new RoutePluginFilter(() -> snapshot),
                new RateLimitFilter(globalSettings, () -> snapshot),
                terminal);

        // 路由级 rate-limit 生效时，连续 3 次请求均跳过全局 1 req/min 限流器
        for (int i = 0; i < 3; i++) {
            execute(filters, "/api/custom-rl", holder -> {
            });
        }
        assertEquals(3, routeRateLimitHits.get());
        assertEquals(3, passedDownstream.get());

        // 未配置路由级 rate-limit 的路由仍受全局限流约束：第 1 次放行，第 2 次 429
        execute(filters, "/api/global-rl", holder -> {
        });
        assertEquals(4, passedDownstream.get());

        AtomicBoolean rejected429 = new AtomicBoolean();
        execute(filters, "/api/global-rl", holder -> {
            FullHttpResponse resp = holder.channel.readOutbound();
            assertNotNull(resp);
            try {
                rejected429.set(resp.status().code() == 429);
            } finally {
                resp.release();
            }
        });
        assertTrue(rejected429.get(), "未覆盖限流的路由应触发全局 429 限流");
        assertEquals(4, passedDownstream.get());
    }

    private static RouteConfig route(String id, String prefix) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:18080");
        return route;
    }

    private static void execute(List<Filter> filters, String path, java.util.function.Consumer<ChannelHolder> check) {
        ChannelHolder holder = ChannelHolder.open();
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
            GatewayRequestContext ctx = new GatewayRequestContext(holder.ctx, req, path);
            new DefaultFilterChain(filters).doFilter(ctx).join();
            check.accept(holder);
        } finally {
            holder.close();
        }
    }

    private static final class ChannelHolder {
        final EmbeddedChannel channel;
        final ChannelHandlerContext ctx;

        private ChannelHolder(EmbeddedChannel channel, ChannelHandlerContext ctx) {
            this.channel = channel;
            this.ctx = ctx;
        }

        static ChannelHolder open() {
            AtomicReference<ChannelHandlerContext> ref = new AtomicReference<>();
            EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    ref.set(ctx);
                }
            });
            return new ChannelHolder(ch, ref.get());
        }

        void close() {
            channel.finishAndReleaseAll();
        }
    }
}
