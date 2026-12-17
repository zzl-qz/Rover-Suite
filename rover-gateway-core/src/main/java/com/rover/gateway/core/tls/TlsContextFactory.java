package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/**
 * Netty 服务端（含 HTTP/2 ALPN）与出站客户端 {@link SslContext} 构造工厂。
 *
 * <p>优先使用 BoringSSL/OpenSSL 原生加速；未引入 tcnative 原生库时自动回退 JDK TLS（Java 17 原生支持 ALPN）。
 */
public final class TlsContextFactory {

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

    private static List<String> buildPreferredCiphers() {
        Set<String> ordered = new LinkedHashSet<>();
        ordered.add(PREFERRED_TLS13_CIPHER);
        ordered.add(FALLBACK_TLS13_AES256);
        ordered.add(FALLBACK_TLS13_CHACHA20);
        ordered.addAll(Http2SecurityUtil.CIPHERS);
        return List.copyOf(new ArrayList<>(ordered));
    }

    /** 解析当前运行环境可用的最优 SSL 提供者。 */
    public static SslProvider resolveSslProvider() {
        return OpenSsl.isAvailable() ? SslProvider.OPENSSL : SslProvider.JDK;
    }

    /** 构造入站服务端不可变 {@link SslContext}。 */
    public static SslContext buildServerContext(
            String certPath,
            String keyPath,
            String keyPassword,
            boolean http2Enabled,
            List<String> protocols) {
        File certFile = requireReadableFile(certPath, "TLS 证书文件");
        File keyFile = requireReadableFile(keyPath, "TLS 私钥文件");
        List<String> effectiveProtocols = protocols == null || protocols.isEmpty()
                ? TlsSettings.DEFAULT_PROTOCOLS
                : protocols;
        SslContextBuilder builder = SslContextBuilder.forServer(certFile, keyFile, keyPassword)
                .sslProvider(resolveSslProvider())
                .protocols(effectiveProtocols.toArray(String[]::new))
                .ciphers(PREFERRED_CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                .sessionCacheSize(SESSION_CACHE_SIZE)
                .sessionTimeout(SESSION_TIMEOUT_SECONDS);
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

    /** 构造出站客户端（https:// / wss://）不可变 {@link SslContext}。 */
    public static SslContext buildClientContext(TlsSettings settings) {
        return buildClientContext(settings, false);
    }

    /** 构造出站 HTTP/2 / gRPC 客户端（h2:// / grpcs://，启用 ALPN {@code h2}）不可变 {@link SslContext}。 */
    public static SslContext buildHttp2ClientContext(TlsSettings settings) {
        return buildClientContext(settings, true);
    }

    private static SslContext buildClientContext(TlsSettings settings, boolean http2Alpn) {
        TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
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
     * 未配置自定义信任或跳过校验时返回 {@code null}（沿用 JVM 默认信任库）。
     */
    public static SSLContext buildJdkClientSslContext(TlsSettings settings) {
        TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
        if (!effective.outboundInsecureSkipVerify() && effective.outboundTrustCertPath() == null) {
            return null;
        }
        try {
            TrustManager[] managers;
            if (effective.outboundInsecureSkipVerify()) {
                managers = InsecureTrustManagerFactory.INSTANCE.getTrustManagers();
            } else {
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
            sslContext.init(null, managers, null);
            return sslContext;
        } catch (Exception err) {
            throw new IllegalStateException("构建出站 JDK SSLContext 失败", err);
        }
    }

    private static File requireReadableFile(String rawPath, String label) {
        String pathText = Checks.isNotBlank(rawPath, () -> new IllegalArgumentException(label + "路径不能为空"));
        Path path = Path.of(pathText);
        Checks.isTrue(Files.isRegularFile(path) && Files.isReadable(path),
                () -> new IllegalArgumentException(label + "不存在或不可读: " + path));
        return path.toFile();
    }
}
