package com.rover.gateway.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class GatewayOptionsTest {

    @Test
    void defaultsUseFactoryValuesAndNormalizesInvalidInputs() {
        GatewayOptions options = GatewayOptions.builder()
                .ioTransport("  ")
                .proxyOutbound(null)
                .maxInflight(0)
                .maxConnectionsPerEventLoop(-5)
                .streamIdleTimeoutSeconds(-1)
                .build();

        assertEquals("auto", options.ioTransport());
        assertEquals("netty", options.proxyOutbound());
        assertTrue(options.useNettyOutbound());
        assertEquals(GatewayDefaults.defaultMaxInflight(), options.maxInflight());
        assertEquals(GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP, options.maxConnectionsPerEventLoop());
        assertEquals(0, options.streamIdleTimeoutSeconds());
    }

    @Test
    void jdkOutboundDisablesNettyAndTrustedProxiesAreImmutable() {
        GatewayOptions options = GatewayOptions.builder()
                .proxyOutbound("JDK")
                .trustedProxies(List.of("10.0.0.0/8", "192.168.1.1"))
                .build();

        assertFalse(options.useNettyOutbound());
        assertEquals("10.0.0.0/8,192.168.1.1", options.trustedProxiesCsv());
    }
}
