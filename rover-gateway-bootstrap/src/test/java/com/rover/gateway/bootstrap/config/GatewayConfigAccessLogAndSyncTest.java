package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.sync.ConfigSyncSettings;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 验证 YAML 与 {@code -D} 系统属性对 {@code rover.gateway.accessLog.*} 与 {@code rover.gateway.sync.*} 的绑定、覆盖与校验。 */
class GatewayConfigAccessLogAndSyncTest {

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    @Test
    void defaultsDisableGlobalAccessLogAndConfigSync() {
        GatewayConfig config = new GatewayConfig();
        assertDoesNotThrow(config::validate);

        GatewayOptions options = config.toGatewayOptions();
        assertFalse(options.accessLogSettings().isEnabled());
        assertEquals("stdout", options.accessLogSettings().sink());
        assertFalse(options.syncSettings().isEnabled());
        assertEquals(ConfigSyncSettings.Mode.NONE, options.syncSettings().resolvedMode());
    }

    @Test
    void yamlBindsMapsAndSupportsSystemPropertyOverride() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    accessLog:
                      enabled: true
                      sink: file
                      filePath: /var/log/rover/access.jsonl
                      maxFileSizeMb: 64
                      maxBackups: 4
                      alwaysLogErrors: true
                      slowThresholdMs: 500
                      sampleRate: 0.5
                      maxQueueSize: 8192
                      batchSize: 128
                      flushIntervalMs: 100
                      includeHeaders:
                        - X-Tenant
                        - Authorization
                      redactHeaders:
                        - X-Custom-Secret
                    sync:
                      enabled: true
                      type: redis
                      nodeId: gw-yaml-1
                      channel: rover:prod:sync
                      redisHost: 10.20.0.1
                      redisPort: 6380
                      redisPassword: yaml-password
                      redisDatabase: 2
                      pollIntervalMs: 1500
                """;
        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        assertDoesNotThrow(config::validate);

        GatewayOptions options = config.toGatewayOptions();
        GlobalAccessLogSettings logCfg = options.accessLogSettings();
        assertTrue(logCfg.isEnabled());
        assertEquals("file", logCfg.sink());
        assertEquals("/var/log/rover/access.jsonl", logCfg.filePath());
        assertEquals(64, logCfg.maxFileSizeMb());
        assertEquals(4, logCfg.maxBackups());
        assertEquals(500L, logCfg.slowThresholdMs());
        assertEquals(0.5d, logCfg.sampleRate());
        assertEquals(8192, logCfg.maxQueueSize());
        assertEquals(128, logCfg.batchSize());
        assertEquals(100, logCfg.flushIntervalMs());
        assertEquals(List.of("X-Tenant", "Authorization"), logCfg.includeHeaders());
        assertEquals(List.of("X-Custom-Secret"), logCfg.redactHeaders());
        assertEquals(AccessLogSettings.SinkType.FILE, logCfg.toCoreSettings().sinkType());

        GlobalSyncSettings syncCfg = options.syncSettings();
        assertTrue(syncCfg.isEnabled());
        assertEquals(ConfigSyncSettings.Mode.REDIS, syncCfg.resolvedMode());
        assertEquals("gw-yaml-1", syncCfg.nodeId());
        assertEquals("rover:prod:sync", syncCfg.channel());
        assertEquals("10.20.0.1", syncCfg.redisHost());
        assertEquals(6380, syncCfg.redisPort());
        assertEquals("yaml-password", syncCfg.redisPassword());
        assertEquals(2, syncCfg.redisDatabase());

        // -D 系统属性覆盖 YAML 指定字段，未覆盖字段保持 YAML 值
        Map<String, String> sysOverrides = new LinkedHashMap<>();
        sysOverrides.put(GlobalSyncSettings.PROP_NODE_ID, "gw-cli-override-2");
        sysOverrides.put(GlobalSyncSettings.PROP_REDIS_PORT, "16379");
        sysOverrides.put(GlobalAccessLogSettings.PROP_SAMPLE_RATE, "1.0");
        Map<String, String> backup = new LinkedHashMap<>();
        sysOverrides.forEach((k, v) -> {
            backup.put(k, System.getProperty(k));
            System.setProperty(k, v);
        });
        try {
            GatewayOptions overridden = config.toGatewayOptions();
            assertEquals("gw-cli-override-2", overridden.syncSettings().nodeId());
            assertEquals(16379, overridden.syncSettings().redisPort());
            assertEquals("10.20.0.1", overridden.syncSettings().redisHost());
            assertEquals(1.0d, overridden.accessLogSettings().sampleRate());
            assertEquals("/var/log/rover/access.jsonl", overridden.accessLogSettings().filePath());
        } finally {
            backup.forEach((k, v) -> {
                if (v == null) {
                    System.clearProperty(k);
                } else {
                    System.setProperty(k, v);
                }
            });
        }
    }

    @Test
    void validatesPostgresSyncWithExplicitPgUrlOrStorageFallbackAndRejectsInvalidConfigs() throws Exception {
        String pgYaml = """
                rover:
                  gateway:
                    sync:
                      enabled: true
                      type: postgresql
                      nodeId: gw-pg-1
                      channel: rover_config_sync
                      pgUrl: jdbc:postgresql://127.0.0.1:5432/rover
                      pgUsername: rover
                      pgPassword: secret
                      pollIntervalMs: 300
                """;
        GatewayConfig pgConfig = YAML_MAPPER.readValue(pgYaml, GatewayConfig.class);
        assertDoesNotThrow(pgConfig::validate);
        assertEquals(ConfigSyncSettings.Mode.POSTGRES, pgConfig.toSyncSettings().resolvedMode());

        // 非法 accessLog 配置拦截
        GatewayConfig badFileLog = new GatewayConfig();
        badFileLog.gatewayProperties().getAccessLog().setEnabled(true);
        badFileLog.gatewayProperties().getAccessLog().setSink("file");
        assertThrows(IllegalArgumentException.class, badFileLog::validate);

        GatewayConfig badHttpLog = new GatewayConfig();
        badHttpLog.gatewayProperties().getAccessLog().setEnabled(true);
        badHttpLog.gatewayProperties().getAccessLog().setSink("http");
        badHttpLog.gatewayProperties().getAccessLog().setHttpEndpoint("ftp://invalid");
        assertThrows(IllegalArgumentException.class, badHttpLog::validate);

        GatewayConfig badSample = new GatewayConfig();
        badSample.gatewayProperties().getAccessLog().setSampleRate(1.5d);
        assertThrows(IllegalArgumentException.class, badSample::validate);

        // 非法 sync 配置拦截
        GatewayConfig syncMissingType = new GatewayConfig();
        syncMissingType.gatewayProperties().getSync().setEnabled(true);
        assertThrows(IllegalArgumentException.class, syncMissingType::validate);

        GatewayConfig syncBadType = new GatewayConfig();
        syncBadType.gatewayProperties().getSync().setType("kafka");
        assertThrows(IllegalArgumentException.class, syncBadType::validate);

        GatewayConfig pgMissingUrl = new GatewayConfig();
        pgMissingUrl.gatewayProperties().getSync().setEnabled(true);
        pgMissingUrl.gatewayProperties().getSync().setType("postgresql");
        assertThrows(IllegalArgumentException.class, pgMissingUrl::validate);

        GatewayConfig pgBadChannel = new GatewayConfig();
        pgBadChannel.gatewayProperties().getSync().setEnabled(true);
        pgBadChannel.gatewayProperties().getSync().setType("postgresql");
        pgBadChannel.gatewayProperties().getSync().setPgUrl("jdbc:postgresql://127.0.0.1:5432/rover");
        pgBadChannel.gatewayProperties().getSync().setChannel("bad; DROP TABLE x");
        assertThrows(IllegalArgumentException.class, pgBadChannel::validate);

        GatewayConfig badRedisPort = new GatewayConfig();
        badRedisPort.gatewayProperties().getSync().setRedisPort(70_000);
        assertThrows(IllegalArgumentException.class, badRedisPort::validate);
    }
}
