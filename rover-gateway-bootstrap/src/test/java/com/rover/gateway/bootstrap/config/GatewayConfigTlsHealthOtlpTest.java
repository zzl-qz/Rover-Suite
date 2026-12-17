package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.tls.TlsSettings;
import com.rover.gateway.core.trace.OtlpSettings;
import io.netty.handler.ssl.ClientAuth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 验证 YAML 中 tls / healthCheck / otlp 配置块的解析、默认值、映射与非法值拦截。 */
class GatewayConfigTlsHealthOtlpTest {

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    @Test
    void defaultsDisableTlsHealthCheckAndOtlp() {
        GatewayConfig config = new GatewayConfig();
        assertDoesNotThrow(config::validate);

        TlsSettings tls = config.toTlsSettings();
        assertFalse(tls.enabled());
        assertTrue(tls.http2Enabled());
        assertEquals(ClientAuth.NONE, tls.clientAuth());
        assertFalse(tls.forwardClientCertHeaders());
        assertFalse(tls.hasOutboundClientCert());

        HealthCheckSettings hc = config.toHealthCheckSettings();
        assertFalse(hc.enabled());
        assertEquals(HealthCheckSettings.Type.TCP, hc.type());

        OtlpSettings otlp = config.toOtlpSettings();
        assertFalse(otlp.enabled());
        assertEquals(OtlpSettings.DEFAULT_ENDPOINT, otlp.endpoint());
    }

