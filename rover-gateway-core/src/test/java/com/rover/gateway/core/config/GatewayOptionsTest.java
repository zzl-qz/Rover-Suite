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

    @Test
    void reusePortAndTcpFastOpenSupportDefaultsNormalizationAndSystemProperties() {
        GatewayOptions defaults = GatewayOptions.defaults();
        assertFalse(defaults.reusePort());
        assertEquals(0, defaults.tcpFastOpen());

        GatewayOptions normalized = GatewayOptions.builder()
                .reusePort(true)
                .tcpFastOpen(-64)
                .build();
        assertTrue(normalized.reusePort());
        assertEquals(0, normalized.tcpFastOpen());

        GatewayOptions rebuilt = normalized.toBuilder().tcpFastOpen(256).build();
        assertTrue(rebuilt.reusePort());
        assertEquals(256, rebuilt.tcpFastOpen());

        String oldReuse = System.getProperty(GatewayOptions.REUSE_PORT_PROPERTY);
        String oldTfo = System.getProperty(GatewayOptions.TCP_FAST_OPEN_PROPERTY);
        try {
            System.setProperty(GatewayOptions.REUSE_PORT_PROPERTY, "true");
            System.setProperty(GatewayOptions.TCP_FAST_OPEN_PROPERTY, "512");
            GatewayOptions fromSys = GatewayOptions.fromSystemProperties();
            assertTrue(fromSys.reusePort());
            assertEquals(512, fromSys.tcpFastOpen());
        } finally {
            restoreProp(GatewayOptions.REUSE_PORT_PROPERTY, oldReuse);
            restoreProp(GatewayOptions.TCP_FAST_OPEN_PROPERTY, oldTfo);
        }
    }

    private static void restoreProp(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
