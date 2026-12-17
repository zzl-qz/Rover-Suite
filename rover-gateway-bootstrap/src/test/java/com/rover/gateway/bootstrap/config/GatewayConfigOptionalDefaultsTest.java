package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import org.junit.jupiter.api.Test;

class GatewayConfigOptionalDefaultsTest {

    @Test
    void omittedPoolAndInflightUseDefaults() {
        GatewayConfig config = new GatewayConfig();
        assertEquals(GatewayDefaults.MAX_CONNECTIONS_PER_EVENT_LOOP,
                config.getMaxConnectionsPerEventLoopOrDefault());
        assertEquals(GatewayDefaults.MAX_PENDING_ACQUIRES, config.getMaxPendingAcquiresOrDefault());
        assertTrue(config.getMaxInflightOrDefault() >= 64);
        assertEquals(GatewayDefaults.INBOUND_IDLE_TIMEOUT_SECONDS,
                config.getInboundIdleTimeoutSecondsOrDefault());
        assertEquals(GatewayDefaults.OUTBOUND_IDLE_TIMEOUT_SECONDS,
                config.getOutboundIdleTimeoutSecondsOrDefault());
        assertEquals(GatewayDefaults.REQUEST_IDLE_TIMEOUT_SECONDS,
                config.getRequestIdleTimeoutSecondsOrDefault());
        assertDoesNotThrow(config::validate);
    }

    @Test
    void zeroTimeoutsMeanDefault() {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getProxy().setConnectTimeoutMillis(0);
        config.gatewayProperties().getProxy().setRequestTimeoutMillis(0);
        assertDoesNotThrow(config::validate);
        assertEquals(GatewayDefaults.CONNECT_TIMEOUT_MILLIS, config.getConnectTimeoutMillisOrDefault());
        assertEquals(GatewayDefaults.REQUEST_TIMEOUT_MILLIS, config.getRequestTimeoutMillisOrDefault());
    }

    @Test
    void explicitPoolWins() {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getProxy().setMaxConnectionsPerEventLoop(8);
        config.gatewayProperties().getProxy().setMaxPendingAcquires(16);
        config.gatewayProperties().getServer().setMaxInflight(32);
        config.gatewayProperties().getServer().setIdleTimeoutSeconds(90);
        config.gatewayProperties().getServer().setRequestIdleTimeoutSeconds(15);
        config.gatewayProperties().getProxy().setIdleTimeoutSeconds(45);
        assertEquals(8, config.getMaxConnectionsPerEventLoopOrDefault());
        assertEquals(16, config.getMaxPendingAcquiresOrDefault());
        assertEquals(32, config.getMaxInflightOrDefault());
        assertEquals(90, config.getInboundIdleTimeoutSecondsOrDefault());
        assertEquals(15, config.getRequestIdleTimeoutSecondsOrDefault());
        assertEquals(45, config.getOutboundIdleTimeoutSecondsOrDefault());
        assertDoesNotThrow(config::validate);
    }

    @Test
    void negativePoolFails() {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getProxy().setMaxConnectionsPerEventLoop(-1);
        IllegalStateException error = assertThrows(IllegalStateException.class, config::validate);
        assertTrue(error.getMessage().contains("maxConnectionsPerEventLoop"));
    }

    @Test
    void toGatewayOptionsAppliesPositiveYamlWithoutMutatingSystemProperties() {
        String connKey = GatewaySystemProperties.MAX_CONNECTIONS_PER_EVENT_LOOP;
        String old = System.getProperty(connKey);
        try {
            System.setProperty(connKey, "12");
            GatewayConfig empty = new GatewayConfig();
            assertEquals(12, empty.toGatewayOptions().maxConnectionsPerEventLoop(),
                    "YAML 未设置时应保留 -D 值");

            GatewayConfig filled = new GatewayConfig();
            filled.gatewayProperties().getProxy().setMaxConnectionsPerEventLoop(8);
            GatewayOptions options = filled.toGatewayOptions();
            assertEquals(8, options.maxConnectionsPerEventLoop(), "YAML 正数应覆盖 -D");
            assertEquals("12", System.getProperty(connKey), "不应污染全局系统属性");
        } finally {
            if (old == null) {
                System.clearProperty(connKey);
            } else {
                System.setProperty(connKey, old);
            }
        }
    }

