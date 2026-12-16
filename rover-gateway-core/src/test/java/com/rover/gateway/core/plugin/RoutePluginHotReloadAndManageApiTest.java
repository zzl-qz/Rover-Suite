package com.rover.gateway.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.config.RuntimeConfigOverlayStore;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.json.JsonCodec;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigApplier;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.manage.GatewayManageApi;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteDiff;
import com.rover.gateway.core.route.RouteField;
import com.rover.gateway.core.route.RouteOperationStore;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 路由插件持久化、Diff、校验、原子热更新/回滚与 Management API 集成测试。 */
class RoutePluginHotReloadAndManageApiTest {

    @TempDir
    Path tempDir;

    @Test
    void routeOverlayStoreRoundTripsPluginsAndRemainsBackwardCompatible() {
        RouteConfig plain = route("r-plain", "/api/plain");
        Map<String, Object> plainRow = RouteOverlayStore.toRow(plain);
        assertFalse(plainRow.containsKey(RouteField.PLUGIN_CONFIG_ID.jsonName()),
                "未配置插件组合时不得输出 pluginConfigId，保持旧版请求摘要兼容");
        assertFalse(plainRow.containsKey(RouteField.PLUGINS.jsonName()),
                "未配置路由插件时不得输出 plugins，保持旧版请求摘要兼容");

        RouteConfig legacyRestored = RouteOverlayStore.toRoutes(List.of(plainRow)).get(0);
        assertNull(legacyRestored.getPluginConfigId());
        assertTrue(legacyRestored.getPlugins().isEmpty());

        RouteConfig withPlugins = route("r-api", "/api/orders");
        withPlugins.setPluginConfigId("std-bundle");
        withPlugins.setPlugins(Map.of("tag", Map.of("env", "prod", "_priority", 80)));

        RouteOverlayStore store = new RouteOverlayStore(tempDir.resolve("legacy-overlay.json"));
        store.save(3, "op-save", 12345L, List.of(plain, withPlugins));
        RouteOverlayStore.AppliedState loaded = store.loadOrNull();
        assertNotNull(loaded);
        assertEquals(2, loaded.routes().size());
        RouteConfig restored = loaded.routes().get(1);
        assertEquals("std-bundle", restored.getPluginConfigId());
        assertEquals("prod", restored.getPlugins().get("tag").get("env"));
        assertEquals(80, ((Number) restored.getPlugins().get("tag").get("_priority")).intValue());
    }

