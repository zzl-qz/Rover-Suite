package com.rover.gateway.core.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.discovery.DiscoveryType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 路由级超时字段（requestTimeoutMillis / streamIdleTimeoutSeconds）的契约：
 * 校验范围、持久化往返、未设置时不污染存量路由的落盘行（否则回执哈希会变）。
 */
class RouteStreamTimeoutFieldsTest {

    private final RouteValidator validator = new RouteValidator(DiscoveryType.STATIC);

    private static RouteConfig route() {
        RouteConfig route = new RouteConfig();
        route.setId("r");
        route.setBusinessPrefix("/r");
        route.setTargetUrl("http://127.0.0.1:8080");
        return route;
    }

    @Test
    void unsetFieldsStayOutOfThePersistedRow() {
        Map<String, Object> row = RouteOverlayStore.toRow(route());
        assertFalse(row.containsKey("requestTimeoutMillis"));
        assertFalse(row.containsKey("streamIdleTimeoutSeconds"));
        RouteConfig back = RouteOverlayStore.toRoutes(List.of(row)).get(0);
        assertNull(back.getRequestTimeoutMillis());
        assertNull(back.getStreamIdleTimeoutSeconds());
    }

    @Test
    void valuesRoundTripThroughOverlayAndSurviveValidation() {
        RouteConfig route = route();
        route.setRequestTimeoutMillis(1500);
        route.setStreamIdleTimeoutSeconds(0);
        RouteConfig back = RouteOverlayStore.toRoutes(RouteOverlayStore.toRows(List.of(route))).get(0);
        assertEquals(1500, back.getRequestTimeoutMillis());
        assertEquals(0, back.getStreamIdleTimeoutSeconds(), "0 表示不限，必须和未设置区分开");

        RouteConfig validated = validator.normalizeAndValidate(List.of(back)).get(0);
        assertEquals(1500, validated.getRequestTimeoutMillis());
        assertEquals(0, validated.getStreamIdleTimeoutSeconds());
    }

    @Test
    void changingTheFieldsChangesThePersistedRow() {
        RouteConfig changed = route();
        changed.setRequestTimeoutMillis(1000);
        assertTrue(!RouteOverlayStore.toRow(route()).equals(RouteOverlayStore.toRow(changed)),
                "改了超时就必须是不同的路由内容，代次才会正确递增");
    }

    @Test
    void outOfRangeValuesAreRejected() {
        RouteConfig zeroRequest = route();
        zeroRequest.setRequestTimeoutMillis(0);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(zeroRequest)));

        RouteConfig hugeRequest = route();
        hugeRequest.setRequestTimeoutMillis(RouteConfig.MAX_REQUEST_TIMEOUT_MILLIS + 1);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(hugeRequest)));

        RouteConfig negativeIdle = route();
        negativeIdle.setStreamIdleTimeoutSeconds(-1);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(negativeIdle)));

        RouteConfig hugeIdle = route();
        hugeIdle.setStreamIdleTimeoutSeconds(RouteConfig.MAX_STREAM_IDLE_TIMEOUT_SECONDS + 1);
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(hugeIdle)));
    }

    @Test
    void removingTimeoutOverridesAppearsInRoutePreview() {
        RouteConfig configured = route();
        configured.setRequestTimeoutMillis(1000);
        configured.setStreamIdleTimeoutSeconds(0);
        var changes = RouteDiff.between(List.of(configured), List.of(route()));
        assertEquals(1, changes.size());
        assertEquals(RouteDiff.MODIFIED, changes.get(0).kind());
        assertTrue(changes.get(0).detail().contains("requestTimeoutMillis: 1000 →"));
        assertTrue(changes.get(0).detail().contains("streamIdleTimeoutSeconds: 0 →"));
    }

    @Test
    void nonIntegerValueInPersistedRowIsReportedNotSilentlyDropped() {
        Map<String, Object> row = new java.util.LinkedHashMap<>(RouteOverlayStore.toRow(route()));
        for (Object invalid : List.of("abc", 1000.5, 4294967296L)) {
            row.put("streamIdleTimeoutSeconds", invalid);
            assertThrows(IllegalArgumentException.class, () -> RouteOverlayStore.toRoutes(List.of(row)));
        }
    }
}
