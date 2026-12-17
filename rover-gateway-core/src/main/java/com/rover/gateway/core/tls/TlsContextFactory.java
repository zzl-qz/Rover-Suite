package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.AsciiString;
import io.netty.util.AttributeKey;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.naming.directory.Attribute;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.security.auth.x500.X500Principal;
import lombok.extern.slf4j.Slf4j;

/**
 * Netty 服务端（含 HTTP/2 ALPN 与入站 mTLS）与出站客户端（含出站 mTLS）{@link SslContext} 构造工厂，
 * 以及经 mTLS 验真客户端证书的身份提取、连接级缓存与防伪造请求头工具。
 *
 * <p>优先使用 BoringSSL/OpenSSL 原生加速；未引入 tcnative 原生库时自动回退 JDK TLS（Java 17 原生支持 ALPN）。
 */
@Slf4j
public final class TlsContextFactory {

    /** 经入站 mTLS 验真后注入的客户端证书 Subject DN 请求头。 */
    public static final String CLIENT_CERT_SUBJECT_HEADER = "X-Client-Cert-Subject";
    /** 经入站 mTLS 验真后注入的客户端证书 Common Name (CN) 请求头。 */
    public static final String CLIENT_CERT_CN_HEADER = "X-Client-Cert-CN";
    /** 经入站 mTLS 验真后注入的客户端证书 SHA-256 十六进制指纹请求头。 */
    public static final String CLIENT_CERT_FINGERPRINT_HEADER = "X-Client-Cert-Fingerprint";
    /** 经入站 mTLS 验真后注入的客户端证书十六进制序列号请求头。 */
    public static final String CLIENT_CERT_SERIAL_HEADER = "X-Client-Cert-Serial";

    private static final AsciiString HEADER_CLIENT_CERT_SUBJECT = AsciiString.cached(CLIENT_CERT_SUBJECT_HEADER);
    private static final AsciiString HEADER_CLIENT_CERT_CN = AsciiString.cached(CLIENT_CERT_CN_HEADER);
    private static final AsciiString HEADER_CLIENT_CERT_FINGERPRINT = AsciiString.cached(CLIENT_CERT_FINGERPRINT_HEADER);
    private static final AsciiString HEADER_CLIENT_CERT_SERIAL = AsciiString.cached(CLIENT_CERT_SERIAL_HEADER);
    private static final AttributeKey<ClientCertIdentity> CLIENT_CERT_ATTR =
            AttributeKey.valueOf("rover.tls.clientCertIdentity");
    private static final ClientCertIdentity ABSENT_CLIENT_CERT = new ClientCertIdentity(null, null, null, null);
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private static final String HTTPS_ENDPOINT_IDENTIFICATION = "HTTPS";
    /** TLS 会话缓存容量，开启会话复用以减少完整握手开销。 */
    static final long SESSION_CACHE_SIZE = 20_480L;
    /** TLS 会话缓存超时（秒）。 */
    static final long SESSION_TIMEOUT_SECONDS = 300L;
    /** AES-NI 硬件加速下优先协商 TLS_AES_128_GCM_SHA256，兼顾安全与吞吐。 */
    static final String PREFERRED_TLS13_CIPHER = "TLS_AES_128_GCM_SHA256";
    private static final String FALLBACK_TLS13_AES256 = "TLS_AES_256_GCM_SHA384";
    private static final String FALLBACK_TLS13_CHACHA20 = "TLS_CHACHA20_POLY1305_SHA256";
    static final List<String> PREFERRED_CIPHERS = buildPreferredCiphers();

    private TlsContextFactory() {
    }

    /** 经入站 mTLS 验真的客户端证书不可变身份快照（每条 TLS 连接仅计算一次 SHA-256）。 */
    public record ClientCertIdentity(
            String subject,
            String commonName,
            String sha256Fingerprint,
            String serialHex) {
    }

    private static List<String> buildPreferredCiphers() {
        Set<String> ordered = new LinkedHashSet<>();
        ordered.add(PREFERRED_TLS13_CIPHER);
        ordered.add(FALLBACK_TLS13_AES256);
        ordered.add(FALLBACK_TLS13_CHACHA20);
        ordered.addAll(Http2SecurityUtil.CIPHERS);
        return List.copyOf(new ArrayList<>(ordered));
    }

