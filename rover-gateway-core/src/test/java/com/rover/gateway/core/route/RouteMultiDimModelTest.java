package com.rover.gateway.core.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.discovery.DiscoveryType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 多维路由模型（hosts/methods/priority/conditions 与路径模式）的校验、持久化兼容与 Diff 契约测试。
 */
class RouteMultiDimModelTest {

    private final RouteValidator validator = new RouteValidator(DiscoveryType.STATIC, "netty");

    @TempDir
    Path tempDir;

    @Test
    void unsetMultiDimFieldsStayOutOfPersistedRowForHashCompatibility() {
        RouteConfig legacy = staticRoute("legacy-1", "/api/order");
        Map<String, Object> row = RouteOverlayStore.toRow(legacy);
        assertFalse(row.containsKey(RouteField.HOSTS.jsonName()));
        assertFalse(row.containsKey(RouteField.METHODS.jsonName()));
        assertFalse(row.containsKey(RouteField.PRIORITY.jsonName()));
        assertFalse(row.containsKey(RouteField.CONDITIONS.jsonName()));

        RouteConfig restored = RouteOverlayStore.toRoutes(List.of(row)).get(0);
        assertTrue(restored.getHosts().isEmpty());
        assertTrue(restored.getMethods().isEmpty());
        assertNull(restored.getPriority());
        assertTrue(restored.getConditions().isEmpty());
    }

    @Test
    void overlayStoreRoundTripsMultiDimensionalRoutes() {
        RouteConfig route = staticRoute("multi-1", "/api/users/:id");
        route.setHosts(List.of("api.example.com", "*.canary.example.com"));
        route.setMethods(List.of("GET", "POST"));
        route.setPriority(50);
        route.setConditions(List.of(
                RouteCondition.of("header", "X-Env", "==", "canary"),
                RouteCondition.of("query", "ver", "~=", "^v[0-9]+$"),
                RouteCondition.in("query", "region", List.of("us", "eu")),
                RouteCondition.exists("header", "X-Trace-Id")));

        Path overlayPath = tempDir.resolve("routes.overlay.json");
        RouteOverlayStore store = new RouteOverlayStore(overlayPath);
        store.save(4, "op-4", 9999L, List.of(route));

        RouteOverlayStore.AppliedState loaded = new RouteOverlayStore(overlayPath).loadOrNull();
        assertNotNull(loaded);
        assertEquals(1, loaded.routes().size());
        RouteConfig restored = loaded.routes().get(0);
        assertEquals("/api/users/:id", restored.getBusinessPrefix());
        assertEquals(List.of("api.example.com", "*.canary.example.com"), restored.getHosts());
        assertEquals(List.of("GET", "POST"), restored.getMethods());
        assertEquals(50, restored.getPriority());
        assertEquals(4, restored.getConditions().size());
        assertEquals("header", restored.getConditions().get(0).source());
        assertEquals("canary", restored.getConditions().get(0).value());
        assertEquals(List.of("us", "eu"), restored.getConditions().get(2).values());
        assertEquals("exists", restored.getConditions().get(3).operator());
    }

    @Test
    void validatorDeepCopiesAndNormalizesNewFields() {
        RouteConfig original = staticRoute("r1", "=/api/health/");
        original.setHosts(new ArrayList<>(List.of(" API.Example.COM ")));
        original.setMethods(new ArrayList<>(List.of(" get ", "Post")));
        original.setPriority(10);
        original.setConditions(new ArrayList<>(List.of(
                RouteCondition.of("HEADER", "X-Env", "==", "prod"))));

        List<RouteConfig> validated = validator.normalizeAndValidate(List.of(original));
        RouteConfig copy = validated.get(0);

        assertEquals("=/api/health", copy.getBusinessPrefix());
        assertEquals(List.of("api.example.com"), copy.getHosts());
        assertEquals(List.of("GET", "POST"), copy.getMethods());
        assertEquals(10, copy.getPriority());
        assertEquals("header", copy.getConditions().get(0).source());

        // 修改副本不影响原始对象
        copy.getHosts().add("mutated.example.com");
        copy.getMethods().add("DELETE");
        copy.getConditions().add(RouteCondition.exists("query", "debug"));
        assertEquals(1, original.getHosts().size());
        assertEquals(2, original.getMethods().size());
        assertEquals(1, original.getConditions().size());
    }