    @Test
    void yamlBindsValidatesAndMapsTlsHealthCheckAndOtlp() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    tls:
                      enabled: true
                      certPath: /etc/rover/default.crt
                      keyPath: /etc/rover/default.key
                      http2Enabled: true
                      protocols:
                        - TLSv1.3
                      sniCerts:
                        API.Example.COM:
                          certPath: /etc/rover/api.crt
                          keyPath: /etc/rover/api.key
                      outboundTrustCertPath: /etc/rover/ca.crt
                    healthCheck:
                      enabled: true
                      type: http
                      httpPath: /internal/health
                      intervalMillis: 2000
                      timeoutMillis: 800
                      unhealthyThreshold: 2
                      healthyThreshold: 3
                      expectedStatuses:
                        - 200
                        - 204
                    otlp:
                      enabled: true
                      endpoint: http://127.0.0.1:4318/v1/traces
                      serviceName: rover-edge
                      headers:
                        X-Tenant: prod
                      batchSize: 64
                      flushIntervalMillis: 1500
                      queueCapacity: 1024
                      timeoutMillis: 2500
                """;

        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        assertDoesNotThrow(config::validate);

        TlsSettings tls = config.toTlsSettings();
        assertTrue(tls.enabled());
        assertEquals("/etc/rover/default.crt", tls.certPath());
        assertEquals("/etc/rover/default.key", tls.keyPath());
        assertEquals(List.of("TLSv1.3"), tls.protocols());
        assertEquals("/etc/rover/api.crt", tls.sniCerts().get("api.example.com").certPath());
        assertEquals("/etc/rover/ca.crt", tls.outboundTrustCertPath());

        HealthCheckSettings hc = config.toHealthCheckSettings();
        assertTrue(hc.enabled());
        assertEquals(HealthCheckSettings.Type.HTTP, hc.type());
        assertEquals("/internal/health", hc.httpPath());
        assertEquals(2_000L, hc.intervalMillis());
        assertEquals(800, hc.timeoutMillis());
        assertEquals(2, hc.unhealthyThreshold());
        assertEquals(3, hc.healthyThreshold());
        assertEquals(Set.of(200, 204), hc.expectedStatuses());

        OtlpSettings otlp = config.toOtlpSettings();
        assertTrue(otlp.enabled());
        assertEquals("http://127.0.0.1:4318/v1/traces", otlp.endpoint());
        assertEquals("rover-edge", otlp.serviceName());
        assertEquals(Map.of("X-Tenant", "prod"), otlp.headers());
        assertEquals(64, otlp.batchSize());
        assertEquals(1_500L, otlp.flushIntervalMillis());
        assertEquals(1_024, otlp.queueCapacity());
        assertEquals(2_500L, otlp.timeoutMillis());
    }

    @Test
    void validatorRejectsInvalidTlsHealthCheckAndOtlpConfigs() {
        GatewayConfig badTls = new GatewayConfig();
        badTls.gatewayProperties().getTls().setEnabled(true);
        assertThrows(IllegalArgumentException.class, badTls::validate);

        GatewayConfig badHealthType = new GatewayConfig();
        badHealthType.gatewayProperties().getHealthCheck().setType("grpc");
        assertThrows(IllegalArgumentException.class, badHealthType::validate);

        GatewayConfig badHealthStatus = new GatewayConfig();
        badHealthStatus.gatewayProperties().getHealthCheck().setExpectedStatuses(List.of(999));
        assertThrows(IllegalArgumentException.class, badHealthStatus::validate);

        GatewayConfig badOtlpEndpoint = new GatewayConfig();
        badOtlpEndpoint.gatewayProperties().getOtlp().setEnabled(true);
        badOtlpEndpoint.gatewayProperties().getOtlp().setEndpoint("ftp://collector:4318/v1/traces");
        assertThrows(IllegalArgumentException.class, badOtlpEndpoint::validate);

        GatewayConfig badOtlpBatch = new GatewayConfig();
        badOtlpBatch.gatewayProperties().getOtlp().setBatchSize(-1);
        assertThrows(IllegalArgumentException.class, badOtlpBatch::validate);

        GatewayConfig badClientAuth = new GatewayConfig();
        badClientAuth.gatewayProperties().getTls().setClientAuth("STRICT");
        assertThrows(IllegalArgumentException.class, badClientAuth::validate);

        GatewayConfig halfOutboundCert = new GatewayConfig();
        halfOutboundCert.gatewayProperties().getTls().setOutboundCertPath("/etc/rover/client.crt");
        assertThrows(IllegalArgumentException.class, halfOutboundCert::validate);

        GatewayConfig halfOutboundKey = new GatewayConfig();
        halfOutboundKey.gatewayProperties().getTls().setOutboundKeyPath("/etc/rover/client.key");
        assertThrows(IllegalArgumentException.class, halfOutboundKey::validate);
    }

    @Test
    void yamlBindsAndValidatesInboundAndOutboundMtlsSettings() throws Exception {
        String yaml = """
                rover:
                  gateway:
                    tls:
                      enabled: true
                      certPath: /etc/rover/server.crt
                      keyPath: /etc/rover/server.key
                      clientAuth: ReQuIrE
                      trustCertPath: /etc/rover/client-ca.crt
                      outboundTrustCertPath: /etc/rover/upstream-ca.crt
                      outboundCertPath: /etc/rover/gw-client.crt
                      outboundKeyPath: /etc/rover/gw-client.key
                      outboundKeyPassword: secret
                """;
        GatewayConfig config = YAML_MAPPER.readValue(yaml, GatewayConfig.class);
        assertDoesNotThrow(config::validate);

        TlsSettings tls = config.toTlsSettings();
        assertEquals(ClientAuth.REQUIRE, tls.clientAuth());
        assertEquals("/etc/rover/client-ca.crt", tls.trustCertPath());
        assertTrue(tls.forwardClientCertHeaders());
        assertTrue(tls.hasOutboundClientCert());
        assertEquals("/etc/rover/gw-client.crt", tls.outboundCertPath());
        assertEquals("/etc/rover/gw-client.key", tls.outboundKeyPath());
        assertEquals("secret", tls.outboundKeyPassword());

        String disableForwardYaml = """
                rover:
                  gateway:
                    tls:
                      enabled: true
                      certPath: /etc/rover/server.crt
                      keyPath: /etc/rover/server.key
                      clientAuth: optional
                      forwardClientCertHeaders: false
                """;
        GatewayConfig optConfig = YAML_MAPPER.readValue(disableForwardYaml, GatewayConfig.class);
        assertDoesNotThrow(optConfig::validate);
        TlsSettings optTls = optConfig.toTlsSettings();
        assertEquals(ClientAuth.OPTIONAL, optTls.clientAuth());
        assertFalse(optTls.forwardClientCertHeaders());
    }
}
