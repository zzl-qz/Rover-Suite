package com.rover.gateway.core.tls;

import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.health.ActiveHealthChecker;
import com.rover.gateway.core.health.HealthCheckSettings;
import com.rover.gateway.core.health.InstanceHealthTracker;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslContext;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端集成测试：验证入站 HTTPS (HTTP/1.1)、入站 HTTP/2 (ALPN h2)、多域名 SNI + 零停机热重载、
 * 以及 Netty 出站 HTTPS/WSS 真实代理链路。
 */
class TlsAndHttp2IntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void inboundHttpsHttp1AndHttp2AlpnEndToEnd() throws Exception {
        TestPemCerts.Material cert = TestPemCerts.generate(
                tempDir, "gateway", "localhost", "dns:localhost,ip:127.0.0.1");
        HttpServer upstream = startPlainHttpUpstream();
        int gwPort = freePort();
        GatewayHttpServer gateway = buildGateway(gwPort, "/api", "http://127.0.0.1:" + upstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(true)
                        .certPath(cert.certPem())
                        .keyPath(cert.keyPem())
                        .http2Enabled(true)
                        .build());
        try {
            gateway.start();
            SSLContext clientSsl = TestPemCerts.trustSslContext(List.of(cert.certPem()));

            // 1. Inbound HTTPS over HTTP/1.1 (GET + POST)
            HttpClient h1Client = HttpClient.newBuilder()
                    .sslContext(clientSsl)
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> h1Get = h1Client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/ping"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h1Get.statusCode());
            assertEquals(HttpClient.Version.HTTP_1_1, h1Get.version());
            assertEquals("GET:/api/ping:", h1Get.body());

            HttpResponse<String> h1Post = h1Client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/echo"))
                            .POST(HttpRequest.BodyPublishers.ofString("hello-h1"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h1Post.statusCode());
            assertEquals(HttpClient.Version.HTTP_1_1, h1Post.version());
            assertEquals("POST:/api/echo:hello-h1", h1Post.body());

            // 2. Inbound HTTPS over HTTP/2 (ALPN h2) + concurrent multiplexed streams
            HttpClient h2Client = HttpClient.newBuilder()
                    .sslContext(clientSsl)
                    .version(HttpClient.Version.HTTP_2)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpResponse<String> h2Get = h2Client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/h2-get"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h2Get.statusCode());
            assertEquals(HttpClient.Version.HTTP_2, h2Get.version());
            assertEquals("GET:/api/h2-get:", h2Get.body());

            HttpResponse<String> h2Post = h2Client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/h2-post"))
                            .POST(HttpRequest.BodyPublishers.ofString("hello-h2-payload"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h2Post.statusCode());
            assertEquals(HttpClient.Version.HTTP_2, h2Post.version());
            assertEquals("POST:/api/h2-post:hello-h2-payload", h2Post.body());

            CompletableFuture<HttpResponse<String>> m1 = h2Client.sendAsync(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/mux-1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            CompletableFuture<HttpResponse<String>> m2 = h2Client.sendAsync(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + gwPort + "/api/mux-2")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(HttpClient.Version.HTTP_2, m1.get(5, TimeUnit.SECONDS).version());
            assertEquals("GET:/api/mux-1:", m1.get().body());
            assertEquals(HttpClient.Version.HTTP_2, m2.get(5, TimeUnit.SECONDS).version());
            assertEquals("GET:/api/mux-2:", m2.get().body());
        } finally {
            gateway.shutdown();
            upstream.stop(0);
        }
    }

    @Test
    void multiDomainSniSelectionAndZeroDowntimeHotReload() throws Exception {
        TestPemCerts.Material defaultCert = TestPemCerts.generate(
                tempDir, "default", "default.local", "dns:default.local");
        TestPemCerts.Material alphaV1 = TestPemCerts.generate(
                tempDir, "alpha-v1", "alpha.local", "dns:alpha.local");
        TestPemCerts.Material betaCert = TestPemCerts.generate(
                tempDir, "beta", "beta.local", "dns:beta.local");
        TestPemCerts.Material wildCert = TestPemCerts.generate(
                tempDir, "wild", "*.wild.local", "dns:*.wild.local");
        TestPemCerts.Material alphaV2 = TestPemCerts.generate(
                tempDir, "alpha-v2", "alpha-reloaded.local", "dns:alpha.local");

        int gwPort = freePort();
        TlsSettings initial = TlsSettings.builder()
                .enabled(true)
                .certPath(defaultCert.certPem())
                .keyPath(defaultCert.keyPem())
                .addSniCert("alpha.local", alphaV1.toCertPair())
                .addSniCert("beta.local", betaCert.toCertPair())
                .addSniCert("*.wild.local", wildCert.toCertPair())
                .build();
        GatewayHttpServer gateway = buildGateway(gwPort, "/api", "http://127.0.0.1:1", initial);
        try {
            gateway.start();
            SSLContext trustAll = TestPemCerts.trustSslContext(List.of(
                    defaultCert.certPem(), alphaV1.certPem(), betaCert.certPem(), wildCert.certPem(), alphaV2.certPem()));

            assertSubjectContains(trustAll, gwPort, "alpha.local", "CN=alpha.local");
            assertSubjectContains(trustAll, gwPort, "beta.local", "CN=beta.local");
            assertSubjectContains(trustAll, gwPort, "svc.wild.local", "CN=*.wild.local");
            assertSubjectContains(trustAll, gwPort, "unknown.local", "CN=default.local");

            // Live hot-reload with zero restart
            TlsSettings reloaded = initial.toBuilder()
                    .addSniCert("alpha.local", alphaV2.toCertPair())
                    .build();
            gateway.reloadTls(reloaded);

            assertSubjectContains(trustAll, gwPort, "alpha.local", "CN=alpha-reloaded.local");
            assertSubjectContains(trustAll, gwPort, "beta.local", "CN=beta.local");

            // Invalid reload must fail atomically without breaking live certs
            TlsSettings broken = reloaded.toBuilder()
                    .addSniCert("alpha.local", TlsSettings.CertPair.of(
                            tempDir.resolve("missing.crt"), tempDir.resolve("missing.key")))
                    .build();
            assertThrows(IllegalArgumentException.class, () -> gateway.reloadTls(broken));
            assertSubjectContains(trustAll, gwPort, "alpha.local", "CN=alpha-reloaded.local");
        } finally {
            gateway.shutdown();
        }
    }

    @Test
    void nettyOutboundHttpsWithCustomCaAndInsecureSkipVerify() throws Exception {
        TestPemCerts.Material upstreamCert = TestPemCerts.generate(
                tempDir, "upstream-tls", "127.0.0.1", "ip:127.0.0.1,dns:localhost");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer tlsUpstream = startHttpsUpstream(upstreamCert, hits);
        String targetUrl = "https://127.0.0.1:" + tlsUpstream.getAddress().getPort();

        int trustedGwPort = freePort();
        GatewayHttpServer trustedGateway = buildGateway(
                trustedGwPort,
                "/secure",
                targetUrl,
                TlsSettings.builder()
                        .enabled(false)
                        .outboundTrustCertPath(upstreamCert.certPem())
                        .build());

        int untrustedGwPort = freePort();
        GatewayHttpServer untrustedGateway = buildGateway(
                untrustedGwPort,
                "/secure",
                targetUrl,
                TlsSettings.disabled());

        int skipVerifyGwPort = freePort();
        TestPemCerts.Material wrongHostCert = TestPemCerts.generate(
                tempDir, "wrong-host", "other.invalid", "dns:other.invalid");
        HttpsServer wrongHostUpstream = startHttpsUpstream(wrongHostCert, new AtomicInteger());
        GatewayHttpServer skipVerifyGateway = buildGateway(
                skipVerifyGwPort,
                "/secure",
                "https://127.0.0.1:" + wrongHostUpstream.getAddress().getPort(),
                TlsSettings.builder()
                        .enabled(false)
                        .outboundInsecureSkipVerify(true)
                        .build());

        try {
            trustedGateway.start();
            untrustedGateway.start();
            skipVerifyGateway.start();

            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            // 1. Custom CA trust + RFC 2818 hostname verification (two calls to verify keep-alive TLS pool reuse)
            HttpResponse<String> r1 = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + trustedGwPort + "/secure/first"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r1.statusCode());
            assertEquals("tls-upstream:/secure/first", r1.body());

            HttpResponse<String> r2 = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + trustedGwPort + "/secure/second"))
                            .POST(HttpRequest.BodyPublishers.ofString("body-2")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r2.statusCode());
            assertEquals("tls-upstream:/secure/second:body-2", r2.body());
            assertEquals(2, hits.get());

            // 2. Untrusted self-signed cert fails TLS verification -> 502 Bad Gateway
            HttpResponse<String> rejected = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + untrustedGwPort + "/secure/fail"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(502, rejected.statusCode());

            // 3. Explicit outboundInsecureSkipVerify=true succeeds against mismatched self-signed cert
            HttpResponse<String> skipped = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + skipVerifyGwPort + "/secure/dev"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, skipped.statusCode());
            assertEquals("tls-upstream:/secure/dev", skipped.body());
        } finally {
            trustedGateway.shutdown();
            untrustedGateway.shutdown();
            skipVerifyGateway.shutdown();
            tlsUpstream.stop(0);
            wrongHostUpstream.stop(0);
        }
    }

    @Test
    void nettyOutboundWssUpstreamEchoEndToEnd() throws Exception {
        TestPemCerts.Material wsCert = TestPemCerts.generate(
                tempDir, "wss-upstream", "127.0.0.1", "ip:127.0.0.1,dns:localhost");
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(1);
        Channel wsServerChannel = null;
        GatewayHttpServer gateway = null;
        try {
            SslContext wsSsl = TlsContextFactory.buildServerContext(
                    wsCert.certPem().toString(), wsCert.keyPem().toString(), null, false, TlsSettings.DEFAULT_PROTOCOLS);
            wsServerChannel = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(wsSsl.newHandler(ch.alloc()))
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(65536))
                                    .addLast(new WebSocketServerProtocolHandler("/rt/ws"))
                                    .addLast(new SimpleChannelInboundHandler<TextWebSocketFrame>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame msg) {
                                            ctx.writeAndFlush(new TextWebSocketFrame("wss-echo:" + msg.text()));
                                        }
                                    });
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
            int wsPort = ((InetSocketAddress) wsServerChannel.localAddress()).getPort();
            int gwPort = freePort();

            gateway = buildGateway(
                    gwPort,
                    "/rt",
                    "https://127.0.0.1:" + wsPort,
                    TlsSettings.builder()
                            .enabled(false)
                            .outboundTrustCertPath(wsCert.certPem())
                            .build());
            gateway.start();

            CompletableFuture<String> received = new CompletableFuture<>();
            WebSocket ws = HttpClient.newHttpClient()
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create("ws://127.0.0.1:" + gwPort + "/rt/ws"), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            received.complete(data.toString());
                            return CompletableFuture.completedFuture(null);
                        }
                    })
                    .get(5, TimeUnit.SECONDS);
            ws.sendText("hello-wss", true).get(5, TimeUnit.SECONDS);
            assertEquals("wss-echo:hello-wss", received.get(5, TimeUnit.SECONDS));
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
        } finally {
            if (gateway != null) {
                gateway.shutdown();
            }
            if (wsServerChannel != null) {
                wsServerChannel.close().syncUninterruptibly();
            }
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @Test
    void routeValidatorAllowsHttpsForNettyOutbound() {
        assertTrue(GatewaySystemProperties.allowsHttpsUpstream("netty"));
        assertTrue(GatewaySystemProperties.allowsHttpsUpstream("jdk"));

        RouteValidator validator = new RouteValidator(DiscoveryType.STATIC, "netty");
        RouteConfig httpsRoute = new RouteConfig();
        httpsRoute.setId("tls-route");
        httpsRoute.setBusinessPrefix("/secure");
        httpsRoute.setTargetUrl("https://api.example.com:8443");
        List<RouteConfig> validated = validator.normalizeAndValidate(List.of(httpsRoute));
        assertEquals(1, validated.size());
        assertEquals("https://api.example.com:8443", validated.get(0).getTargetUrl());

        RouteConfig badScheme = new RouteConfig();
        badScheme.setBusinessPrefix("/bad");
        badScheme.setTargetUrl("ftp://files.example.com");
        assertThrows(IllegalArgumentException.class, () -> validator.normalizeAndValidate(List.of(badScheme)));
    }

    @Test
    void activeHealthCheckerHonorsCustomOutboundTrustCertAndSkipVerify() throws Exception {
        TestPemCerts.Material cert = TestPemCerts.generate(
                tempDir, "hc-https", "127.0.0.1", "ip:127.0.0.1,dns:localhost");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer upstream = startHttpsUpstream(cert, hits);
        try {
            ServiceInstance instance = new ServiceInstance();
            instance.setServiceName("secure-svc");
            instance.setHost("127.0.0.1");
            instance.setPort(upstream.getAddress().getPort());
            instance.setMetadata(Map.of("scheme", "https"));
            HealthCheckSettings hc = HealthCheckSettings.builder()
                    .enabled(true)
                    .type(HealthCheckSettings.Type.HTTP)
                    .httpPath("/health")
                    .timeoutMillis(2_000)
                    .unhealthyThreshold(1)
                    .healthyThreshold(1)
                    .build();
            String hostPort = "127.0.0.1:" + upstream.getAddress().getPort();

            InstanceHealthTracker trustedTracker = new InstanceHealthTracker(hc);
            OutboundTlsSupport.Holder trustedHolder = OutboundTlsSupport.createHolder(
                    TlsSettings.builder().outboundTrustCertPath(cert.certPem()).build());
            try (ActiveHealthChecker trustedChecker = OutboundTlsSupport.withHolder(
                    trustedHolder, () -> new ActiveHealthChecker(hc, trustedTracker, () -> List.of(instance)))) {
                trustedChecker.probeOnce();
                assertTrue(trustedTracker.isHealthy(hostPort));
            }

            InstanceHealthTracker untrustedTracker = new InstanceHealthTracker(hc);
            OutboundTlsSupport.Holder untrustedHolder = OutboundTlsSupport.createHolder(TlsSettings.disabled());
            try (ActiveHealthChecker untrustedChecker = OutboundTlsSupport.withHolder(
                    untrustedHolder, () -> new ActiveHealthChecker(hc, untrustedTracker, () -> List.of(instance)))) {
                untrustedChecker.probeOnce();
                assertFalse(untrustedTracker.isHealthy(hostPort));
            }

            InstanceHealthTracker skipTracker = new InstanceHealthTracker(hc);
            OutboundTlsSupport.Holder skipHolder = OutboundTlsSupport.createHolder(
                    TlsSettings.builder().outboundInsecureSkipVerify(true).build());
            try (ActiveHealthChecker skipChecker = OutboundTlsSupport.withHolder(
                    skipHolder, () -> new ActiveHealthChecker(hc, skipTracker, () -> List.of(instance)))) {
                skipChecker.probeOnce();
                assertTrue(skipTracker.isHealthy(hostPort));
            }
            assertEquals(2, hits.get());
        } finally {
            upstream.stop(0);
        }
    }

    private GatewayHttpServer buildGateway(int port, String prefix, String targetUrl, TlsSettings tls) {
        RouteConfig route = new RouteConfig();
        route.setId("route-" + port);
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

    private static void assertSubjectContains(SSLContext sslContext, int port, String sniHost, String expected)
            throws Exception {
        String actual = handshakePeerSubject(sslContext, port, sniHost);
        assertTrue(actual.contains(expected),
                "SNI=" + sniHost + " expected subject containing '" + expected + "' but was '" + actual + "'");
    }

    private static String handshakePeerSubject(SSLContext sslContext, int port, String sniHost) throws Exception {
        try (SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", port)) {
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(List.of(new SNIHostName(sniHost)));
            socket.setSSLParameters(params);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            X509Certificate leaf = (X509Certificate) socket.getSession().getPeerCertificates()[0];
            socket.getSession().invalidate();
            return leaf.getSubjectX500Principal().getName();
        }
    }

    private static HttpServer startPlainHttpUpstream() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp = exchange.getRequestMethod() + ":" + exchange.getRequestURI().getPath() + ":" + reqBody;
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static HttpsServer startHttpsUpstream(TestPemCerts.Material cert, AtomicInteger hits) throws Exception {
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(TestPemCerts.serverSslContext(cert)));
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp = reqBody.isEmpty()
                    ? "tls-upstream:" + exchange.getRequestURI().getPath()
                    : "tls-upstream:" + exchange.getRequestURI().getPath() + ":" + reqBody;
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