    /** 解析当前运行环境可用的最优 SSL 提供者（BoringSSL 可用时自动启用 OPENSSL，否则优雅回退 JDK）。 */
    public static SslProvider resolveSslProvider() {
        return OpenSsl.isAvailable() ? SslProvider.OPENSSL : SslProvider.JDK;
    }

    /** 返回当前生效的 SSL 提供者诊断名称（{@code OPENSSL} 或 {@code JDK}）。 */
    public static String activeSslProviderName() {
        return resolveSslProvider().name();
    }

    /** 当前进程是否成功加载了原生 BoringSSL/OpenSSL（tcnative）库。 */
    public static boolean isOpenSslAvailable() {
        return OpenSsl.isAvailable();
    }

    /** 当原生 BoringSSL/OpenSSL 不可用时返回底层原因；可用时返回 {@code null}。 */
    public static Throwable openSslUnavailabilityCause() {
        return OpenSsl.unavailabilityCause();
    }

    /** 构造单向 TLS 入站服务端不可变 {@link SslContext}。 */
    public static SslContext buildServerContext(
            String certPath,
            String keyPath,
            String keyPassword,
            boolean http2Enabled,
            List<String> protocols) {
        return buildServerContext(certPath, keyPath, keyPassword, http2Enabled, protocols, ClientAuth.NONE, null);
    }

