package com.rover.gateway.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.db.DatabaseConfig;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.sync.ConfigSyncSettings;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    @Test
    void globalAccessLogAndSyncSettingsReadSystemPropertiesAndConvertCleanly() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put(GlobalAccessLogSettings.PROP_ENABLED, "true");
        overrides.put(GlobalAccessLogSettings.PROP_SINK, "file");
        overrides.put(GlobalAccessLogSettings.PROP_FILE_PATH, "/tmp/rover-access.jsonl");
        overrides.put(GlobalAccessLogSettings.PROP_MAX_FILE_SIZE_MB, "50");
        overrides.put(GlobalAccessLogSettings.PROP_MAX_BACKUPS, "3");
        overrides.put(GlobalAccessLogSettings.PROP_ALWAYS_LOG_ERRORS, "true");
        overrides.put(GlobalAccessLogSettings.PROP_SLOW_THRESHOLD_MS, "250");
        overrides.put(GlobalAccessLogSettings.PROP_SAMPLE_RATE, "0.25");
        overrides.put(GlobalAccessLogSettings.PROP_MAX_QUEUE_SIZE, "4096");
        overrides.put(GlobalAccessLogSettings.PROP_BATCH_SIZE, "64");
        overrides.put(GlobalAccessLogSettings.PROP_FLUSH_INTERVAL_MS, "150");
        overrides.put(GlobalAccessLogSettings.PROP_INCLUDE_HEADERS, "X-Tenant, Authorization");
        overrides.put(GlobalAccessLogSettings.PROP_REDACT_HEADERS, "X-Secret");
        overrides.put(GlobalSyncSettings.PROP_ENABLED, "true");
        overrides.put(GlobalSyncSettings.PROP_TYPE, "redis");
        overrides.put(GlobalSyncSettings.PROP_NODE_ID, "gw-sys-1");
        overrides.put(GlobalSyncSettings.PROP_CHANNEL, "rover:sys:sync");
        overrides.put(GlobalSyncSettings.PROP_REDIS_HOST, "10.1.2.3");
        overrides.put(GlobalSyncSettings.PROP_REDIS_PORT, "6388");
        overrides.put(GlobalSyncSettings.PROP_REDIS_PASSWORD, "r-pass");
        overrides.put(GlobalSyncSettings.PROP_REDIS_DATABASE, "4");
        overrides.put(GlobalSyncSettings.PROP_POLL_INTERVAL_MS, "750");

        Map<String, String> backup = new LinkedHashMap<>();
        overrides.forEach((k, v) -> {
            backup.put(k, System.getProperty(k));
            System.setProperty(k, v);
        });
        try {
            GatewayOptions fromSys = GatewayOptions.fromSystemProperties();
            GlobalAccessLogSettings logCfg = fromSys.accessLogSettings();
            assertTrue(logCfg.isEnabled());
            AccessLogSettings coreLog = logCfg.toCoreSettings();
            assertEquals(AccessLogSettings.SinkType.FILE, coreLog.sinkType());
            assertEquals("/tmp/rover-access.jsonl", coreLog.filePath());
            assertEquals(50, coreLog.maxFileSizeMb());
            assertEquals(3, coreLog.maxBackups());
            assertEquals(250L, coreLog.slowThresholdMs());
            assertEquals(0.25d, coreLog.sampleRate());
            assertEquals(4096, coreLog.maxQueueSize());
            assertEquals(64, coreLog.batchSize());
            assertEquals(150, coreLog.flushIntervalMs());
            assertEquals(List.of("X-Tenant", "Authorization"), coreLog.includeHeaders());
            assertTrue(coreLog.shouldRedactHeader("X-Secret"));
            assertTrue(coreLog.shouldRedactHeader("Authorization"));

            GlobalSyncSettings syncCfg = fromSys.syncSettings();
            assertTrue(syncCfg.isEnabled());
            assertEquals(ConfigSyncSettings.Mode.REDIS, syncCfg.resolvedMode());
            assertEquals("gw-sys-1", syncCfg.toCoreSettings().nodeId());
            assertEquals("rover:sys:sync", syncCfg.toCoreSettings().channel());
            assertEquals("10.1.2.3", syncCfg.toRedisClientOptions().host());
            assertEquals(6388, syncCfg.toRedisClientOptions().port());
            assertEquals("r-pass", syncCfg.toRedisClientOptions().password());
            assertEquals(4, syncCfg.toRedisClientOptions().database());
        } finally {
            backup.forEach(GatewayOptionsTest::restoreProp);
        }

        GlobalSyncSettings pgFallback = new GlobalSyncSettings(
                true, "postgresql", "pg-1", "rover_sync", "127.0.0.1", 6379, null, 0,
                null, "", "", 200L);
        DatabaseConfig storagePg = DatabaseConfig.postgresql("jdbc:postgresql://127.0.0.1:5432/rover", "u", "p");
        assertEquals(storagePg, pgFallback.resolvePostgresConfig(storagePg));
        assertThrows(IllegalArgumentException.class, () -> pgFallback.resolvePostgresConfig(null));
    }

    private static void restoreProp(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