    @Test
    void validatorAllowsSamePrefixWhenDisambiguatedByDimensionsAndRejectsExactDuplicates() {
        RouteConfig getRoute = staticRoute("r-get", "/api/orders");
        getRoute.setMethods(List.of("GET"));

        RouteConfig postRoute = staticRoute("r-post", "/api/orders");
        postRoute.setMethods(List.of("POST"));

        RouteConfig hostRoute = staticRoute("r-host", "/api/orders");
        hostRoute.setMethods(List.of("GET"));
        hostRoute.setHosts(List.of("admin.example.com"));

        RouteConfig condRoute = staticRoute("r-cond", "/api/orders");
        condRoute.setMethods(List.of("GET"));
        condRoute.setConditions(List.of(RouteCondition.of("header", "X-Env", "==", "canary")));

        List<RouteConfig> ok = validator.normalizeAndValidate(List.of(getRoute, postRoute, hostRoute, condRoute));
        assertEquals(4, ok.size());

        // 维度顺序不同但集合完全相同的重复路由必须被拒绝
        RouteConfig dupA = staticRoute("dup-a", "/api/orders");
        dupA.setMethods(List.of("GET", "POST"));
        dupA.setHosts(List.of("a.example.com", "b.example.com"));

        RouteConfig dupB = staticRoute("dup-b", "/api/orders");
        dupB.setMethods(List.of("post", "get"));
        dupB.setHosts(List.of("B.Example.com", "a.example.com"));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> validator.normalizeAndValidate(List.of(dupA, dupB)));
        assertTrue(ex.getMessage().contains("businessPrefix 重复"));
    }

    @Test
    void validatorRejectsInvalidRegexHostsMethodsConditionsAndPathPatterns() {
        // 非法正则在校验阶段立即被拒
        RouteConfig badRegex = staticRoute("bad-regex", "/api/test");
        badRegex.setConditions(List.of(RouteCondition.of("header", "X-Tag", "~=", "[unclosed")));
        IllegalArgumentException regexErr = assertThrows(IllegalArgumentException.class,
                () -> validator.normalizeAndValidate(List.of(badRegex)));
        assertTrue(regexErr.getMessage().contains("正则"));

        // 非法 Host
        for (String invalidHost : List.of("", "*", "*.", "*.*.example.com", "api.example.com:8080", "http://a.com")) {
            RouteConfig r = staticRoute("bad-host", "/api/test");
            r.setHosts(List.of(invalidHost));
            assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(r)),
                    "应拒绝非法 host: " + invalidHost);
        }

        // 非法 Method
        RouteConfig badMethod = staticRoute("bad-method", "/api/test");
        badMethod.setMethods(List.of("BREW"));
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(badMethod)));

        // 非法 Condition source / operator / empty in values
        RouteConfig badSource = staticRoute("bad-src", "/api/test");
        badSource.setConditions(List.of(RouteCondition.of("cookie", "sid", "==", "1")));
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(badSource)));

        RouteConfig badOp = staticRoute("bad-op", "/api/test");
        badOp.setConditions(List.of(RouteCondition.of("header", "X-A", ">=", "1")));
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(badOp)));

        RouteConfig emptyIn = staticRoute("empty-in", "/api/test");
        emptyIn.setConditions(List.of(RouteCondition.in("query", "env", List.of())));
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(emptyIn)));

        // 非法路径模式：通配符不在末尾、精确标记与通配混用、重复参数名、空参数名、空段
        for (String badPath : List.of(
                "/static/*filepath/extra",
                "=/static/*filepath",
                "/api/:id/sub/:id",
                "/api/:/detail",
                "/api//double",
                "=api/no-slash")) {
            RouteConfig r = staticRoute("bad-path", badPath);
            assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(r)),
                    "应拒绝非法路径模式: " + badPath);
        }
    }

    @Test
    void routeDiffDetectsMultiDimFieldChangesAndDistinguishesSamePrefixWithoutId() {
        RouteConfig before = staticRoute("r1", "/api/users");
        before.setMethods(List.of("GET"));
        before.setPriority(10);

        RouteConfig after = staticRoute("r1", "/api/users");
        after.setMethods(List.of("GET", "POST"));
        after.setPriority(20);
        after.setHosts(List.of("api.example.com"));

        List<RouteDiff.Change> changes = RouteDiff.between(List.of(before), List.of(after));
        assertEquals(1, changes.size());
        assertEquals(RouteDiff.MODIFIED, changes.get(0).kind());
        assertTrue(changes.get(0).detail().contains("methods:"));
        assertTrue(changes.get(0).detail().contains("priority:"));
        assertTrue(changes.get(0).detail().contains("hosts:"));

        // 无 id 的同前缀多维路由也能准确 diff
        RouteConfig noIdGet = staticRoute(null, "/api/items");
        noIdGet.setMethods(List.of("GET"));
        RouteConfig noIdPost = staticRoute(null, "/api/items");
        noIdPost.setMethods(List.of("POST"));
        List<RouteDiff.Change> addSecond = RouteDiff.between(List.of(noIdGet), List.of(noIdGet, noIdPost));
        assertEquals(1, addSecond.size());
        assertEquals(RouteDiff.ADDED, addSecond.get(0).kind());
    }

    private static RouteConfig staticRoute(String id, String prefix) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:8080");
        return route;
    }
}
