package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.gateway.bootstrap.config.GatewayConfig.RouteProperties;
import com.rover.gateway.core.plugin.RoutePluginCompiler;
import com.rover.gateway.core.plugin.RoutePluginRegistry;
import com.rover.gateway.core.plugin.RoutePluginSnapshot;
import com.rover.gateway.core.route.RouteConfig;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GatewayConfigPluginTest {

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    @Test
    @SuppressWarnings("unchecked")
    void yamlLoadsPluginConfigsAndRoutePluginsAndMapsDefensiveCopies() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    pluginConfigs:
                      standard-api:
                        ip-restriction:
                          whitelist:
                            - "10.0.0.0/8"
                            - "192.168.0.0/16"
                        cors: {}
                        rate-limit:
                          _priority: 280
                          algorithm: token_bucket
                          key: ip
                          permitsPerSecond: 100
                          burst: 200
                    routes:
                      - id: order-api
                        businessPrefix: /api/orders
                        targetUrl: http://127.0.0.1:8081
                        pluginConfigId: "  standard-api  "
                        plugins:
                          key-auth:
                            _priority: 190
                            header: X-API-Key
                            keys:
                              k-prod-01: order-client
                          cors:
                            _disabled: true
                          header-rewrite:
                            set:
                              X-Gateway: rover
                            remove:
                              - X-Internal-Debug
                      - id: public-health
                        businessPrefix: /healthz
                        targetUrl: http://127.0.0.1:8082
                        pluginConfigId: "   "
                """;

        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        assertDoesNotThrow(config::validate);

        Map<String, Map<String, Map<String, Object>>> pluginConfigs = GatewayConfigMapper.toPluginConfigs(config);
        assertEquals(1, pluginConfigs.size());
        assertTrue(pluginConfigs.containsKey("standard-api"));
        Map<String, Map<String, Object>> standard = pluginConfigs.get("standard-api");
        assertEquals(List.of("ip-restriction", "cors", "rate-limit"), new ArrayList<>(standard.keySet()));
        assertEquals(280, standard.get("rate-limit").get(RoutePluginConstants.META_PRIORITY));
        assertEquals(List.of("10.0.0.0/8", "192.168.0.0/16"), standard.get("ip-restriction").get("whitelist"));

        // 验证 toPluginConfigs 返回深拷贝，修改副本不污染原配置
        ((List<String>) standard.get("ip-restriction").get("whitelist")).add("127.0.0.1");
        standard.put("extra", Map.of());
        Map<String, Map<String, Map<String, Object>>> freshPluginConfigs = config.toPluginConfigs();
        assertNotSame(pluginConfigs, freshPluginConfigs);
        assertEquals(3, freshPluginConfigs.get("standard-api").size());
        assertEquals(
                List.of("10.0.0.0/8", "192.168.0.0/16"),
                freshPluginConfigs.get("standard-api").get("ip-restriction").get("whitelist"));

        List<RouteConfig> routes = config.toRouteConfigs();
        assertEquals(2, routes.size());

        RouteConfig orderRoute = routes.get(0);
        assertEquals("standard-api", orderRoute.getPluginConfigId());
        assertEquals(List.of("key-auth", "cors", "header-rewrite"), new ArrayList<>(orderRoute.getPlugins().keySet()));
        assertEquals(190, orderRoute.getPlugins().get("key-auth").get(RoutePluginConstants.META_PRIORITY));
        assertEquals(Boolean.TRUE, orderRoute.getPlugins().get("cors").get(RoutePluginConstants.META_DISABLED));

        // 验证 RouteConfig.plugins 返回深拷贝，修改嵌套 Map/List 不污染原 GatewayConfig
        ((Map<String, Object>) orderRoute.getPlugins().get("header-rewrite").get("set")).put("X-Mutated", "1");
        ((List<String>) orderRoute.getPlugins().get("header-rewrite").get("remove")).add("X-Other");
        RouteConfig orderRouteAgain = config.toRouteConfigs().get(0);
        assertEquals(Map.of("X-Gateway", "rover"), orderRouteAgain.getPlugins().get("header-rewrite").get("set"));
        assertEquals(List.of("X-Internal-Debug"), orderRouteAgain.getPlugins().get("header-rewrite").get("remove"));

        // 空白 pluginConfigId 归一化为 null
        RouteConfig healthRoute = routes.get(1);
        assertNull(healthRoute.getPluginConfigId());
        assertTrue(healthRoute.getPlugins().isEmpty());

        // 验证 toGatewayOptions() 也已注入 YAML pluginConfigs
        assertEquals(1, config.toGatewayOptions().pluginConfigs().size());
        assertTrue(config.toGatewayOptions().pluginConfigs().containsKey("standard-api"));
    }

    @Test
    void toPluginConfigsHandlesNullAndEmptySafely() {
        assertTrue(GatewayConfigMapper.toPluginConfigs(null).isEmpty());
        assertTrue(GatewayConfigMapper.toPluginConfigs(new GatewayConfig()).isEmpty());
    }

    @Test
    void rejectsUnknownRoutePluginConfigId() {
        GatewayConfig config = staticConfigWithRoute("/api/orders");
        config.gatewayProperties().getPluginConfigs().put("base-api", Map.of("cors", Map.of()));
        config.gatewayProperties().getRoutes().get(0).setPluginConfigId("missing-bundle");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(error.getMessage().contains("missing-bundle"));
        assertTrue(error.getMessage().contains("pluginConfigId"));
    }

    @Test
    void rejectsInvalidPluginConfigsStructureEvenWithoutRoutes() {
        GatewayConfig blankId = new GatewayConfig();
        blankId.gatewayProperties().getPluginConfigs().put("   ", Map.of("cors", Map.of()));
        IllegalArgumentException blankIdErr = assertThrows(IllegalArgumentException.class, blankId::validate);
        assertTrue(blankIdErr.getMessage().contains("组合 ID"));

        GatewayConfig duplicateTrimmedId = new GatewayConfig();
        duplicateTrimmedId.gatewayProperties().getPluginConfigs().put("base", Map.of("cors", Map.of()));
        duplicateTrimmedId.gatewayProperties().getPluginConfigs().put(" base ", Map.of("cors", Map.of()));
        IllegalArgumentException dupErr = assertThrows(IllegalArgumentException.class, duplicateTrimmedId::validate);
        assertTrue(dupErr.getMessage().contains("重复"));

        GatewayConfig nullBundle = new GatewayConfig();
        nullBundle.gatewayProperties().getPluginConfigs().put("base", null);
        IllegalArgumentException nullBundleErr = assertThrows(IllegalArgumentException.class, nullBundle::validate);
        assertTrue(nullBundleErr.getMessage().contains("base"));

        GatewayConfig blankPluginName = new GatewayConfig();
        Map<String, Map<String, Object>> badBundle = new LinkedHashMap<>();
        badBundle.put("  ", Map.of());
        blankPluginName.gatewayProperties().getPluginConfigs().put("base", badBundle);
        IllegalArgumentException blankPluginErr = assertThrows(
                IllegalArgumentException.class, blankPluginName::validate);
        assertTrue(blankPluginErr.getMessage().contains("插件名称"));

        GatewayConfig nullPluginConfig = new GatewayConfig();
        Map<String, Map<String, Object>> nullValueBundle = new LinkedHashMap<>();
        nullValueBundle.put("cors", null);
        nullPluginConfig.gatewayProperties().getPluginConfigs().put("base", nullValueBundle);
        IllegalArgumentException nullPluginErr = assertThrows(
                IllegalArgumentException.class, nullPluginConfig::validate);
        assertTrue(nullPluginErr.getMessage().contains("cors"));
    }

    @Test
    void rejectsNullPluginConfigLoadedFromYaml() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    discovery:
                      type: static
                    routes:
                      - id: demo
                        businessPrefix: /api/demo
                        targetUrl: http://127.0.0.1:8081
                        plugins:
                          cors:
                """;
        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, config::validate);
        assertTrue(error.getMessage().contains("cors"));
        assertTrue(error.getMessage().contains("Map"));
    }

    @Test
    void rejectsMalformedPriorityInBundleAndRoute() {
        Object[] badPriorities = new Object[]{"high", "100", 1.5d, true, Long.MAX_VALUE, null};
        for (Object bad : badPriorities) {
            GatewayConfig bundleConfig = new GatewayConfig();
            Map<String, Object> pluginMap = new LinkedHashMap<>();
            pluginMap.put(RoutePluginConstants.META_PRIORITY, bad);
            bundleConfig.gatewayProperties().getPluginConfigs().put("base", Map.of("cors", pluginMap));
            IllegalArgumentException bundleErr = assertThrows(
                    IllegalArgumentException.class,
                    bundleConfig::validate,
                    "expected failure for bundle _priority=" + bad);
            assertTrue(bundleErr.getMessage().contains(RoutePluginConstants.META_PRIORITY));

            GatewayConfig routeConfig = staticConfigWithRoute("/api/orders");
            routeConfig.gatewayProperties().getRoutes().get(0).setPlugins(Map.of("cors", pluginMap));
            IllegalArgumentException routeErr = assertThrows(
                    IllegalArgumentException.class,
                    routeConfig::validate,
                    "expected failure for route _priority=" + bad);
            assertTrue(routeErr.getMessage().contains(RoutePluginConstants.META_PRIORITY));
        }
    }

    @Test
    void rejectsMalformedDisabledInBundleAndRoute() {
        Object[] badDisabled = new Object[]{"true", "yes", 1, 0, null};
        for (Object bad : badDisabled) {
            GatewayConfig bundleConfig = new GatewayConfig();
            Map<String, Object> pluginMap = new LinkedHashMap<>();
            pluginMap.put(RoutePluginConstants.META_DISABLED, bad);
            bundleConfig.gatewayProperties().getPluginConfigs().put("base", Map.of("cors", pluginMap));
            IllegalArgumentException bundleErr = assertThrows(
                    IllegalArgumentException.class,
                    bundleConfig::validate,
                    "expected failure for bundle _disabled=" + bad);
            assertTrue(bundleErr.getMessage().contains(RoutePluginConstants.META_DISABLED));

            GatewayConfig routeConfig = staticConfigWithRoute("/api/orders");
            routeConfig.gatewayProperties().getRoutes().get(0).setPlugins(Map.of("cors", pluginMap));
            IllegalArgumentException routeErr = assertThrows(
                    IllegalArgumentException.class,
                    routeConfig::validate,
                    "expected failure for route _disabled=" + bad);
            assertTrue(routeErr.getMessage().contains(RoutePluginConstants.META_DISABLED));
        }
    }

    @Test
    void acceptsValidIntegerTypesForPriorityAndBooleansForDisabled() {
        Object[] validPriorities = new Object[]{
                -100, 0, 250, Integer.MIN_VALUE, Integer.MAX_VALUE,
                (short) 42, (byte) 7, 300L, BigInteger.valueOf(500)
        };
        for (Object priority : validPriorities) {
            GatewayConfig config = staticConfigWithRoute("/api/ok");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put(RoutePluginConstants.META_PRIORITY, priority);
            params.put(RoutePluginConstants.META_DISABLED, Boolean.FALSE);
            config.gatewayProperties().getRoutes().get(0).setPlugins(Map.of("cors", params));
            assertDoesNotThrow(config::validate, "expected valid _priority=" + priority);
        }
    }

    @Test
    void productionExampleYamlLoadsAndValidates() throws Exception {
        Path examplePath = Path.of("../deploy/production/rover-gateway.example.yml");
        if (!Files.exists(examplePath)) {
            examplePath = Path.of("deploy/production/rover-gateway.example.yml");
        }
        assertTrue(Files.exists(examplePath), "production example YAML should exist");
        GatewayConfig config = YAML_MAPPER.readValue(examplePath.toFile(), GatewayConfig.class);
        assertDoesNotThrow(config::validate);
        List<RouteConfig> routes = config.toRouteConfigs();
        assertTrue(!routes.isEmpty());
        try (RoutePluginRegistry registry = new RoutePluginRegistry()) {
            RoutePluginSnapshot snapshot = new RoutePluginCompiler(registry)
                    .compile(routes, config.toGatewayOptions().pluginConfigs());
            try {
                assertTrue(snapshot.pluginsFor(routes.get(0)).length >= 5);
            } finally {
                snapshot.closeAll();
            }
        }
    }

    private static GatewayConfig staticConfigWithRoute(String prefix) {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getDiscovery().setType("static");
        RouteProperties route = new RouteProperties();
        route.setId("route-" + prefix.replace('/', '-'));
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:8081");
        config.gatewayProperties().getRoutes().add(route);
        return config;
    }
}
