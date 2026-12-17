package com.rover.admin.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.admin.client.ManageApiCallException;
import com.rover.admin.client.ManageHttpClient;
import com.rover.admin.config.AdminProperties;
import com.rover.admin.security.AdminUserStore;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.log.LogQuery;
import com.rover.common.log.Record;
import com.rover.common.log.RecordStore;
import com.rover.common.log.RecordType;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.plugin.RoutePluginRegistry;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** 验证插件目录、单路由插件编排、插件组合模板代理接口，以及鉴权/CSRF/审计落盘。 */
@SpringBootTest
@TestPropertySource(properties = {
        "rover.admin.log-store-path=./target/test-data/AdminPluginControllerTest/rover",
        "rover.admin.gateway-url=http://127.0.0.1:18080"
})
@AutoConfigureMockMvc
class AdminPluginControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AdminProperties properties;

    @Autowired
    private RecordStore recordStore;

    @Autowired
    private AdminUserStore userStore;

    @MockitoBean
    private ManageHttpClient manageHttpClient;

    @BeforeEach
    void setUp() {
        reset(manageHttpClient);
        userStore.saveAccount("plugin-viewer", "test-viewer-password", Set.of("VIEWER"), "default", true);
    }

    @Test
    void enforcesAuthAndCsrfAndRbacOnPluginEndpoints() throws Exception {
        mockMvc.perform(get("/api/plugins"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/plugin-configs"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put("/api/routes/plugins")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"orders\",\"revision\":1,\"plugins\":{}}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put("/api/plugin-configs")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pluginConfigs\":{}}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"orders\",\"revision\":1,\"plugins\":{}}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/plugin-configs")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pluginConfigs\":{}}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user("plugin-viewer"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"orders\",\"revision\":1,\"plugins\":{}}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/plugin-configs")
                        .with(user("plugin-viewer"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pluginConfigs\":{}}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(manageHttpClient);
    }

    @Test
    void loadsPluginCatalogAndSummary() throws Exception {
        var payload = MAPPER.readTree("""
                {
                  "count": 2,
                  "plugins": [
                    {"name": "cors", "defaultPriority": 150, "description": "CORS", "source": "BUILTIN"},
                    {"name": "rate-limit", "defaultPriority": 300, "description": "限流", "source": "BUILTIN"}
                  ],
                  "pluginConfigs": {
                    "public-api": {"cors": {"allowOrigins": ["*"]}}
                  },
                  "routes": [
                    {"routeId": "orders", "businessPrefix": "/api/orders",
                     "pluginConfigId": "public-api", "plugins": [{"name": "cors", "priority": 150}]}
                  ]
                }
                """);
        when(manageHttpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.PLUGINS))
                .thenReturn(payload);

        mockMvc.perform(get("/api/plugins").with(user(AdminUserStore.DEFAULT_USERNAME)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.plugins[0].name").value("cors"))
                .andExpect(jsonPath("$.pluginConfigs.public-api.cors.allowOrigins[0]").value("*"))
                .andExpect(jsonPath("$.routes[0].routeId").value("orders"));
    }

    @Test
    void updatesRoutePluginsGeneratesOperationIdAndLogsAudit() throws Exception {
        String routeId = "orders-ok-" + System.nanoTime();
        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.ROUTES_PLUGINS),
                any()))
                .thenReturn(Map.of(
                        "status", "APPLIED",
                        "revision", 4,
                        "operationId", "op-gen",
                        "message", "路由插件已更新",
                        "routes", List.of()));

        String body = """
                {
                  "routeId": "%s",
                  "revision": 3,
                  "pluginConfigId": "public-api",
                  "plugins": {"rate-limit": {"permitsPerSecond": 50}}
                }
                """.formatted(routeId);

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.revision").value(4));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(manageHttpClient).putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.ROUTES_PLUGINS),
                captor.capture());
        assertThat(captor.getValue().get("operationId")).isInstanceOf(String.class);
        assertThat(String.valueOf(captor.getValue().get("operationId"))).isNotBlank();

        List<Record> records = awaitAuditRecords(routeId, RecordType.CONFIG_CHANGE);
        assertThat(records).isNotEmpty();
        assertThat(records.get(0).payload()).contains("updateRoutePlugins");
        assertThat(records.get(0).payload()).contains("public-api");
    }

    @Test
    void supportsPostAliasForRoutePluginsUpdate() throws Exception {
        String routeId = "orders-post-" + System.nanoTime();
        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.ROUTES_PLUGINS),
                any()))
                .thenReturn(Map.of("status", "APPLIED", "revision", 2, "operationId", "op-post"));

        mockMvc.perform(post("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"" + routeId
                                + "\",\"revision\":1,\"operationId\":\"op-post\",\"plugins\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"));
    }

    @Test
    void rejectsMissingRouteIdOrRevisionBeforeCallingGateway() throws Exception {
        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"revision\":1,\"plugins\":{}}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"orders\",\"plugins\":{}}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(manageHttpClient);
    }

    @Test
    void propagatesInvalidPlugin400AndRevisionConflict409WithErrorAudit() throws Exception {
        String badRoute = "orders-bad-" + System.nanoTime();
        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.ROUTES_PLUGINS),
                any()))
                .thenThrow(new ManageApiCallException(400, "未知路由插件: unknown-plugin"));

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"" + badRoute
                                + "\",\"revision\":2,\"plugins\":{\"unknown-plugin\":{}}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("未知路由插件: unknown-plugin"));

        List<Record> badRecords = awaitAuditRecords(badRoute, RecordType.ERROR);
        assertThat(badRecords).isNotEmpty();

        String conflictRoute = "orders-conflict-" + System.nanoTime();
        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.ROUTES_PLUGINS),
                any()))
                .thenThrow(new ManageApiCallException(409, "版本冲突：期望 2，当前 5"));

        mockMvc.perform(put("/api/routes/plugins")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routeId\":\"" + conflictRoute + "\",\"revision\":2,\"plugins\":{}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("版本冲突：期望 2，当前 5"));

        List<Record> conflictRecords = awaitAuditRecords(conflictRoute, RecordType.ERROR);
        assertThat(conflictRecords).isNotEmpty();
    }

    @Test
    void loadsAndUpdatesPluginConfigsWithAuditAndErrorPropagation() throws Exception {
        var configsPayload = MAPPER.readTree("""
                {"count":1,"pluginConfigs":{"public-api":{"cors":{"allowOrigins":["*"]}}}}
                """);
        when(manageHttpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.PLUGIN_CONFIGS))
                .thenReturn(configsPayload);

        mockMvc.perform(get("/api/plugin-configs").with(user(AdminUserStore.DEFAULT_USERNAME)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.pluginConfigs.public-api.cors.allowOrigins[0]").value("*"));

        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.PLUGIN_CONFIGS),
                any()))
                .thenReturn(Map.of(
                        "status", "APPLIED",
                        "message", "插件组合模板已热更新",
                        "count", 1,
                        "pluginConfigs", Map.of("public-api", Map.of("cors", Map.of("allowOrigins", List.of("*"))))));

        mockMvc.perform(put("/api/plugin-configs")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pluginConfigs\":{\"public-api\":{\"cors\":{\"allowOrigins\":[\"*\"]}}}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.count").value(1));

        List<Record> changeRecords = awaitAuditRecords("plugin-configs", RecordType.CONFIG_CHANGE);
        assertThat(changeRecords).isNotEmpty();
        assertThat(changeRecords.get(0).payload()).contains("updatePluginConfigs");

        when(manageHttpClient.putJson(
                eq(properties.getGatewayUrl()),
                eq(ManageApiPaths.PLUGIN_CONFIGS),
                any()))
                .thenThrow(new ManageApiCallException(400, "pluginConfigs 模板 ID 不能为空"));

        mockMvc.perform(put("/api/plugin-configs")
                        .with(user(AdminUserStore.DEFAULT_USERNAME))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pluginConfigs\":{\"\":{}}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("pluginConfigs 模板 ID 不能为空"));
    }

    @Test
    void syncsAll18BuiltinPluginsBetweenDataPlaneRegistryAndAdminPresets() throws Exception {
        try (RoutePluginRegistry registry = new RoutePluginRegistry()) {
            List<PluginMetadata> builtins = registry.listMetadata().stream()
                    .filter(meta -> RoutePluginConstants.SOURCE_BUILTIN.equals(meta.source()))
                    .toList();
            assertThat(builtins).hasSize(18);

            String pluginsJs = readClasspathResource("/static/js/pages/plugins.js");
            for (PluginMetadata meta : builtins) {
                Pattern entryPattern = Pattern.compile(
                        "(?:'" + Pattern.quote(meta.name()) + "'|\\b" + Pattern.quote(meta.name())
                                + "\\b)\\s*:\\s*\\{\\s*defaultPriority:\\s*" + meta.defaultPriority() + "\\b");
                assertThat(entryPattern.matcher(pluginsJs).find())
                        .as("plugins.js must define preset for %s with defaultPriority=%d",
                                meta.name(), meta.defaultPriority())
                        .isTrue();
                assertThat(pluginsJs).contains("'" + meta.name() + "'");
            }

            // response-compress 必须明确仅标注 gzip/deflate，绝不出现 br/zstd
            String compressBlock = extractPresetBlock(pluginsJs, "'response-compress':", "'traffic-mirror':");
            assertThat(compressBlock).contains("gzip").contains("deflate");
            assertThat(compressBlock.toLowerCase()).doesNotContain("zstd").doesNotContain("brotli");
            assertThat(Pattern.compile("\\bbr\\b", Pattern.CASE_INSENSITIVE).matcher(compressBlock).find()).isFalse();

            // 升级后的 jwt-auth / rate-limit / waf 必须包含全量新特性示例与诚实约束说明
            String jwtBlock = extractPresetBlock(pluginsJs, "'jwt-auth':", "'ext-plugin-pre-req':");
            assertThat(jwtBlock).contains("RS256", "ES256", "publicKey", "jwksUri", "oidcIssuer");

            String rateLimitBlock = extractPresetBlock(pluginsJs, "'rate-limit':", "'grpc-transcode':");
            assertThat(rateLimitBlock)
                    .contains("policy: 'redis'", "redisHost", "redisPort", "fallbackToLocal: true")
                    .contains("TLS", "Sentinel", "Cluster");

            String wafBlock = extractPresetBlock(pluginsJs, "waf: {", "cors: {");
            assertThat(wafBlock).contains("inspectBody", "maxBodyInspectBytes", "customRules");

            // 验证新增 6 插件与升级后插件的典型配置可通过真实数据面 Factory 编译校验
            assertCompilesCleanly(registry, "access-log", Map.of("sink", "stdout", "sampleRate", 1.0));
            assertCompilesCleanly(registry, "response-compress", Map.of(
                    "level", 6, "minLength", 1024, "encodings", List.of("gzip", "deflate")));
            assertCompilesCleanly(registry, "proxy-cache", Map.of(
                    "store", "memory", "maxEntries", 128, "ttlSeconds", 30));
            assertCompilesCleanly(registry, "request-validation", Map.of(
                    "requiredHeaders", List.of("X-Tenant-Id"),
                    "maxBodyBytes", 65536,
                    "bodySchema", Map.of("type", "object", "required", List.of("name"))));
            assertCompilesCleanly(registry, "circuit-breaker", Map.of(
                    "windowSeconds", 10, "minRequests", 20, "errorRateThreshold", 0.5, "fallbackStatus", 503));
            assertCompilesCleanly(registry, "grpc-transcode", Map.of(
                    "service", "demo.Greeter", "method", "SayHello", "timeoutMs", 3000));
            assertCompilesCleanly(registry, "waf", Map.of(
                    "mode", "block",
                    "inspectBody", true,
                    "maxBodyInspectBytes", 65536,
                    "customRules", List.of(Map.of("id", "r1", "category", "custom", "pattern", "/.env"))));
            assertCompilesCleanly(registry, "jwt-auth", Map.of(
                    "algorithms", List.of("RS256", "ES256"),
                    "jwksUri", "https://idp.example.com/.well-known/jwks.json"));
            assertCompilesCleanly(registry, "jwt-auth", Map.of(
                    "algorithms", List.of("RS256", "ES256"),
                    "oidcIssuer", "https://accounts.example.com"));
            assertCompilesCleanly(registry, "rate-limit", Map.of(
                    "policy", "local", "algorithm", "token_bucket", "permitsPerSecond", 100, "burst", 200));
        }
    }

    @Test
    void proxiesAll18PluginsCatalogAndAcceptsNewAndUpgradedPluginConfigs() throws Exception {
        try (RoutePluginRegistry registry = new RoutePluginRegistry()) {
            List<Map<String, Object>> rows = registry.listMetadata().stream()
                    .map(meta -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("name", meta.name());
                        row.put("defaultPriority", meta.defaultPriority());
                        row.put("description", meta.description());
                        row.put("source", meta.source());
                        return row;
                    })
                    .toList();
            assertThat(rows).hasSize(18);

            Map<String, Object> catalogBody = new LinkedHashMap<>();
            catalogBody.put("count", rows.size());
            catalogBody.put("plugins", rows);
            catalogBody.put("pluginConfigs", Map.of());
            catalogBody.put("routes", List.of());
            when(manageHttpClient.getJson(properties.getGatewayUrl(), ManageApiPaths.PLUGINS))
                    .thenReturn(MAPPER.valueToTree(catalogBody));

            mockMvc.perform(get("/api/plugins").with(user(AdminUserStore.DEFAULT_USERNAME)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.count").value(18))
                    .andExpect(jsonPath("$.plugins.length()").value(18))
                    .andExpect(jsonPath("$.plugins[0].name").value("access-log"))
                    .andExpect(jsonPath("$.plugins[17].name").value("traffic-mirror"));

            Map<String, Object> routePlugins = new LinkedHashMap<>();
            routePlugins.put("access-log", Map.of("sink", "stdout", "sampleRate", 1.0));
            routePlugins.put("proxy-cache", Map.of("store", "memory", "ttlSeconds", 30));
            routePlugins.put("request-validation", Map.of("requiredHeaders", List.of("X-Tenant-Id")));
            routePlugins.put("waf", Map.of(
                    "mode", "block",
                    "inspectBody", true,
                    "maxBodyInspectBytes", 65536,
                    "customRules", List.of(Map.of("id", "custom-1", "category", "custom", "pattern", "/.env"))));
            routePlugins.put("circuit-breaker", Map.of("windowSeconds", 10, "minRequests", 20));
            routePlugins.put("jwt-auth", Map.of(
                    "algorithms", List.of("RS256", "ES256"),
                    "jwksUri", "https://idp.example.com/.well-known/jwks.json"));
            routePlugins.put("rate-limit", Map.of(
                    "policy", "redis",
                    "redisHost", "127.0.0.1",
                    "redisPort", 6379,
                    "fallbackToLocal", true));
            routePlugins.put("grpc-transcode", Map.of("service", "demo.Greeter", "method", "SayHello"));
            routePlugins.put("response-compress", Map.of("encodings", List.of("gzip", "deflate"), "level", 6));

            Map<String, Object> updatePayload = new LinkedHashMap<>();
            updatePayload.put("routeId", "full-18-sync-route");
            updatePayload.put("revision", 1);
            updatePayload.put("plugins", routePlugins);

            when(manageHttpClient.putJson(
                    eq(properties.getGatewayUrl()),
                    eq(ManageApiPaths.ROUTES_PLUGINS),
                    any()))
                    .thenReturn(Map.of("status", "APPLIED", "revision", 2, "operationId", "op-18"));

            mockMvc.perform(put("/api/routes/plugins")
                            .with(user(AdminUserStore.DEFAULT_USERNAME))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsString(updatePayload)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("APPLIED"));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> routeCaptor = ArgumentCaptor.forClass(Map.class);
            verify(manageHttpClient).putJson(
                    eq(properties.getGatewayUrl()),
                    eq(ManageApiPaths.ROUTES_PLUGINS),
                    routeCaptor.capture());
            @SuppressWarnings("unchecked")
            Map<String, Object> forwardedPlugins = (Map<String, Object>) routeCaptor.getValue().get("plugins");
            assertThat(forwardedPlugins).containsKeys(
                    "access-log", "proxy-cache", "request-validation", "waf",
                    "circuit-breaker", "jwt-auth", "rate-limit", "grpc-transcode", "response-compress");

            Map<String, Object> all18Template = new LinkedHashMap<>();
            for (PluginMetadata meta : registry.listMetadata()) {
                all18Template.put(meta.name(), Map.of("_priority", meta.defaultPriority()));
            }
            Map<String, Object> tplBody = Map.of("pluginConfigs", Map.of("all-18-suite", all18Template));
            when(manageHttpClient.putJson(
                    eq(properties.getGatewayUrl()),
                    eq(ManageApiPaths.PLUGIN_CONFIGS),
                    any()))
                    .thenReturn(Map.of("status", "APPLIED", "count", 1, "pluginConfigs", tplBody.get("pluginConfigs")));

            mockMvc.perform(put("/api/plugin-configs")
                            .with(user(AdminUserStore.DEFAULT_USERNAME))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsString(tplBody)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("APPLIED"))
                    .andExpect(jsonPath("$.count").value(1));
        }
    }

    private static void assertCompilesCleanly(
            RoutePluginRegistry registry, String name, Map<String, Object> config) {
        RoutePluginFactory factory = registry.find(name).orElseThrow(
                () -> new AssertionError("Missing built-in factory: " + name));
        RoutePlugin plugin = factory.create(config);
        assertThat(plugin).isNotNull();
        plugin.close();
    }

    private static String readClasspathResource(String path) throws Exception {
        try (InputStream in = AdminPluginControllerTest.class.getResourceAsStream(path)) {
            assertThat(in).as("Classpath resource %s should exist", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String extractPresetBlock(String content, String startMarker, String endMarker) {
        int start = content.indexOf(startMarker);
        assertThat(start).as("Marker %s not found", startMarker).isGreaterThanOrEqualTo(0);
        int end = content.indexOf(endMarker, start + startMarker.length());
        assertThat(end).as("End marker %s not found after %s", endMarker, startMarker).isGreaterThan(start);
        return content.substring(start, end);
    }

    /** JdbcRecordStore 异步落盘，轮询等待目标审计记录可见，避免与后台写线程竞态。 */
    private List<Record> awaitAuditRecords(String target, RecordType type) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        List<Record> records = List.of();
        while (System.nanoTime() < deadline) {
            records = recordStore.query(new LogQuery(null, null, target, List.of(type), 20));
            if (!records.isEmpty()) {
                return records;
            }
            Thread.sleep(15L);
        }
        return records;
    }
}