    @Test
    void routeDiffAndValidatorHandlePluginFields() {
        RouteConfig before = route("r-1", "/api/v1");
        RouteConfig after = route("r-1", "/api/v1");
        after.setPluginConfigId("bundle-a");
        after.setPlugins(Map.of("tag", Map.of("k", "v")));

        List<RouteDiff.Change> changes = RouteDiff.between(List.of(before), List.of(after));
        assertEquals(1, changes.size());
        assertEquals(RouteDiff.MODIFIED, changes.get(0).kind());
        assertTrue(changes.get(0).detail().contains("pluginConfigId"));
        assertTrue(changes.get(0).detail().contains("plugins"));

        RouteValidator validator = new RouteValidator(DiscoveryType.STATIC, "netty");
        RouteConfig blankKeyRoute = route("r-bad", "/api/bad");
        Map<String, Map<String, Object>> badPlugins = new LinkedHashMap<>();
        badPlugins.put("   ", Map.of());
        blankKeyRoute.setPlugins(badPlugins);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(blankKeyRoute)));

        RouteConfig nonMapValueRoute = route("r-bad-val", "/api/bad2");
        @SuppressWarnings({"rawtypes", "unchecked"})
        Map<String, Map<String, Object>> broken = (Map) Map.of("tag", "not-a-map");
        nonMapValueRoute.setPlugins(broken);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(nonMapValueRoute)));
    }

    @Test
    void hotReloadRollbackAndPluginConfigsLifecycleViaManageApi() {
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger closedCount = new AtomicInteger();
        RoutePluginFactory tagFactory = RoutePluginFactory.of("tag", 120, cfg -> {
            String value = PluginConfigReader.requiredString(cfg, "value");
            createdCount.incrementAndGet();
            return new RoutePlugin() {
                @Override
                public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
                    context.setRequestHeader("X-Tag", value);
                    return chain.doFilter(context);
                }

                @Override
                public void close() {
                    closedCount.incrementAndGet();
                }
            };
        });

        RouteConfig initialRoute = route("orders", "/api/orders");
        initialRoute.setPlugins(Map.of("tag", Map.of("value", "v1")));

        GatewayOptions options = GatewayOptions.defaults().toBuilder()
                .registerPlugin(tagFactory)
                .pluginConfigs(Map.of("default-tpl", Map.of("tag", Map.of("value", "from-tpl"))))
                .build();

        GatewayRuntime runtime = newRuntime(List.of(initialRoute), options);
        try {
            assertEquals(1, createdCount.get());
            assertEquals(0, closedCount.get());

            // 1. GET /_manage/plugins 返回元数据、模板与路由生效摘要
            ManageResponse listResp = sendManage(HttpMethod.GET, ManageApiPaths.PLUGINS, "", runtime);
            assertEquals(HttpResponseStatus.OK, listResp.status());
            assertTrue(listResp.body().toString().contains("tag"));
            assertTrue(listResp.body().toString().contains("default-tpl"));

            // 2. PUT /_manage/routes/plugins 原子热更新，旧实例被关闭
            String updateBody = JsonCodec.toJson(Map.of(
                    "routeId", "orders",
                    "revision", 0,
                    "operationId", "op-plugin-1",
                    "pluginConfigId", "default-tpl",
                    "plugins", Map.of("tag", Map.of("value", "v2", "_priority", 60))));
            ManageResponse updateResp = sendManage(HttpMethod.PUT, ManageApiPaths.ROUTES_PLUGINS, updateBody, runtime);
            assertEquals(HttpResponseStatus.OK, updateResp.status());
            assertEquals("APPLIED", updateResp.body().get("status"));
            assertEquals(1, ((Number) updateResp.body().get("revision")).intValue());
            assertEquals(2, createdCount.get());
            assertEquals(1, closedCount.get(), "热更新成功后旧快照中的插件实例必须释放");

            CompiledPlugin[] active = runtime.currentPluginSnapshot()
                    .pluginsFor(runtime.getRouteMatcher().listRoutes().get(0));
            assertEquals(1, active.length);
            assertEquals(60, active[0].priority());

            // 3. 同一 operationId 幂等重放直接返回 REPLAYED，不重复编译
            ManageResponse replayResp = sendManage(HttpMethod.PUT, ManageApiPaths.ROUTES_PLUGINS, updateBody, runtime);
            assertEquals(HttpResponseStatus.OK, replayResp.status());
            assertEquals("REPLAYED", replayResp.body().get("status"));
            assertEquals(2, createdCount.get());

            // 4. 非法配置（缺少必填 value）被拒绝，在线快照与 revision 保持不动
            String invalidBody = JsonCodec.toJson(Map.of(
                    "routeId", "orders",
                    "revision", 1,
                    "operationId", "op-plugin-bad",
                    "plugins", Map.of("tag", Map.of())));
            ManageResponse badResp = sendManage(HttpMethod.PATCH, ManageApiPaths.ROUTES_PLUGINS, invalidBody, runtime);
            assertEquals(HttpResponseStatus.BAD_REQUEST, badResp.status());
            assertEquals(1, runtime.getRevision());

            // 5. PATCH /_manage/routes/plugins 切换为仅引用模板（清空内联 plugins）
            String patchBody = JsonCodec.toJson(Map.of(
                    "routeId", "orders",
                    "revision", 1,
                    "operationId", "op-plugin-2",
                    "pluginConfigId", "default-tpl",
                    "plugins", Map.of()));
            ManageResponse patchResp = sendManage(HttpMethod.PATCH, ManageApiPaths.ROUTES_PLUGINS, patchBody, runtime);
            assertEquals(HttpResponseStatus.OK, patchResp.status());
            assertEquals(2, runtime.getRevision());
            assertEquals(2, closedCount.get());

            // 6. PUT /_manage/plugin-configs 动态更新模板并重编译路由；删除被引用模板时原子拒绝
            String newTemplates = JsonCodec.toJson(Map.of(
                    "pluginConfigs", Map.of("default-tpl", Map.of("tag", Map.of("value", "from-tpl-v2")))));
            ManageResponse tplResp = sendManage(HttpMethod.PUT, ManageApiPaths.PLUGIN_CONFIGS, newTemplates, runtime);
            assertEquals(HttpResponseStatus.OK, tplResp.status());
            assertEquals(3, closedCount.get());

            ManageResponse getTplResp = sendManage(HttpMethod.GET, ManageApiPaths.PLUGIN_CONFIGS, "", runtime);
            assertEquals(HttpResponseStatus.OK, getTplResp.status());
            assertEquals(1, ((Number) getTplResp.body().get("count")).intValue());

            ManageResponse breakTplResp = sendManage(
                    HttpMethod.PUT, ManageApiPaths.PLUGIN_CONFIGS, "{\"pluginConfigs\":{}}", runtime);
            assertEquals(HttpResponseStatus.BAD_REQUEST, breakTplResp.status());
            assertEquals(1, runtime.currentPluginSnapshot().pluginConfigs().size(),
                    "破坏在线路由引用的模板更新必须原子拒绝，不得污染在线快照");

            // 7. POST /_manage/routes/rollback 回滚到 revision 0，恢复最初插件配置
            String rollbackBody = JsonCodec.toJson(Map.of(
                    "revision", 2,
                    "operationId", "op-rollback-0",
                    "toRevision", 0));
            ManageResponse rbResp = sendManage(HttpMethod.POST, ManageApiPaths.ROUTES_ROLLBACK, rollbackBody, runtime);
            assertEquals(HttpResponseStatus.OK, rbResp.status());
            assertEquals(3, runtime.getRevision());
            RouteConfig rolledBack = runtime.getRouteMatcher().listRoutes().get(0);
            assertNull(rolledBack.getPluginConfigId());
            assertEquals("v1", rolledBack.getPlugins().get("tag").get("value"));

            // 8. 不支持的 HTTP 方法返回 405
            ManageResponse methodNotAllowed = sendManage(HttpMethod.POST, ManageApiPaths.PLUGINS, "", runtime);
            assertEquals(HttpResponseStatus.METHOD_NOT_ALLOWED, methodNotAllowed.status());
        } finally {
            runtime.close();
        }
        assertEquals(createdCount.get(), closedCount.get(), "runtime.close() 后所有曾创建的插件实例都必须被释放");
    }

    @Test
    void candidatePluginSnapshotIsClosedWhenStoreCommitFails() {
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger closedCount = new AtomicInteger();
        RoutePluginFactory trackedFactory = RoutePluginFactory.of("tracked", 100, cfg -> {
            createdCount.incrementAndGet();
            return new RoutePlugin() {
                @Override
                public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
                    return chain.doFilter(context);
                }

                @Override
                public void close() {
                    closedCount.incrementAndGet();
                }
            };
        });

        Path overlayFile = tempDir.resolve("failing-overlay.json");
        RouteOperationStore failingOps = new RouteOperationStore(overlayFile) {
            @Override
            public synchronized void commit(
                    RouteOverlayStore.AppliedState before,
                    RouteOverlayStore.AppliedState after,
                    Receipt receipt) {
                throw new IllegalStateException("simulated db failure");
            }
        };
        RouteOverlayStore failingStore = new RouteOverlayStore(overlayFile) {
            @Override
            public RouteOperationStore operations() {
                return failingOps;
            }
        };

        GatewayOptions options = GatewayOptions.defaults().toBuilder().registerPlugin(trackedFactory).build();
        RouteConfig initial = route("orders", "/api/orders");
        initial.setPlugins(Map.of("tracked", Map.of()));

        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager(
                new GatewayRuntimeConfigApplier(),
                new RuntimeConfigOverlayStore(tempDir.resolve("fail-runtime-configs.json")));
        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setEnabled(false);
        GatewayRuntime runtime = new GatewayRuntime(
                0,
                List.of(initial),
                2_000,
                3_000,
                filterSettings,
                DiscoverySettings.staticDefaults(),
                null,
                configManager,
                "",
                failingStore,
                options);
        try {
            assertEquals(1, createdCount.get());
            assertEquals(0, closedCount.get());

            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> runtime.updateRoutePlugins(
                    0, "op-db-fail", "orders", null, Map.of("tracked", Map.of("k", "v"))));
            assertTrue(ex.getMessage().contains("simulated db failure"));
            assertEquals(2, createdCount.get());
            assertEquals(1, closedCount.get(), "DB 提交失败时必须立即关闭候选快照中的插件实例，防止泄漏");
            assertEquals(0, runtime.getRevision(), "DB 提交失败不得推进版本号");
        } finally {
            runtime.close();
        }
        assertEquals(2, closedCount.get(), "runtime.close() 释放剩余初始快照实例");
    }

    private GatewayRuntime newRuntime(List<RouteConfig> routes, GatewayOptions options) {
        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager(
                new GatewayRuntimeConfigApplier(),
                new RuntimeConfigOverlayStore(tempDir.resolve("runtime-configs.json")));
        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setEnabled(false);
        return new GatewayRuntime(
                0,
                routes,
                2_000,
                3_000,
                filterSettings,
                DiscoverySettings.staticDefaults(),
                null,
                configManager,
                "",
                new RouteOverlayStore(tempDir.resolve("routes-overlay.json")),
                options);
    }

    private static RouteConfig route(String id, String prefix) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:18080");
        return route;
    }

    private static ManageResponse sendManage(
            HttpMethod method,
            String path,
            String body,
            GatewayRuntime runtime) {
        GatewayManageApi api = new GatewayManageApi(runtime);
        AtomicReference<ChannelHandlerContext> ctxRef = new AtomicReference<>();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
            @Override
            public void handlerAdded(ChannelHandlerContext ctx) {
                ctxRef.set(ctx);
            }
        });
        FullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                method,
                path,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        try {
            api.handle(ctxRef.get(), request, path);
            FullHttpResponse response = channel.readOutbound();
            assertNotNull(response);
            try {
                String json = response.content().toString(StandardCharsets.UTF_8);
                return new ManageResponse(response.status(), JsonCodec.parseObjectMap(json));
            } finally {
                response.release();
            }
        } finally {
            request.release();
            channel.finishAndReleaseAll();
        }
    }

    private record ManageResponse(HttpResponseStatus status, Map<String, Object> body) {
    }
}
