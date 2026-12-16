package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 验证 Netty 与 JDK 双出站代理均正确支持插件 URI 重写、响应头改写（含帧定界头保护）与零插件快路径。 */
class ProxyPluginHooksIntegrationTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(strings = {"netty", "jdk"})
    void proxyHonorsRewrittenUriAndResponseHeaderOpsAcrossOutbounds(String outbound) throws Exception {
        HttpServer backend = startEchoBackend();
        int backendPort = backend.getAddress().getPort();

        RouteConfig rewrittenRoute = new RouteConfig();
        rewrittenRoute.setId("rewritten");
        rewrittenRoute.setBusinessPrefix("/api/rewrite");
        rewrittenRoute.setTargetUrl("http://127.0.0.1:" + backendPort);
        rewrittenRoute.setPlugins(Map.of("rewrite-hook", Map.of()));

        RouteConfig plainRoute = new RouteConfig();
        plainRoute.setId("plain");
        plainRoute.setBusinessPrefix("/api/plain");
        plainRoute.setStripPrefix("/api");
        plainRoute.setTargetUrl("http://127.0.0.1:" + backendPort);

        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setEnabled(false);

        int gatewayPort = -1;
        GatewayHttpServer server = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            gatewayPort = freePort();
            server = GatewayHttpServer.builder(gatewayPort)
                    .bindHost("127.0.0.1")
                    .routes(List.of(rewrittenRoute, plainRoute))
                    .filterSettings(filterSettings)
                    .routeOverlayPath(tempDir.resolve("proxy-" + outbound + "-routes.overlay.json"))
                    .adminEnabled(false)
                    .options(GatewayOptions.defaults().toBuilder().proxyOutbound(outbound).build())
                    .registerPlugin("rewrite-hook", 100, cfg -> (ctx, chain) -> {
                        ctx.setRequestHeader("X-Injected-Req", "plugin-ok");
                        ctx.setRequestUri("/v2/backend/items?rewritten=1&src=" + outbound);
                        ctx.addResponseHeaderOp(ResponseHeaderOp.set("X-Plugin-Set", "applied"));
                        ctx.addResponseHeaderOp(ResponseHeaderOp.add("X-Plugin-Multi", "a"));
                        ctx.addResponseHeaderOp(ResponseHeaderOp.add("X-Plugin-Multi", "b"));
                        ctx.addResponseHeaderOp(ResponseHeaderOp.remove("X-Upstream-Secret"));
                        // 尝试破坏帧定界头必须被代理层静默忽略，保障响应完整性。
                        ctx.addResponseHeaderOp(ResponseHeaderOp.set("Content-Length", "999999"));
                        ctx.addResponseHeaderOp(ResponseHeaderOp.set("Transfer-Encoding", "chunked"));
                        return chain.doFilter(ctx);
                    })
                    .build();
            try {
                server.start();
                break;
            } catch (Exception bindErr) {
                server.shutdown();
                if (attempt == 4) {
                    throw bindErr;
                }
            }
        }
        try {
            HttpResponse<String> rewrittenResp = sendGet(
                    "http://127.0.0.1:" + gatewayPort + "/api/rewrite/old?x=1");

            assertEquals(200, rewrittenResp.statusCode());
            assertEquals("uri=/v2/backend/items?rewritten=1&src=" + outbound + ";req=plugin-ok",
                    rewrittenResp.body());
            assertEquals("applied", rewrittenResp.headers().firstValue("X-Plugin-Set").orElse(null));
            assertEquals(List.of("a", "b"), rewrittenResp.headers().allValues("X-Plugin-Multi"));
            assertTrue(rewrittenResp.headers().firstValue("X-Upstream-Secret").isEmpty(),
                    "REMOVE 操作应移除上游指定响应头");
            assertEquals("kept", rewrittenResp.headers().firstValue("X-Upstream-Keep").orElse(null));
            assertFalse("999999".equals(rewrittenResp.headers().firstValue("Content-Length").orElse("")),
                    "代理层不得允许插件篡改 Content-Length 帧头");

            // 零插件路由走零分配快速路径，原始路径与 stripPrefix 行为完全不变
            HttpResponse<String> plainResp = sendGet(
                    "http://127.0.0.1:" + gatewayPort + "/api/plain/hello?k=2");
            assertEquals(200, plainResp.statusCode());
            assertEquals("uri=/plain/hello?k=2;req=none", plainResp.body());
            assertEquals("secret-val", plainResp.headers().firstValue("X-Upstream-Secret").orElse(null));
        } finally {
            server.shutdown();
            backend.stop(0);
        }
    }

    private static HttpResponse<String> sendGet(String url) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        return client.send(
                HttpRequest.newBuilder(URI.create(url))
                        .GET()
                        .timeout(Duration.ofSeconds(5))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpServer startEchoBackend() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String injected = exchange.getRequestHeaders().getFirst("X-Injected-Req");
            String body = "uri=" + exchange.getRequestURI() + ";req=" + (injected == null ? "none" : injected);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            exchange.getResponseHeaders().set("X-Upstream-Secret", "secret-val");
            exchange.getResponseHeaders().set("X-Upstream-Keep", "kept");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return server;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