    /** 构造入站服务端不可变 {@link SslContext}（支持 mTLS {@code NONE / OPTIONAL / REQUIRE} 与自定义客户端 CA 信任库）。 */
    public static SslContext buildServerContext(
            String certPath,
            String keyPath,
            String keyPassword,
            boolean http2Enabled,
            List<String> protocols,
            ClientAuth clientAuth,
            String trustCertPath) {
        File certFile = requireReadableFile(certPath, "TLS 证书文件");
        File keyFile = requireReadableFile(keyPath, "TLS 私钥文件");
        List<String> effectiveProtocols = protocols == null || protocols.isEmpty()
                ? TlsSettings.DEFAULT_PROTOCOLS
                : protocols;
        ClientAuth effectiveClientAuth = clientAuth == null ? ClientAuth.NONE : clientAuth;
        SslContextBuilder builder = SslContextBuilder.forServer(certFile, keyFile, keyPassword)
                .sslProvider(resolveSslProvider())
                .protocols(effectiveProtocols.toArray(String[]::new))
                .ciphers(PREFERRED_CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                .clientAuth(effectiveClientAuth)
                .sessionCacheSize(SESSION_CACHE_SIZE)
                .sessionTimeout(SESSION_TIMEOUT_SECONDS);
        if (effectiveClientAuth != ClientAuth.NONE) {
            if (trustCertPath != null && !trustCertPath.isBlank()) {
                File trustFile = requireReadableFile(trustCertPath, "入站 mTLS 客户端 CA 信任证书文件");
                builder.trustManager(trustFile);
            } else if (effectiveClientAuth == ClientAuth.REQUIRE) {
                log.warn("入站 mTLS clientAuth=REQUIRE 未配置 trustCertPath，将使用系统默认 CA 信任库校验客户端证书");
            }
        }
        if (http2Enabled) {
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2,
                    ApplicationProtocolNames.HTTP_1_1));
        }
        try {
            return builder.build();
        } catch (SSLException err) {
            throw new IllegalStateException(
                    "构建服务端 SslContext 失败: cert=" + certPath + ", key=" + keyPath, err);
        }
    }

    /** 构造出站客户端（https:// / wss://）不可变 {@link SslContext}（支持出站 mTLS 客户端证书）。 */
    public static SslContext buildClientContext(TlsSettings settings) {
        return buildClientContext(settings, false);
    }

    /** 构造出站 HTTP/2 / gRPC 客户端（h2:// / grpcs://，启用 ALPN {@code h2}）不可变 {@link SslContext}。 */
    public static SslContext buildHttp2ClientContext(TlsSettings settings) {
        return buildClientContext(settings, true);
    }

    private static SslContext buildClientContext(TlsSettings settings, boolean http2Alpn) {
        TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
        effective.validateForOutbound();
        SslContextBuilder builder = SslContextBuilder.forClient()
                .sslProvider(resolveSslProvider())
                .protocols(effective.protocols().toArray(String[]::new))
                .ciphers(PREFERRED_CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                .sessionCacheSize(SESSION_CACHE_SIZE)
                .sessionTimeout(SESSION_TIMEOUT_SECONDS);
        if (http2Alpn) {
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2));
        }
        if (effective.outboundInsecureSkipVerify()) {
            builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
        } else if (effective.outboundTrustCertPath() != null) {
            File trustFile = requireReadableFile(effective.outboundTrustCertPath(), "出站 CA 信任证书文件");
            builder.trustManager(trustFile);
        }
        if (effective.hasOutboundClientCert()) {
            File clientCertFile = requireReadableFile(effective.outboundCertPath(), "出站 mTLS 客户端证书文件");
            File clientKeyFile = requireReadableFile(effective.outboundKeyPath(), "出站 mTLS 客户端私钥文件");
            builder.keyManager(clientCertFile, clientKeyFile, effective.outboundKeyPassword());
        }
        try {
            return builder.build();
        } catch (SSLException err) {
            throw new IllegalStateException("构建出站客户端 SslContext 失败", err);
        }
    }

    /**
     * 为出站连接创建携带 SNI（peerHost）的 {@link SslHandler}；
     * 开启校验时同步启用 RFC 2818 {@code HTTPS} 主机名验证。
     */
    public static SslHandler newClientSslHandler(
            SslContext sslContext,
            ByteBufAllocator alloc,
            String host,
            int port,
            boolean verifyHostname) {
        Checks.isNotNull(sslContext, () -> new IllegalArgumentException("sslContext 不能为空"));
        Checks.isNotNull(alloc, () -> new IllegalArgumentException("alloc 不能为空"));
        Checks.isNotBlank(host, () -> new IllegalArgumentException("host 不能为空"));
        SslHandler handler = sslContext.newHandler(alloc, host, port);
        if (verifyHostname) {
            SSLParameters params = handler.engine().getSSLParameters();
            params.setEndpointIdentificationAlgorithm(HTTPS_ENDPOINT_IDENTIFICATION);
            handler.engine().setSSLParameters(params);
        }
        return handler;
    }

    /**
     * 为 JDK {@code HttpsURLConnection}（如主动健康检查）构建与出站 Netty 同口径的 {@link SSLContext}。
     * 未配置自定义信任、跳过校验或出站客户端证书时返回 {@code null}（沿用 JVM 默认配置）。
     */
    public static SSLContext buildJdkClientSslContext(TlsSettings settings) {
        TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
        effective.validateForOutbound();
        boolean hasTrustOverride = effective.outboundInsecureSkipVerify() || effective.outboundTrustCertPath() != null;
        if (!hasTrustOverride && !effective.hasOutboundClientCert()) {
            return null;
        }
        try {
            KeyManager[] keyManagers = effective.hasOutboundClientCert()
                    ? loadJdkKeyManagers(
                            requireReadableFile(effective.outboundCertPath(), "出站 mTLS 客户端证书文件"),
                            requireReadableFile(effective.outboundKeyPath(), "出站 mTLS 客户端私钥文件"))
                    : null;
            TrustManager[] managers = null;
            if (effective.outboundInsecureSkipVerify()) {
                managers = InsecureTrustManagerFactory.INSTANCE.getTrustManagers();
            } else if (effective.outboundTrustCertPath() != null) {
                File trustFile = requireReadableFile(effective.outboundTrustCertPath(), "出站 CA 信任证书文件");
                KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
                keyStore.load(null, null);
                CertificateFactory factory = CertificateFactory.getInstance("X.509");
                try (InputStream in = Files.newInputStream(trustFile.toPath())) {
                    Collection<? extends Certificate> certs = factory.generateCertificates(in);
                    int idx = 0;
                    for (Certificate cert : certs) {
                        keyStore.setCertificateEntry("ca-" + idx++, cert);
                    }
                }
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(keyStore);
                managers = tmf.getTrustManagers();
            }
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(keyManagers, managers, null);
            return sslContext;
        } catch (Exception err) {
            throw new IllegalStateException("构建出站 JDK SSLContext 失败", err);
        }
    }

    /** 判断给定请求头名是否属于网关受保护的客户端证书身份头（大小写不敏感）。 */
    public static boolean isClientCertHeader(CharSequence name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        return HEADER_CLIENT_CERT_SUBJECT.contentEqualsIgnoreCase(name)
                || HEADER_CLIENT_CERT_CN.contentEqualsIgnoreCase(name)
                || HEADER_CLIENT_CERT_FINGERPRINT.contentEqualsIgnoreCase(name)
                || HEADER_CLIENT_CERT_SERIAL.contentEqualsIgnoreCase(name);
    }

    /** 剥离客户端可能伪造传入的全部 {@code X-Client-Cert-*} 身份头。 */
    public static void stripClientCertHeaders(HttpHeaders headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        headers.remove(HEADER_CLIENT_CERT_SUBJECT);
        headers.remove(HEADER_CLIENT_CERT_CN);
        headers.remove(HEADER_CLIENT_CERT_FINGERPRINT);
        headers.remove(HEADER_CLIENT_CERT_SERIAL);
    }

    /**
     * 安全防伪造注入：无论是否命中客户端证书，先剥离伪造传入的 {@code X-Client-Cert-*} 头；
     * 仅当 {@code identity} 非空时写入经 mTLS 验真的身份头。
     */
    public static void applyClientCertHeaders(HttpHeaders headers, ClientCertIdentity identity) {
        if (headers == null) {
            return;
        }
        stripClientCertHeaders(headers);
        if (identity == null) {
            return;
        }
        if (identity.subject() != null && !identity.subject().isEmpty()) {
            headers.set(HEADER_CLIENT_CERT_SUBJECT, identity.subject());
        }
        if (identity.commonName() != null && !identity.commonName().isEmpty()) {
            headers.set(HEADER_CLIENT_CERT_CN, identity.commonName());
        }
        if (identity.sha256Fingerprint() != null && !identity.sha256Fingerprint().isEmpty()) {
            headers.set(HEADER_CLIENT_CERT_FINGERPRINT, identity.sha256Fingerprint());
        }
        if (identity.serialHex() != null && !identity.serialHex().isEmpty()) {
            headers.set(HEADER_CLIENT_CERT_SERIAL, identity.serialHex());
        }
    }

    /** 将经 mTLS 验真的客户端证书身份头写入 JDK 出站 {@link java.net.http.HttpRequest.Builder}。 */
    public static void applyClientCertHeaders(
            java.net.http.HttpRequest.Builder builder, ClientCertIdentity identity) {
        if (builder == null || identity == null) {
            return;
        }
        if (identity.subject() != null && !identity.subject().isEmpty()) {
            builder.setHeader(CLIENT_CERT_SUBJECT_HEADER, identity.subject());
        }
        if (identity.commonName() != null && !identity.commonName().isEmpty()) {
            builder.setHeader(CLIENT_CERT_CN_HEADER, identity.commonName());
        }
        if (identity.sha256Fingerprint() != null && !identity.sha256Fingerprint().isEmpty()) {
            builder.setHeader(CLIENT_CERT_FINGERPRINT_HEADER, identity.sha256Fingerprint());
        }
        if (identity.serialHex() != null && !identity.serialHex().isEmpty()) {
            builder.setHeader(CLIENT_CERT_SERIAL_HEADER, identity.serialHex());
        }
    }

    /**
     * 从入站连接（含 HTTP/2 子流对应的父 TCP 连接）提取并缓存已验真的客户端证书身份。
     * 每条 TLS 连接仅计算一次 SHA-256 与 DN 解析，后续 Keep-Alive 请求或 HTTP/2 多路复用流零重复计算。
     */
    public static ClientCertIdentity resolveClientCert(Channel channel) {
        if (channel == null) {
            return null;
        }
        Channel tlsChannel = channel instanceof Http2StreamChannel && channel.parent() != null
                ? channel.parent()
                : channel;
        ClientCertIdentity cached = tlsChannel.attr(CLIENT_CERT_ATTR).get();
        if (cached != null) {
            return cached == ABSENT_CLIENT_CERT ? null : cached;
        }
        SslHandler sslHandler = tlsChannel.pipeline().get(SslHandler.class);
        if (sslHandler == null) {
            tlsChannel.attr(CLIENT_CERT_ATTR).set(ABSENT_CLIENT_CERT);
            return null;
        }
        ClientCertIdentity extracted = extractPeerCertificate(sslHandler);
        tlsChannel.attr(CLIENT_CERT_ATTR).set(extracted == null ? ABSENT_CLIENT_CERT : extracted);
        return extracted;
    }

    /** 从单个已验真 {@link X509Certificate} 构造不可变身份快照（Subject DN、CN、SHA-256 指纹、十六进制序列号）。 */
    public static ClientCertIdentity fromCertificate(X509Certificate cert) {
        Checks.isNotNull(cert, () -> new IllegalArgumentException("X509Certificate 不能为空"));
        X500Principal principal = cert.getSubjectX500Principal();
        String subject = sanitizeHeaderValue(principal == null ? null : principal.getName(X500Principal.RFC2253));
        String commonName = sanitizeHeaderValue(extractCommonName(principal));
        String fingerprint = computeSha256Hex(cert);
        String serialHex = cert.getSerialNumber() == null ? null : cert.getSerialNumber().toString(16);
        return new ClientCertIdentity(subject, commonName, fingerprint, serialHex);
    }

    private static ClientCertIdentity extractPeerCertificate(SslHandler sslHandler) {
        try {
            Certificate[] peerCerts = sslHandler.engine().getSession().getPeerCertificates();
            if (peerCerts == null || peerCerts.length == 0 || !(peerCerts[0] instanceof X509Certificate leaf)) {
                return null;
            }
            return fromCertificate(leaf);
        } catch (SSLPeerUnverifiedException unverified) {
            return null;
        }
    }

    private static String extractCommonName(X500Principal principal) {
        if (principal == null) {
            return null;
        }
        try {
            LdapName ldapName = new LdapName(principal.getName(X500Principal.RFC2253));
            List<Rdn> rdns = ldapName.getRdns();
            for (int i = rdns.size() - 1; i >= 0; i--) {
                Rdn rdn = rdns.get(i);
                Attribute cnAttr = rdn.toAttributes().get("CN");
                if (cnAttr != null && cnAttr.size() > 0) {
                    Object value = cnAttr.get();
                    if (value != null) {
                        return value.toString();
                    }
                }
            }
        } catch (Exception ignored) {
            // 非标准 DN 结构时跳过 CN 提取，仍保留完整 Subject 与 SHA-256 指纹
        }
        return null;
    }

    private static String computeSha256Hex(X509Certificate cert) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(digest.digest(cert.getEncoded()));
        } catch (CertificateEncodingException | java.security.NoSuchAlgorithmException err) {
            throw new IllegalStateException("计算客户端证书 SHA-256 指纹失败", err);
        }
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        StringBuilder cleaned = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                if (cleaned == null) {
                    cleaned = new StringBuilder(value.length());
                    cleaned.append(value, 0, i);
                }
            } else if (cleaned != null) {
                cleaned.append(c);
            }
        }
        return cleaned == null ? value : cleaned.toString();
    }

    private static KeyManager[] loadJdkKeyManagers(File certFile, File keyFile) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Certificate[] chain;
        try (InputStream in = Files.newInputStream(certFile.toPath())) {
            Collection<? extends Certificate> certs = cf.generateCertificates(in);
            chain = certs.toArray(Certificate[]::new);
        }
        byte[] keyDer = decodePemBlock(Files.readString(keyFile.toPath(), StandardCharsets.US_ASCII));
        PrivateKey privateKey = parsePkcs8PrivateKey(keyDer);
        char[] emptyPass = new char[0];
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, emptyPass);
        ks.setKeyEntry("client", privateKey, emptyPass, chain);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, emptyPass);
        return kmf.getKeyManagers();
    }

    private static byte[] decodePemBlock(String pem) {
        StringBuilder base64 = new StringBuilder(pem.length());
        for (String line : pem.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("-----")) {
                base64.append(trimmed);
            }
        }
        return Base64.getDecoder().decode(base64.toString());
    }

    private static PrivateKey parsePkcs8PrivateKey(byte[] keyDer) throws Exception {
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyDer);
        for (String alg : List.of("RSA", "EC", "Ed25519")) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (Exception ignored) {
                // 尝试下一种主流密钥算法
            }
        }
        throw new IllegalArgumentException("不支持的出站客户端私钥格式（请提供 PKCS#8 PEM）");
    }

    private static File requireReadableFile(String rawPath, String label) {
        String pathText = Checks.isNotBlank(rawPath, () -> new IllegalArgumentException(label + "路径不能为空"));
        Path path = Path.of(pathText);
        Checks.isTrue(Files.isRegularFile(path) && Files.isReadable(path),
                () -> new IllegalArgumentException(label + "不存在或不可读: " + path));
        return path.toFile();
    }
}
