package com.rover.gateway.core.tls;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

/**
 * 出站 HTTPS/WSS 客户端 TLS 上下文持有器与作用域传递工具。
 *
 * <p>使 {@code GatewayHttpServer} 可把自定义出站 TLS 策略隔离地注入到自身的
 * {@code NettyUpstreamClient} 与 {@code WebSocketProxyClient}，并支持随 {@code reloadTls} 原子更新；
 * 独立构造出站客户端时自动按系统属性构建默认配置。
 */
public final class OutboundTlsSupport {

    private static final ThreadLocal<Holder> SCOPED_HOLDER = new ThreadLocal<>();

    private OutboundTlsSupport() {
    }

    /** 创建一个持有出站 {@link SslContext} 的可变句柄（支持热重载）。 */
    public static Holder createHolder(TlsSettings settings) {
        return new Holder(settings);
    }

    /** 在当前线程作用域内绑定句柄执行构造逻辑，确保同一 JVM 内多实例互不干扰。 */
    public static <T> T withHolder(Holder holder, Supplier<T> action) {
        Holder previous = SCOPED_HOLDER.get();
        SCOPED_HOLDER.set(holder);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                SCOPED_HOLDER.remove();
            } else {
                SCOPED_HOLDER.set(previous);
            }
        }
    }

    /** 获取当前作用域绑定的出站 TLS 句柄；若未绑定则按系统属性创建独立默认句柄。 */
    public static Holder resolveOrDefault() {
        Holder scoped = SCOPED_HOLDER.get();
        return scoped != null ? scoped : new Holder(TlsSettings.outboundFromSystemProperties());
    }

    /** 线程安全的出站客户端 TLS 句柄（懒初始化 SslContext，仅在访问 https/wss 上游时构建）。 */
    public static final class Holder {
        private final AtomicReference<State> stateRef;

        private Holder(TlsSettings settings) {
            TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
            effective.validateForOutbound();
            this.stateRef = new AtomicReference<>(new State(effective, null, null, null, false));
        }

        /** 当前生效的出站 TLS 配置快照。 */
        public TlsSettings currentSettings() {
            return stateRef.get().settings();
        }

        /** 原子热更新出站 TLS 策略：新上下文编译成功后再切换，失败不影响旧连接。 */
        public void reload(TlsSettings settings) {
            TlsSettings effective = settings == null ? TlsSettings.disabled() : settings;
            SslContext compiled = TlsContextFactory.buildClientContext(effective);
            SslContext compiledH2 = TlsContextFactory.buildHttp2ClientContext(effective);
            SSLContext jdkContext = TlsContextFactory.buildJdkClientSslContext(effective);
            stateRef.set(new State(effective, compiled, compiledH2, jdkContext, true));
        }

        /** 为出站 https/wss 连接创建带 SNI 与主机名校验（除非显式跳过）的 {@link SslHandler}。 */
        public SslHandler newSslHandler(ByteBufAllocator alloc, String host, int port) {
            State current = ensureContext();
            boolean verifyHostname = !current.settings().outboundInsecureSkipVerify();
            return TlsContextFactory.newClientSslHandler(current.context(), alloc, host, port, verifyHostname);
        }

        /** 为出站 h2/grpcs 连接创建带 ALPN {@code h2}、SNI 与主机名校验的 {@link SslHandler}。 */
        public SslHandler newHttp2SslHandler(ByteBufAllocator alloc, String host, int port) {
            State current = ensureHttp2Context();
            boolean verifyHostname = !current.settings().outboundInsecureSkipVerify();
            return TlsContextFactory.newClientSslHandler(current.http2Context(), alloc, host, port, verifyHostname);
        }

        /** 为 JDK {@link HttpsURLConnection}（如主动健康检查）应用与 Netty 一致的出站信任策略。 */
        public void configureHttpsConnection(HttpsURLConnection connection) {
            State current = ensureJdkContext();
            if (current.jdkContext() != null) {
                connection.setSSLSocketFactory(current.jdkContext().getSocketFactory());
            }
            if (current.settings().outboundInsecureSkipVerify()) {
                connection.setHostnameVerifier((hostname, session) -> true);
            }
        }

        private State ensureContext() {
            State current = stateRef.get();
            if (current.context() != null) {
                return current;
            }
            SslContext built = TlsContextFactory.buildClientContext(current.settings());
            State updated = new State(
                    current.settings(), built, current.http2Context(), current.jdkContext(), current.jdkInitialized());
            if (stateRef.compareAndSet(current, updated)) {
                return updated;
            }
            return stateRef.get();
        }

        private State ensureHttp2Context() {
            State current = stateRef.get();
            if (current.http2Context() != null) {
                return current;
            }
            SslContext built = TlsContextFactory.buildHttp2ClientContext(current.settings());
            State updated = new State(
                    current.settings(), current.context(), built, current.jdkContext(), current.jdkInitialized());
            if (stateRef.compareAndSet(current, updated)) {
                return updated;
            }
            return stateRef.get();
        }

        private State ensureJdkContext() {
            State current = stateRef.get();
            if (current.jdkInitialized()) {
                return current;
            }
            SSLContext built = TlsContextFactory.buildJdkClientSslContext(current.settings());
            State updated = new State(current.settings(), current.context(), current.http2Context(), built, true);
            if (stateRef.compareAndSet(current, updated)) {
                return updated;
            }
            return stateRef.get();
        }

        private record State(
                TlsSettings settings,
                SslContext context,
                SslContext http2Context,
                SSLContext jdkContext,
                boolean jdkInitialized) {
        }
    }
}
