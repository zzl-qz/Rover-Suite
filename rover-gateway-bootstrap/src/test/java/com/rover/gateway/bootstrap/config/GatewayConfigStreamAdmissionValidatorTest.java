package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 长连接准入配置：负数、非法可信代理要在启动时报错，合法值应合并进强类型 GatewayOptions 而不污染系统属性。 */
class GatewayConfigStreamAdmissionValidatorTest {

    @AfterEach
    void clear() {
        System.clearProperty(GatewaySystemProperties.MAX_STREAMS_PER_IP);
        System.clearProperty(GatewaySystemProperties.STREAM_CONNECT_RATE_PER_SECOND);
        System.clearProperty(GatewaySystemProperties.STREAM_CONNECT_BURST);
        System.clearProperty(GatewaySystemProperties.STREAM_RETRY_AFTER_SECONDS);
        System.clearProperty(GatewaySystemProperties.TRUSTED_PROXIES);
    }

    @Test
    void validTrustedProxiesAndLimitsPass() {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getServer().setTrustedProxies(List.of("10.0.0.0/8", "192.168.1.5", "fd00::/8"));
        config.gatewayProperties().getServer().setMaxStreamsPerIp(100);
        config.gatewayProperties().getServer().setStreamConnectRatePerSecond(500);
        assertDoesNotThrow(config::validate);
    }

    @Test
    void invalidTrustedProxyOrNegativeValuesFail() {
        assertThrows(IllegalArgumentException.class, () -> {
            GatewayConfig config = new GatewayConfig();
            config.gatewayProperties().getServer().setTrustedProxies(List.of("10.0.0.0/40"));
            config.validate();
        });
        assertThrows(IllegalArgumentException.class, () -> {
            GatewayConfig config = new GatewayConfig();
            config.gatewayProperties().getServer().setTrustedProxies(List.of("lb.internal"));
            config.validate();
        });
        // 负数沿用本校验器的既有约定：IllegalStateException
        assertThrows(IllegalStateException.class, () -> {
            GatewayConfig config = new GatewayConfig();
            config.gatewayProperties().getServer().setMaxStreamsPerIp(-1);
            config.validate();
        });
        assertThrows(IllegalStateException.class, () -> {
            GatewayConfig config = new GatewayConfig();
            config.gatewayProperties().getProxy().setStreamRetryAfterSeconds(-5);
            config.validate();
        });
    }

    @Test
    void valuesAreMappedIntoGatewayOptionsWithoutMutatingSystemProperties() {
        GatewayConfig config = new GatewayConfig();
        config.gatewayProperties().getServer().setMaxStreamsPerIp(64);
        config.gatewayProperties().getServer().setStreamConnectRatePerSecond(300);
        config.gatewayProperties().getServer().setStreamConnectBurst(600);
        config.gatewayProperties().getServer().setTrustedProxies(List.of("10.0.0.0/8", "172.16.0.0/12"));
        config.gatewayProperties().getProxy().setStreamRetryAfterSeconds(8);
        GatewayOptions options = config.toGatewayOptions();

        assertEquals(64, options.maxStreamsPerIp());
        assertEquals(300, options.streamConnectRatePerSecond());
        assertEquals(600, options.streamConnectBurst());
        assertEquals(8, options.streamRetryAfterSeconds());
        assertEquals(List.of("10.0.0.0/8", "172.16.0.0/12"), options.trustedProxies());
        assertTrue(System.getProperty(GatewaySystemProperties.MAX_STREAMS_PER_IP) == null,
                "toGatewayOptions 不应回写全局 System.properties");
    }

    @Test
    void unsetValuesPreserveSystemPropertyOverrides() {
        System.setProperty(GatewaySystemProperties.MAX_STREAMS_PER_IP, "7");
        GatewayOptions options = new GatewayConfig().toGatewayOptions();
        assertEquals(7, options.maxStreamsPerIp(), "YAML 没写时沿用 -D 覆盖");
        assertTrue(options.trustedProxies().isEmpty());
    }
}
