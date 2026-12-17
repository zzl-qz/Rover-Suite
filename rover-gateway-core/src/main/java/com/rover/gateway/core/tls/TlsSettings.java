package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import com.rover.gateway.core.config.GatewaySystemProperties;
import io.netty.handler.ssl.ClientAuth;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Gateway 入站 TLS/SNI/HTTP2/mTLS 与出站 HTTPS/WSS/mTLS 不可变配置。
 */
public record TlsSettings(
        boolean enabled,
        String certPath,
        String keyPath,
        String keyPassword,
        boolean http2Enabled,
        Map<String, CertPair> sniCerts,
        List<String> protocols,
        boolean outboundInsecureSkipVerify,
        String outboundTrustCertPath,
        ClientAuth clientAuth,
        String trustCertPath,
        boolean forwardClientCertHeaders,
        String outboundCertPath,
        String outboundKeyPath,
        String outboundKeyPassword) {

    /** 默认启用的安全 TLS 协议版本（TLS 1.3 优先，兼容 TLS 1.2）。 */
    public static final List<String> DEFAULT_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");

    /** 兼容旧 9 参构造器（关闭入站 mTLS 与出站客户端证书）。 */
    public TlsSettings(
            boolean enabled,
            String certPath,
            String keyPath,
            String keyPassword,
            boolean http2Enabled,
            Map<String, CertPair> sniCerts,
            List<String> protocols,
            boolean outboundInsecureSkipVerify,
            String outboundTrustCertPath) {
        this(enabled, certPath, keyPath, keyPassword, http2Enabled, sniCerts, protocols,
                outboundInsecureSkipVerify, outboundTrustCertPath,
                ClientAuth.NONE, null, false, null, null, null);
    }

    public TlsSettings {
        certPath = trimToNull(certPath);
        keyPath = trimToNull(keyPath);
        keyPassword = emptyToNull(keyPassword);
        sniCerts = copySniCerts(sniCerts);
        protocols = copyProtocols(protocols);
        outboundTrustCertPath = trimToNull(outboundTrustCertPath);
        clientAuth = clientAuth == null ? ClientAuth.NONE : clientAuth;
        trustCertPath = trimToNull(trustCertPath);
        outboundCertPath = trimToNull(outboundCertPath);
        outboundKeyPath = trimToNull(outboundKeyPath);
        outboundKeyPassword = emptyToNull(outboundKeyPassword);
    }

    /** 大小写不敏感解析入站 mTLS 认证模式：NONE（默认）/ OPTIONAL / REQUIRE。 */
    public static ClientAuth parseClientAuth(String raw) {
        if (raw == null || raw.isBlank()) {
            return ClientAuth.NONE;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "NONE" -> ClientAuth.NONE;
            case "OPTIONAL" -> ClientAuth.OPTIONAL;
            case "REQUIRE" -> ClientAuth.REQUIRE;
            default -> throw new IllegalArgumentException(
                    "tls.clientAuth 仅支持 NONE/OPTIONAL/REQUIRE: " + raw);
        };
    }

    /** 是否配置了成对的出站 mTLS 客户端证书与私钥。 */
    public boolean hasOutboundClientCert() {
        return outboundCertPath != null && outboundKeyPath != null;
    }

    /** 默认关闭入站 TLS、启用标准系统 CA 校验出站的配置。 */
    public static TlsSettings disabled() {
        return builder().build();
    }

    /** 仅从 JVM 系统属性解析出站 TLS 配置（用于独立构造出站客户端时）。 */
    public static TlsSettings outboundFromSystemProperties() {
        boolean skipVerify = Boolean.parseBoolean(
                System.getProperty(GatewaySystemProperties.TLS_OUTBOUND_INSECURE_SKIP_VERIFY, "false"));
        String trustCert = System.getProperty(GatewaySystemProperties.TLS_OUTBOUND_TRUST_CERT_PATH);
        return builder()
                .enabled(false)
                .outboundInsecureSkipVerify(skipVerify)
                .outboundTrustCertPath(trustCert)
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /** 校验入站 TLS 配置完整性（启用时必须提供默认证书与私钥路径，并校验出站 mTLS 证书成对配置）。 */
    public void validateForInbound() {
        Checks.isTrue(enabled, () -> new IllegalArgumentException("TLS 未启用"));
        Checks.isNotBlank(certPath, () -> new IllegalArgumentException("TLS 默认证书路径 certPath 不能为空"));
        Checks.isNotBlank(keyPath, () -> new IllegalArgumentException("TLS 默认私钥路径 keyPath 不能为空"));
        for (Map.Entry<String, CertPair> entry : sniCerts.entrySet()) {
            String host = entry.getKey();
            CertPair pair = entry.getValue();
            Checks.isNotBlank(host, () -> new IllegalArgumentException("SNI 域名不能为空"));
            Checks.isNotNull(pair, () -> new IllegalArgumentException("SNI 证书对不能为空: " + host));
            pair.validate(host);
        }
        validateForOutbound();
    }

    /** 校验出站 mTLS 客户端证书配置：outboundCertPath 与 outboundKeyPath 必须成对出现或同时为空。 */
    public void validateForOutbound() {
        boolean hasCert = outboundCertPath != null;
        boolean hasKey = outboundKeyPath != null;
        Checks.isTrue(hasCert == hasKey,
                () -> new IllegalArgumentException(
                        "出站 mTLS 必须成对配置 outboundCertPath 与 outboundKeyPath"));
    }

    /** 单个域名的 PEM 证书链与私钥路径对。 */
    public record CertPair(String certPath, String keyPath, String keyPassword) {

        public CertPair(String certPath, String keyPath) {
            this(certPath, keyPath, null);
        }

        public CertPair {
            certPath = trimToNull(certPath);
            keyPath = trimToNull(keyPath);
            keyPassword = keyPassword != null && keyPassword.isEmpty() ? null : keyPassword;
        }

        public static CertPair of(Path certPath, Path keyPath) {
            return of(certPath, keyPath, null);
        }

        public static CertPair of(Path certPath, Path keyPath, String keyPassword) {
            Checks.isNotNull(certPath, () -> new IllegalArgumentException("证书路径不能为空"));
            Checks.isNotNull(keyPath, () -> new IllegalArgumentException("私钥路径不能为空"));
            return new CertPair(certPath.toString(), keyPath.toString(), keyPassword);
        }

        void validate(String host) {
            Checks.isNotBlank(certPath, () -> new IllegalArgumentException("SNI 证书路径不能为空: " + host));
            Checks.isNotBlank(keyPath, () -> new IllegalArgumentException("SNI 私钥路径不能为空: " + host));
        }
    }

    private static Map<String, CertPair> copySniCerts(Map<String, CertPair> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, CertPair> normalized = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, CertPair> entry : source.entrySet()) {
            String rawHost = entry.getKey();
            Checks.isNotBlank(rawHost, () -> new IllegalArgumentException("SNI 域名不能为空"));
            CertPair pair = Checks.isNotNull(
                    entry.getValue(),
                    () -> new IllegalArgumentException("SNI 证书对不能为空: " + rawHost));
            String host = rawHost.trim().toLowerCase(Locale.ROOT);
            normalized.put(host, pair);
        }
        return Collections.unmodifiableMap(normalized);
    }

    private static List<String> copyProtocols(List<String> source) {
        if (source == null || source.isEmpty()) {
            return DEFAULT_PROTOCOLS;
        }
        List<String> cleaned = source.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(String::trim)
                .toList();
        return cleaned.isEmpty() ? DEFAULT_PROTOCOLS : List.copyOf(cleaned);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String emptyToNull(String value) {
        return value != null && value.isEmpty() ? null : value;
    }

    public static final class Builder {
        private boolean enabled;
        private String certPath;
        private String keyPath;
        private String keyPassword;
        private boolean http2Enabled = true;
        private Map<String, CertPair> sniCerts = new LinkedHashMap<>();
        private List<String> protocols = DEFAULT_PROTOCOLS;
        private boolean outboundInsecureSkipVerify;
        private String outboundTrustCertPath;
        private ClientAuth clientAuth = ClientAuth.NONE;
        private String trustCertPath;
        private Boolean forwardClientCertHeaders;
        private String outboundCertPath;
        private String outboundKeyPath;
        private String outboundKeyPassword;

        private Builder() {
        }

        private Builder(TlsSettings source) {
            this.enabled = source.enabled;
            this.certPath = source.certPath;
            this.keyPath = source.keyPath;
            this.keyPassword = source.keyPassword;
            this.http2Enabled = source.http2Enabled;
            this.sniCerts = new LinkedHashMap<>(source.sniCerts);
            this.protocols = source.protocols;
            this.outboundInsecureSkipVerify = source.outboundInsecureSkipVerify;
            this.outboundTrustCertPath = source.outboundTrustCertPath;
            this.clientAuth = source.clientAuth;
            this.trustCertPath = source.trustCertPath;
            this.forwardClientCertHeaders = source.clientAuth == ClientAuth.NONE && !source.forwardClientCertHeaders
                    ? null
                    : source.forwardClientCertHeaders;
            this.outboundCertPath = source.outboundCertPath;
            this.outboundKeyPath = source.outboundKeyPath;
            this.outboundKeyPassword = source.outboundKeyPassword;
        }

        public Builder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        public Builder certPath(String value) {
            this.certPath = value;
            return this;
        }

        public Builder certPath(Path value) {
            this.certPath = value == null ? null : value.toString();
            return this;
        }

        public Builder keyPath(String value) {
            this.keyPath = value;
            return this;
        }

        public Builder keyPath(Path value) {
            this.keyPath = value == null ? null : value.toString();
            return this;
        }

        public Builder keyPassword(String value) {
            this.keyPassword = value;
            return this;
        }

        public Builder http2Enabled(boolean value) {
            this.http2Enabled = value;
            return this;
        }

        public Builder sniCerts(Map<String, CertPair> value) {
            this.sniCerts = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
            return this;
        }

        public Builder addSniCert(String hostname, CertPair certPair) {
            Checks.isNotBlank(hostname, () -> new IllegalArgumentException("SNI 域名不能为空"));
            Checks.isNotNull(certPair, () -> new IllegalArgumentException("SNI 证书对不能为空: " + hostname));
            this.sniCerts.put(hostname.trim().toLowerCase(Locale.ROOT), certPair);
            return this;
        }

        public Builder addSniCert(String hostname, Path certPath, Path keyPath) {
            return addSniCert(hostname, CertPair.of(certPath, keyPath));
        }

        public Builder protocols(List<String> value) {
            this.protocols = value;
            return this;
        }

        public Builder outboundInsecureSkipVerify(boolean value) {
            this.outboundInsecureSkipVerify = value;
            return this;
        }

        public Builder outboundTrustCertPath(String value) {
            this.outboundTrustCertPath = value;
            return this;
        }

        public Builder outboundTrustCertPath(Path value) {
            this.outboundTrustCertPath = value == null ? null : value.toString();
            return this;
        }

        public Builder clientAuth(ClientAuth value) {
            this.clientAuth = value == null ? ClientAuth.NONE : value;
            return this;
        }

        public Builder clientAuth(String value) {
            this.clientAuth = parseClientAuth(value);
            return this;
        }

        public Builder trustCertPath(String value) {
            this.trustCertPath = value;
            return this;
        }

        public Builder trustCertPath(Path value) {
            this.trustCertPath = value == null ? null : value.toString();
            return this;
        }

        public Builder forwardClientCertHeaders(boolean value) {
            this.forwardClientCertHeaders = value;
            return this;
        }

        public Builder forwardClientCertHeaders(Boolean value) {
            this.forwardClientCertHeaders = value;
            return this;
        }

        public Builder outboundCertPath(String value) {
            this.outboundCertPath = value;
            return this;
        }

        public Builder outboundCertPath(Path value) {
            this.outboundCertPath = value == null ? null : value.toString();
            return this;
        }

        public Builder outboundKeyPath(String value) {
            this.outboundKeyPath = value;
            return this;
        }

        public Builder outboundKeyPath(Path value) {
            this.outboundKeyPath = value == null ? null : value.toString();
            return this;
        }

        public Builder outboundKeyPassword(String value) {
            this.outboundKeyPassword = value;
            return this;
        }

        public TlsSettings build() {
            ClientAuth effectiveClientAuth = clientAuth == null ? ClientAuth.NONE : clientAuth;
            boolean effectiveForward = forwardClientCertHeaders != null
                    ? forwardClientCertHeaders
                    : effectiveClientAuth != ClientAuth.NONE;
            return new TlsSettings(
                    enabled,
                    certPath,
                    keyPath,
                    keyPassword,
                    http2Enabled,
                    sniCerts,
                    protocols,
                    outboundInsecureSkipVerify,
                    outboundTrustCertPath,
                    effectiveClientAuth,
                    trustCertPath,
                    effectiveForward,
                    outboundCertPath,
                    outboundKeyPath,
                    outboundKeyPassword);
        }
    }
}