    @Test
    void workerThreadsSupportsAutoSystemPropertyYamlOverrideAndRangeValidation() {
        String key = GatewaySystemProperties.WORKER_THREADS;
        String old = System.getProperty(key);
        try {
            System.clearProperty(key);
            GatewayConfig defaults = new GatewayConfig();
            assertEquals(0, defaults.getWorkerThreadsOrDefault());
            assertEquals(0, defaults.toGatewayOptions().workerThreads());
            assertDoesNotThrow(defaults::validate);

            System.setProperty(key, "12");
            assertEquals(12, defaults.getWorkerThreadsOrDefault());
            assertEquals(12, defaults.toGatewayOptions().workerThreads());

            GatewayConfig yamlOverride = new GatewayConfig();
            yamlOverride.gatewayProperties().getServer().setWorkerThreads(8);
            assertDoesNotThrow(yamlOverride::validate);
            assertEquals(8, yamlOverride.getWorkerThreadsOrDefault());
            assertEquals(8, yamlOverride.toGatewayOptions().workerThreads());
            assertEquals("12", System.getProperty(key), "不应污染全局系统属性");

            GatewayConfig maxValid = new GatewayConfig();
            maxValid.gatewayProperties().getServer().setWorkerThreads(256);
            assertDoesNotThrow(maxValid::validate);

            GatewayConfig negative = new GatewayConfig();
            negative.gatewayProperties().getServer().setWorkerThreads(-1);
            IllegalStateException negErr = assertThrows(IllegalStateException.class, negative::validate);
            assertTrue(negErr.getMessage().contains("workerThreads"));

            GatewayConfig tooLarge = new GatewayConfig();
            tooLarge.gatewayProperties().getServer().setWorkerThreads(257);
            IllegalStateException maxErr = assertThrows(IllegalStateException.class, tooLarge::validate);
            assertTrue(maxErr.getMessage().contains("workerThreads"));
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
    }

    @Test
    void reusePortAndTcpFastOpenSupportDefaultsSystemPropertyYamlOverrideAndValidation() {
        String reuseKey = GatewayOptions.REUSE_PORT_PROPERTY;
        String tfoKey = GatewayOptions.TCP_FAST_OPEN_PROPERTY;
        String oldReuse = System.getProperty(reuseKey);
        String oldTfo = System.getProperty(tfoKey);
        try {
            System.clearProperty(reuseKey);
            System.clearProperty(tfoKey);

            GatewayConfig defaults = new GatewayConfig();
            assertEquals(false, defaults.isReusePortOrDefault());
            assertEquals(0, defaults.getTcpFastOpenOrDefault());
            assertEquals(false, defaults.toGatewayOptions().reusePort());
            assertEquals(0, defaults.toGatewayOptions().tcpFastOpen());
            assertDoesNotThrow(defaults::validate);

            System.setProperty(reuseKey, "true");
            System.setProperty(tfoKey, "256");
            assertTrue(defaults.isReusePortOrDefault());
            assertEquals(256, defaults.getTcpFastOpenOrDefault());
            assertTrue(defaults.toGatewayOptions().reusePort());
            assertEquals(256, defaults.toGatewayOptions().tcpFastOpen());

            GatewayConfig yamlOverride = new GatewayConfig();
            yamlOverride.gatewayProperties().getServer().setReusePort(false);
            yamlOverride.gatewayProperties().getServer().setTcpFastOpen(1024);
            assertDoesNotThrow(yamlOverride::validate);
            assertEquals(false, yamlOverride.isReusePortOrDefault());
            assertEquals(false, yamlOverride.toGatewayOptions().reusePort());
            assertEquals(1024, yamlOverride.getTcpFastOpenOrDefault());
            assertEquals(1024, yamlOverride.toGatewayOptions().tcpFastOpen());
            assertEquals("true", System.getProperty(reuseKey), "不应污染全局系统属性");
            assertEquals("256", System.getProperty(tfoKey), "不应污染全局系统属性");

            GatewayConfig negativeTfo = new GatewayConfig();
            negativeTfo.gatewayProperties().getServer().setTcpFastOpen(-1);
            IllegalStateException negErr = assertThrows(IllegalStateException.class, negativeTfo::validate);
            assertTrue(negErr.getMessage().contains("tcpFastOpen"));

            GatewayConfig tooLargeTfo = new GatewayConfig();
            tooLargeTfo.gatewayProperties().getServer().setTcpFastOpen(65_536);
            IllegalStateException maxErr = assertThrows(IllegalStateException.class, tooLargeTfo::validate);
            assertTrue(maxErr.getMessage().contains("tcpFastOpen"));
        } finally {
            if (oldReuse == null) {
                System.clearProperty(reuseKey);
            } else {
                System.setProperty(reuseKey, oldReuse);
            }
            if (oldTfo == null) {
                System.clearProperty(tfoKey);
            } else {
                System.setProperty(tfoKey, oldTfo);
            }
        }
    }
}
