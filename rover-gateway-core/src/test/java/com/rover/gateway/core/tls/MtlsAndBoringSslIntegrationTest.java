package com.rover.gateway.core.tls;

import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.health.ActiveHealthChecker;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.health.InstanceHealthTracker;
import com.rover.gateway.core.proxy.ProxyHeaderSupport;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原生 BoringSSL 加速 + 入站/出站完整 mTLS + 已验客户端证书身份头防伪造透传端到端测试。
 */
class MtlsAndBoringSslIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void boringSslIsAvailableAndSelectedAsActiveProvider() throws Exception {
        assertTrue(OpenSsl.isAvailable(), () -> "BoringSSL/OpenSSL 应当可用: " + OpenSsl.unavailabilityCause());
        assertTrue(TlsContextFactory.isOpenSslAvailable());
        assertNull(TlsContextFactory.openSslUnavailabilityCause());
        assertEquals(SslProvider.OPENSSL, TlsContextFactory.resolveSslProvider());
        assertEquals("OPENSSL", TlsContextFactory.activeSslProviderName());

        TestPemCerts.Material cert = TestPemCerts.generate(
                tempDir, "boringssl-check", "localhost", "dns:localhost,ip:127.0.0.1");
        SslContext serverCtx = TlsContextFactory.buildServerContext(
                cert.certPem().toString(), cert.keyPem().toString(), null, true, TlsSettings.DEFAULT_PROTOCOLS);
        SslContext clientCtx = TlsContextFactory.buildClientContext(
                TlsSettings.builder().outboundTrustCertPath(cert.certPem()).build());
        assertInstanceOf(OpenSslContext.class, serverCtx);
        assertInstanceOf(OpenSslContext.class, clientCtx);
    }

    @Test
    void oneWayTlsWorksAndStripsSpoofedClientCertHeaders() throws Exception {
        TestPemCerts.Material serverCert = TestPemCerts.generate(
                tempDir, "oneway-server", "localhost", "dns:localhost,ip:127.0.0.1");
        AtomicInteger upstreamHits = new AtomicInteger();
        HttpServer upstream = startCertHeaderEchoUpstream(upstreamHits);
        int gwPort = freePort();
        GatewayHttpServer gateway = buildGateway(gwPort, "/api",
                "http://127.0.0.1:" + upstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(true)
                        .certPath(serverCert.certPem())
                        .keyPath(serverCert.keyPem())
                        .clientAuth(ClientAuth.NONE)
                        .build());
        try {
            gateway.start();
            HttpClient client = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.trustSslContext(List.of(serverCert.certPem())))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/oneway"))
                            .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "spoofed-admin")
                            .header(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER, "CN=spoofed-admin,O=Fake")
                            .header(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER, "deadbeef")
                            .header(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER, "cafe")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertEquals("subject=null|cn=null|fp=null|serial=null", resp.body());
            assertEquals(1, upstreamHits.get());
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    @Test
    void inboundMtlsRequireVerifiesClientCertInjectsTrustedHeadersAndRejectsInvalidPeers() throws Exception {
        TestPemCerts.Material trustedCa = TestPemCerts.generateCa(tempDir, "trusted-ca", "RoverTrustedCA");
        TestPemCerts.Material rogueCa = TestPemCerts.generateCa(tempDir, "rogue-ca", "RoverRogueCA");
        TestPemCerts.Material serverCert = TestPemCerts.generateSigned(
                tempDir, "gw-server", "localhost", "dns:localhost,ip:127.0.0.1", trustedCa);
        TestPemCerts.Material validClient = TestPemCerts.generateSigned(
                tempDir, "valid-client", "svc-orders.internal", "dns:svc-orders.internal", trustedCa);
        TestPemCerts.Material untrustedClient = TestPemCerts.generateSigned(
                tempDir, "rogue-client", "evil.internal", "dns:evil.internal", rogueCa);
        TlsContextFactory.ClientCertIdentity expected = TlsContextFactory.fromCertificate(validClient.certificate());

        AtomicInteger upstreamHits = new AtomicInteger();
        HttpServer upstream = startCertHeaderEchoUpstream(upstreamHits);
        int gwPort = freePort();
        GatewayHttpServer gateway = buildGateway(gwPort, "/mtls",
                "http://127.0.0.1:" + upstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(true)
                        .certPath(serverCert.certPem())
                        .keyPath(serverCert.keyPem())
                        .http2Enabled(true)
                        .clientAuth(ClientAuth.REQUIRE)
                        .trustCertPath(trustedCa.certPem())
                        .build());
        try {
            gateway.start();
            SSLContext validClientSsl = TestPemCerts.mutualTlsClientSslContext(List.of(trustedCa.certPem()), validClient);
            String expectedBody = formatIdentity(expected);

            // 1. Valid client cert over HTTP/1.1 Keep-Alive (2 calls + forged headers stripped/replaced)
            HttpClient h1Valid = HttpClient.newBuilder()
                    .sslContext(validClientSsl)
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            for (int i = 0; i < 2; i++) {
                HttpResponse<String> ok = h1Valid.send(
                        HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/mtls/h1-" + i))
                                .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "forged-root")
                                .header(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER, "CN=forged-root")
                                .header(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER, "0000")
                                .header(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER, "ffff")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, ok.statusCode());
                assertEquals(expectedBody, ok.body());
            }

            // 2. Valid client cert over HTTP/2 ALPN h2 (verifies parent-channel cert extraction & caching)
            HttpClient h2Valid = HttpClient.newBuilder()
                    .sslContext(validClientSsl)
                    .version(HttpClient.Version.HTTP_2)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> h2Ok = h2Valid.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/mtls/h2"))
                            .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "forged-h2")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h2Ok.statusCode());
            assertEquals(HttpClient.Version.HTTP_2, h2Ok.version());
            assertEquals(expectedBody, h2Ok.body());
            assertEquals(3, upstreamHits.get());

            // 3. No client cert -> handshake rejected
            HttpClient noCertClient = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.trustSslContext(List.of(trustedCa.certPem())))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            assertThrows(IOException.class, () -> noCertClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/mtls/no-cert"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()));

            // 4. Untrusted CA-signed client cert -> handshake rejected
            HttpClient rogueClient = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.mutualTlsClientSslContext(List.of(trustedCa.certPem()), untrustedClient))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            assertThrows(IOException.class, () -> rogueClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/mtls/rogue"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()));

            assertEquals(3, upstreamHits.get());
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    @Test
    void inboundMtlsRequireWithForwardDisabledStripsForgedHeadersWithoutInjecting() throws Exception {
        TestPemCerts.Material ca = TestPemCerts.generateCa(tempDir, "nofwd-ca", "NoFwdCA");
        TestPemCerts.Material serverCert = TestPemCerts.generateSigned(
                tempDir, "nofwd-server", "localhost", "dns:localhost,ip:127.0.0.1", ca);
        TestPemCerts.Material clientCert = TestPemCerts.generateSigned(
                tempDir, "nofwd-client", "svc-hidden", "dns:svc-hidden", ca);

        HttpServer upstream = startCertHeaderEchoUpstream(new AtomicInteger());
        int gwPort = freePort();
        GatewayHttpServer gateway = buildGateway(gwPort, "/mtls",
                "http://127.0.0.1:" + upstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(true)
                        .certPath(serverCert.certPem())
                        .keyPath(serverCert.keyPem())
                        .clientAuth(ClientAuth.REQUIRE)
                        .trustCertPath(ca.certPem())
                        .forwardClientCertHeaders(false)
                        .build());
        try {
            gateway.start();
            HttpClient client = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.mutualTlsClientSslContext(List.of(ca.certPem()), clientCert))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/mtls/check"))
                            .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "spoofed")
                            .header(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER, "spoofed-fp")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertEquals("subject=null|cn=null|fp=null|serial=null", resp.body());
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    @Test
    void inboundMtlsOptionalSupportsBothAnonymousAndVerifiedClientCertModes() throws Exception {
        TestPemCerts.Material ca = TestPemCerts.generateCa(tempDir, "opt-ca", "OptionalCA");
        TestPemCerts.Material rogueCa = TestPemCerts.generateCa(tempDir, "opt-rogue-ca", "OptionalRogueCA");
        TestPemCerts.Material serverCert = TestPemCerts.generateSigned(
                tempDir, "opt-server", "localhost", "dns:localhost,ip:127.0.0.1", ca);
        TestPemCerts.Material validClient = TestPemCerts.generateSigned(
                tempDir, "opt-client", "svc-billing", "dns:svc-billing", ca);
        TestPemCerts.Material rogueClient = TestPemCerts.generateSigned(
                tempDir, "opt-rogue-client", "rogue", "dns:rogue", rogueCa);
        TlsContextFactory.ClientCertIdentity expected = TlsContextFactory.fromCertificate(validClient.certificate());

        HttpServer upstream = startCertHeaderEchoUpstream(new AtomicInteger());
        int gwPort = freePort();
        GatewayHttpServer gateway = buildGateway(gwPort, "/opt",
                "http://127.0.0.1:" + upstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(true)
                        .certPath(serverCert.certPem())
                        .keyPath(serverCert.keyPem())
                        .clientAuth(ClientAuth.OPTIONAL)
                        .trustCertPath(ca.certPem())
                        .build());
        try {
            gateway.start();

            // 1. Client without cert passes, forged cert headers are stripped
            HttpClient anonClient = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.trustSslContext(List.of(ca.certPem())))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> anonResp = anonClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/opt/anon"))
                            .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "fake-cn")
                            .header(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER, "fake-fp")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, anonResp.statusCode());
            assertEquals("subject=null|cn=null|fp=null|serial=null", anonResp.body());

            // 2. Client with valid CA-signed cert passes with verified headers injected
            HttpClient authClient = HttpClient.newBuilder()
                    .sslContext(TestPemCerts.mutualTlsClientSslContext(List.of(ca.certPem()), validClient))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> authResp = authClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/opt/auth"))
                            .header(TlsContextFactory.CLIENT_CERT_CN_HEADER, "fake-cn")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authResp.statusCode());
            assertEquals(formatIdentity(expected), authResp.body());

            // 3. Client presenting an untrusted CA-signed cert (forced past CA hint filtering) is rejected
            HttpClient forcedBadClient = HttpClient.newBuilder()
                    .sslContext(forcePresentClientCertSslContext(ca.certPem(), rogueClient))
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            assertThrows(IOException.class, () -> forcedBadClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/opt/rogue"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()));
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    @Test
    void outboundMtlsPresentsClientCertVerifiedByMtlsUpstreamAndActiveHealthCheck() throws Exception {
        TestPemCerts.Material upstreamCa = TestPemCerts.generateCa(tempDir, "up-ca", "UpstreamCA");
        TestPemCerts.Material clientCa = TestPemCerts.generateCa(tempDir, "gw-client-ca", "GatewayClientCA");
        TestPemCerts.Material rogueCa = TestPemCerts.generateCa(tempDir, "out-rogue-ca", "OutboundRogueCA");

        TestPemCerts.Material upstreamCert = TestPemCerts.generateSigned(
                tempDir, "up-server", "127.0.0.1", "ip:127.0.0.1,dns:localhost", upstreamCa);
        TestPemCerts.Material gwClientCert = TestPemCerts.generateSigned(
                tempDir, "gw-client", "rover-gateway-edge", "dns:rover-gateway-edge", clientCa);
        TestPemCerts.Material rogueClientCert = TestPemCerts.generateSigned(
                tempDir, "rogue-gw-client", "rogue-edge", "dns:rogue-edge", rogueCa);
        TlsContextFactory.ClientCertIdentity expectedGwIdentity =
                TlsContextFactory.fromCertificate(gwClientCert.certificate());

        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(1);
        Channel upstreamChannel = null;
        GatewayHttpServer mtlsGateway = null;
        GatewayHttpServer noClientCertGateway = null;
        GatewayHttpServer rogueClientCertGateway = null;
        try {
            SslContext upstreamMtls = TlsContextFactory.buildServerContext(
                    upstreamCert.certPem().toString(),
                    upstreamCert.keyPem().toString(),
                    null,
                    false,
                    TlsSettings.DEFAULT_PROTOCOLS,
                    ClientAuth.REQUIRE,
                    clientCa.certPem().toString());
            upstreamChannel = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(upstreamMtls.newHandler(ch.alloc()))
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(65536))
                                    .addLast(new SimpleChannelInboundHandler<FullHttpRequest>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                            TlsContextFactory.ClientCertIdentity peer =
                                                    TlsContextFactory.resolveClientCert(ctx.channel());
                                            byte[] payload = formatIdentity(peer).getBytes(StandardCharsets.UTF_8);
                                            FullHttpResponse resp = new DefaultFullHttpResponse(
                                                    HttpVersion.HTTP_1_1,
                                                    HttpResponseStatus.OK,
                                                    Unpooled.wrappedBuffer(payload));
                                            resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
                                            resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
                                            ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
                                        }
                                    });
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
            int upstreamPort = ((InetSocketAddress) upstreamChannel.localAddress()).getPort();
            String targetUrl = "https://127.0.0.1:" + upstreamPort;

            int mtlsPort = freePort();
            mtlsGateway = buildGateway(mtlsPort, "/out", targetUrl,
                    TlsSettings.builder()
                            .enabled(false)
                            .outboundTrustCertPath(upstreamCa.certPem())
                            .outboundCertPath(gwClientCert.certPem())
                            .outboundKeyPath(gwClientCert.keyPem())
                            .build());
            int noCertPort = freePort();
            noClientCertGateway = buildGateway(noCertPort, "/out", targetUrl,
                    TlsSettings.builder()
                            .enabled(false)
                            .outboundTrustCertPath(upstreamCa.certPem())
                            .build());
            int rogueCertPort = freePort();
            rogueClientCertGateway = buildGateway(rogueCertPort, "/out", targetUrl,
                    TlsSettings.builder()
                            .enabled(false)
                            .outboundTrustCertPath(upstreamCa.certPem())
                            .outboundCertPath(rogueClientCert.certPem())
                            .outboundKeyPath(rogueClientCert.keyPem())
                            .build());

            mtlsGateway.start();
            noClientCertGateway.start();
            rogueClientCertGateway.start();

            HttpClient plainClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            // 1. Gateway presents valid outbound client cert -> upstream verifies CN + SHA-256 fingerprint
            HttpResponse<String> ok = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mtlsPort + "/out/verify"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertEquals(formatIdentity(expectedGwIdentity), ok.body());

            // 2. Gateway without client cert -> rejected by mTLS upstream -> 502 Bad Gateway
            HttpResponse<String> missingCertResp = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + noCertPort + "/out/verify"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(502, missingCertResp.statusCode());

            // 3. Gateway with untrusted client cert -> rejected by mTLS upstream -> 502 Bad Gateway
            HttpResponse<String> rogueCertResp = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + rogueCertPort + "/out/verify"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(502, rogueCertResp.statusCode());

            // 4. ActiveHealthChecker with outbound mTLS cert passes against mTLS upstream
            ServiceInstance instance = new ServiceInstance();
            instance.setServiceName("mtls-svc");
            instance.setHost("127.0.0.1");
            instance.setPort(upstreamPort);
            instance.setMetadata(Map.of("scheme", "https"));
            HealthCheckSettings hc = HealthCheckSettings.builder()
                    .enabled(true)
                    .type(HealthCheckSettings.Type.HTTP)
                    .httpPath("/health")
                    .timeoutMillis(2_000)
                    .unhealthyThreshold(1)
                    .healthyThreshold(1)
                    .build();
            InstanceHealthTracker tracker = new InstanceHealthTracker(hc);
            OutboundTlsSupport.Holder holder = OutboundTlsSupport.createHolder(
                    TlsSettings.builder()
                            .outboundTrustCertPath(upstreamCa.certPem())
                            .outboundCertPath(gwClientCert.certPem())
                            .outboundKeyPath(gwClientCert.keyPem())
                            .build());
            try (ActiveHealthChecker checker = OutboundTlsSupport.withHolder(
                    holder, () -> new ActiveHealthChecker(hc, tracker, () -> List.of(instance)))) {
                checker.probeOnce();
                assertTrue(tracker.isHealthy("127.0.0.1:" + upstreamPort));
            }
        } finally {
            if (mtlsGateway != null) {
                mtlsGateway.shutdown();
            }
            if (noClientCertGateway != null) {
                noClientCertGateway.shutdown();
            }
            if (rogueClientCertGateway != null) {
                rogueClientCertGateway.shutdown();
            }
            if (upstreamChannel != null) {
                upstreamChannel.close().syncUninterruptibly();
            }
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @Test
    void proxyHeaderSupportStripsSpoofedClientCertHeadersWithoutTlsSession() {
        EmbeddedChannel channel = new EmbeddedChannel(new SimpleChannelInboundHandler<Object>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                // no-op
            }
        });
        try {
            ChannelHandlerContext ctx = channel.pipeline().firstContext();
            DefaultFullHttpRequest inbound = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/test");
            inbound.headers().set("X-Business-Header", "keep-me");
            inbound.headers().set(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER, "CN=fake");
            inbound.headers().set(TlsContextFactory.CLIENT_CERT_CN_HEADER, "fake");
            inbound.headers().set(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER, "0000");
            inbound.headers().set(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER, "1234");

            DefaultHttpRequest outbound = ProxyHeaderSupport.buildOutboundRequest(
                    ctx, inbound, URI.create("http://127.0.0.1:8080/test"), 8080, null);
            assertEquals("keep-me", outbound.headers().get("X-Business-Header"));
            assertFalse(outbound.headers().contains(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER));
            assertFalse(outbound.headers().contains(TlsContextFactory.CLIENT_CERT_CN_HEADER));
            assertFalse(outbound.headers().contains(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER));
            assertFalse(outbound.headers().contains(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER));

            HttpRequest.Builder jdkBuilder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8080/test")).GET();
            ProxyHeaderSupport.copyRequestHeadersToJdk(ctx, inbound, jdkBuilder, null);
            java.net.http.HttpHeaders jdkHeaders = jdkBuilder.build().headers();
            assertEquals("keep-me", jdkHeaders.firstValue("X-Business-Header").orElse(null));
            assertTrue(jdkHeaders.firstValue(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER).isEmpty());
            assertTrue(jdkHeaders.firstValue(TlsContextFactory.CLIENT_CERT_CN_HEADER).isEmpty());
            assertTrue(jdkHeaders.firstValue(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER).isEmpty());
            assertTrue(jdkHeaders.firstValue(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER).isEmpty());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private GatewayHttpServer buildGateway(int port, String prefix, String targetUrl, TlsSettings tls) {
        RouteConfig route = new RouteConfig();
        route.setId("mtls-route-" + port);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl(targetUrl);
        return GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routes(List.of(route))
                .routeOverlayPath(tempDir.resolve("overlay-" + port + ".json"))
                .options(GatewayOptions.builder().proxyOutbound("netty").build())
                .tls(tls)
                .build();
    }

    private static HttpServer startCertHeaderEchoUpstream(AtomicInteger hits) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            String subject = exchange.getRequestHeaders().getFirst(TlsContextFactory.CLIENT_CERT_SUBJECT_HEADER);
            String cn = exchange.getRequestHeaders().getFirst(TlsContextFactory.CLIENT_CERT_CN_HEADER);
            String fp = exchange.getRequestHeaders().getFirst(TlsContextFactory.CLIENT_CERT_FINGERPRINT_HEADER);
            String serial = exchange.getRequestHeaders().getFirst(TlsContextFactory.CLIENT_CERT_SERIAL_HEADER);
            String body = "subject=" + subject + "|cn=" + cn + "|fp=" + fp + "|serial=" + serial;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static String formatIdentity(TlsContextFactory.ClientCertIdentity id) {
        if (id == null) {
            return "subject=null|cn=null|fp=null|serial=null";
        }
        return "subject=" + id.subject()
                + "|cn=" + id.commonName()
                + "|fp=" + id.sha256Fingerprint()
                + "|serial=" + id.serialHex();
    }

    private static SSLContext forcePresentClientCertSslContext(Path caPem, TestPemCerts.Material clientIdentity)
            throws Exception {
        java.security.KeyStore trustStore = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        trustStore.load(null, null);
        java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509");
        try (var in = java.nio.file.Files.newInputStream(caPem)) {
            trustStore.setCertificateEntry("ca", cf.generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);

        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(clientIdentity.pkcs12())) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        X509ExtendedKeyManager delegate = (X509ExtendedKeyManager) kmf.getKeyManagers()[0];
        KeyManager forceKm = new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, java.security.Principal[] issuers) {
                return new String[]{"server"};
            }

            @Override
            public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, java.net.Socket socket) {
                return "server";
            }

            @Override
            public String chooseEngineClientAlias(
                    String[] keyType, java.security.Principal[] issuers, javax.net.ssl.SSLEngine engine) {
                return "server";
            }

            @Override
            public String[] getServerAliases(String keyType, java.security.Principal[] issuers) {
                return delegate.getServerAliases(keyType, issuers);
            }

            @Override
            public String chooseServerAlias(String keyType, java.security.Principal[] issuers, java.net.Socket socket) {
                return delegate.chooseServerAlias(keyType, issuers, socket);
            }

            @Override
            public java.security.cert.X509Certificate[] getCertificateChain(String alias) {
                return delegate.getCertificateChain(alias);
            }

            @Override
            public java.security.PrivateKey getPrivateKey(String alias) {
                return delegate.getPrivateKey(alias);
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{forceKm}, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
