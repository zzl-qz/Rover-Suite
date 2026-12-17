package com.rover.gateway.core.tls;

import com.rover.common.util.Checks;
import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.util.DomainWildcardMappingBuilder;
import io.netty.util.Mapping;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 多域名 SNI 证书注册表：预编译不可变 {@link Mapping}，握手热路径零分配查表，
 * 支持原子化无中断热重载（先完整编译新映射再原子切换，任一证书校验失败旧映射保持不变）。
 */
@Slf4j
public final class SniCertRegistry {

    private final AtomicReference<Snapshot> snapshotRef;

    /** 复用同一 live Mapping 实例供 SniHandler 查询，避免每次握手重复创建包装对象。 */
    private final Mapping<String, SslContext> liveMapping;

    public SniCertRegistry(TlsSettings initialSettings) {
        Snapshot initial = compile(initialSettings);
        this.snapshotRef = new AtomicReference<>(initial);
        this.liveMapping = hostname -> snapshotRef.get().mapping().map(hostname);
    }

    /**
     * 原子热重载默认证书与全部 SNI 域名证书。
     * 新配置中任一证书/私钥加载失败会直接抛出异常，当前运行中的证书映射不受影响。
     */
    public void reload(TlsSettings newSettings) {
        Snapshot compiled = compile(newSettings);
        snapshotRef.set(compiled);
        log.info("TLS/SNI 证书映射已热重载: sslProvider={}, http2={}, clientAuth={}, sniDomains={}",
                TlsContextFactory.activeSslProviderName(),
                compiled.settings().http2Enabled(),
                compiled.settings().clientAuth(),
                compiled.settings().sniCerts().size());
    }

    /** 当前生效的 TLS 配置快照。 */
    public TlsSettings currentSettings() {
        return snapshotRef.get().settings();
    }

    /** 返回零分配实时 SNI 映射（每次查表读取最新原子快照）。 */
    public Mapping<String, SslContext> mapping() {
        return liveMapping;
    }

    /** 为每条新入站连接创建共享实时 SNI 映射的 {@link SniHandler}。 */
    public SniHandler newSniHandler() {
        return new SniHandler(liveMapping);
    }

    private static Snapshot compile(TlsSettings settings) {
        Checks.isNotNull(settings, () -> new IllegalArgumentException("TlsSettings 不能为空"));
        settings.validateForInbound();
        SslContext defaultContext = TlsContextFactory.buildServerContext(
                settings.certPath(),
                settings.keyPath(),
                settings.keyPassword(),
                settings.http2Enabled(),
                settings.protocols(),
                settings.clientAuth(),
                settings.trustCertPath());
        DomainWildcardMappingBuilder<SslContext> builder = new DomainWildcardMappingBuilder<>(defaultContext);
        for (Map.Entry<String, TlsSettings.CertPair> entry : settings.sniCerts().entrySet()) {
            TlsSettings.CertPair pair = entry.getValue();
            SslContext domainContext = TlsContextFactory.buildServerContext(
                    pair.certPath(),
                    pair.keyPath(),
                    pair.keyPassword(),
                    settings.http2Enabled(),
                    settings.protocols(),
                    settings.clientAuth(),
                    settings.trustCertPath());
            builder.add(entry.getKey(), domainContext);
        }
        return new Snapshot(settings, builder.build());
    }

    private record Snapshot(TlsSettings settings, Mapping<String, SslContext> mapping) {
    }
}
