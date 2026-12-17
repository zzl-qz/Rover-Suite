package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.tls.TlsContextFactory;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelOption;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.unix.UnixChannelOption;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 {@link GatewayHttpServer} 的 Epoll/KQueue {@code SO_REUSEPORT} & {@code TCP_FASTOPEN}
 * 传输层选项安全装配，以及 {@code /_manage/status} 的 BoringSSL/Transport/GC 原生诊断字段。
 */
class GatewayHttpServerTransportOptionsTest {

    @Test
    void applyNativeServerOptionsSetsPlatformSpecificOptionsAndSkipsOnNio() {
        GatewayOptions enabled = GatewayOptions.builder()
                .reusePort(true)
                .tcpFastOpen(256)
                .build();

        ServerBootstrap epollBootstrap = new ServerBootstrap();
        GatewayHttpServer.applyNativeServerOptions(epollBootstrap, IoTransport.EPOLL, enabled);
        Map<ChannelOption<?>, Object> epollOpts = epollBootstrap.config().options();
        assertEquals(Boolean.TRUE, epollOpts.get(EpollChannelOption.SO_REUSEPORT));
        assertEquals(256, epollOpts.get(ChannelOption.TCP_FASTOPEN));

        ServerBootstrap kqueueBootstrap = new ServerBootstrap();
        GatewayHttpServer.applyNativeServerOptions(kqueueBootstrap, IoTransport.KQUEUE, enabled);
        Map<ChannelOption<?>, Object> kqueueOpts = kqueueBootstrap.config().options();
        assertEquals(Boolean.TRUE, kqueueOpts.get(UnixChannelOption.SO_REUSEPORT));
        assertEquals(256, kqueueOpts.get(ChannelOption.TCP_FASTOPEN));

        ServerBootstrap nioBootstrap = new ServerBootstrap();
        GatewayHttpServer.applyNativeServerOptions(nioBootstrap, IoTransport.NIO, enabled);
        Map<ChannelOption<?>, Object> nioOpts = nioBootstrap.config().options();
        assertNull(nioOpts.get(UnixChannelOption.SO_REUSEPORT));
        assertNull(nioOpts.get(ChannelOption.TCP_FASTOPEN));

        ServerBootstrap disabledBootstrap = new ServerBootstrap();
        GatewayHttpServer.applyNativeServerOptions(disabledBootstrap, IoTransport.EPOLL, GatewayOptions.defaults());
        assertTrue(disabledBootstrap.config().options().isEmpty());
    }

    @Test
    void manageStatusExposesNativeSslProviderTransportReusePortTcpFastOpenAndGc(@TempDir Path tempDir)
            throws Exception {
        int port = freePort();
        GatewayOptions options = GatewayOptions.builder()
                .ioTransport("auto")
                .reusePort(true)
                .tcpFastOpen(256)
                .build();
        GatewayHttpServer server = GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .options(options)
                .routeOverlayPath(tempDir.resolve("routes.overlay.json"))
                .build();
        server.start();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/_manage/status"))
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, resp.statusCode());
            Map<String, Object> body = JsonCodec.parseObjectMap(resp.body());
            assertEquals(Boolean.TRUE, body.get("up"));
            assertEquals(TlsContextFactory.activeSslProviderName(), body.get("sslProvider"));
            assertEquals(TlsContextFactory.isOpenSslAvailable(), body.get("openSslAvailable"));
            assertEquals("OPENSSL", body.get("sslProvider"), "内置 tcnative-boringssl 环境下应启用 OPENSSL");
            assertEquals(Boolean.TRUE, body.get("openSslAvailable"));
            assertEquals(IoTransport.resolve("auto").name(), body.get("ioTransport"));
            assertEquals(Boolean.TRUE, body.get("reusePort"));
            assertEquals(256, ((Number) body.get("tcpFastOpen")).intValue());

            Object gcRaw = body.get("gcCollectors");
            assertNotNull(gcRaw);
            assertTrue(gcRaw instanceof List<?>);
            assertFalse(((List<?>) gcRaw).isEmpty(), "gcCollectors 应至少包含当前 JVM 活跃 GC 收集器名称");
        } finally {
            server.shutdown();
        }
    }

    @Test
    void nioTransportStartsCleanlyWhenReusePortAndTcpFastOpenConfigured(@TempDir Path tempDir) throws Exception {
        int port = freePort();
        GatewayOptions options = GatewayOptions.builder()
                .ioTransport("nio")
                .reusePort(true)
                .tcpFastOpen(128)
                .build();
        GatewayHttpServer server = GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .options(options)
                .routeOverlayPath(tempDir.resolve("nio.routes.overlay.json"))
                .build();
        server.start();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/_manage/status"))
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, resp.statusCode());
            Map<String, Object> body = JsonCodec.parseObjectMap(resp.body());
            assertEquals("NIO", body.get("ioTransport"));
            assertEquals(Boolean.TRUE, body.get("reusePort"));
            assertEquals(128, ((Number) body.get("tcpFastOpen")).intValue());
        } finally {
            server.shutdown();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
