package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GlobalAccessLogSettings;
import com.rover.gateway.core.config.GlobalSyncSettings;
import com.rover.gateway.core.logging.AsyncAccessLogWriter;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.sync.ConfigSyncBus;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 端到端验证两项全局启动接线：
 * <ul>
 *   <li>全局异步 {@code AccessLogFilter}（{@code rover.gateway.accessLog.*}）接入 {@code GatewayRuntime}，
 *       自动脱敏敏感头并在 {@code close()} 时排空落盘；未启用时保持零开销；</li>
 *   <li>{@code ConfigSyncBus}（{@code rover.gateway.sync.*}）在 {@code GatewayHttpServer.start()} 自动创建挂载并在
 *       {@code close()} 时优雅卸载与关闭，双实例共享存储自动热同步路由。</li>
 * </ul>
 */
class GatewayGlobalWiringIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void globalAsyncAccessLogWritesRedactedJsonlAndDrainsOnCloseWhileDisabledIsZeroOverhead() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            byte[] body = "ok-from-upstream".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        int upstreamPort = upstream.getAddress().getPort();

        try {
            // 1. 默认关闭时零开销：不创建 AsyncAccessLogWriter
            int defaultPort = allocateFreePort();
            GatewayHttpServer defaultServer = GatewayHttpServer.builder(defaultPort)
                    .bindHost("127.0.0.1")
                    .adminEnabled(false)
                    .routeOverlayPath(tempDir.resolve("default.overlay.json"))
                    .options(GatewayOptions.defaults())
                    .build();
            try {
                assertNull(defaultServer.getRuntime().getAccessLogWriter());
            } finally {
                defaultServer.close();
            }

            // 2. 开启全局异步文件日志：端到端发真实 HTTP 请求并验证脱敏落盘与关闭排空
            Path logFile = tempDir.resolve("logs").resolve("global-access.jsonl");
            GlobalAccessLogSettings accessLog = new GlobalAccessLogSettings(
                    true, "file", logFile.toString(),
                    10, 2, null, true, 1_000L, 1.0d, 1024, 16, 20,
                    List.of("Authorization", "X-Client"),
                    List.of("X-Secret-Token"));

            RouteConfig route = staticRoute("hello", "/api/hello", "http://127.0.0.1:" + upstreamPort);
            int gwPort = allocateFreePort();
            GatewayHttpServer server = GatewayHttpServer.builder(gwPort)
                    .bindHost("127.0.0.1")
                    .adminEnabled(false)
                    .routes(List.of(route))
                    .routeOverlayPath(tempDir.resolve("accesslog.overlay.json"))
                    .options(GatewayOptions.builder().accessLogSettings(accessLog).build())
                    .build();

            AsyncAccessLogWriter writer = server.getRuntime().getAccessLogWriter();
            assertNotNull(writer, "启用全局 accessLog 时 GatewayRuntime 必须托管 AsyncAccessLogWriter");
            assertTrue(writer.isWorkerAlive());

            server.start();
            try {
                HttpClient client = HttpClient.newHttpClient();
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gwPort + "/api/hello/world"))
                        .header("Authorization", "Bearer top-secret-jwt")
                        .header("X-Client", "wiring-test")
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, resp.statusCode());
                assertEquals("ok-from-upstream", resp.body());
            } finally {
                server.close();
            }

            assertFalse(writer.isWorkerAlive(), "GatewayHttpServer.close() 必须优雅排空并停止异步日志线程");
            assertTrue(Files.exists(logFile), "全局异步访问日志文件应已落盘");
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            assertEquals(1, lines.size());
            assertFalse(lines.get(0).contains("top-secret-jwt"), "Authorization 原文不得泄露");
            Map<String, Object> record = JsonCodec.parseObjectMap(lines.get(0));
            assertEquals("/api/hello/world", record.get("path"));
            assertEquals(200, record.get("status"));
            assertEquals("hello", record.get("routeId"));
            Map<String, Object> headers = (Map<String, Object>) record.get("headers");
            assertEquals("[REDACTED]", headers.get("Authorization"));
            assertEquals("wiring-test", headers.get("X-Client"));
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void gatewayHttpServerWiresConfigSyncBusOnStartSyncsRoutesAcrossNodesAndDetachesOnClose() throws Exception {
        Path sharedOverlay = tempDir.resolve("cluster-routes.overlay.json");
        RouteConfig initial = staticRoute("orders", "/api/orders", "http://127.0.0.1:18081");

        GlobalSyncSettings syncA = new GlobalSyncSettings(
                true, "polling", "gw-node-a", null,
                "127.0.0.1", 6379, null, 0, null, "", "", 40L);
        GlobalSyncSettings syncB = new GlobalSyncSettings(
                true, "polling", "gw-node-b", null,
                "127.0.0.1", 6379, null, 0, null, "", "", 40L);

        GatewayHttpServer serverA = GatewayHttpServer.builder(allocateFreePort())
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routes(List.of(initial))
                .routeOverlayPath(sharedOverlay)
                .options(GatewayOptions.builder().syncSettings(syncA).build())
                .build();
        GatewayHttpServer serverB = GatewayHttpServer.builder(allocateFreePort())
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routes(List.of(initial))
                .routeOverlayPath(sharedOverlay)
                .options(GatewayOptions.builder().syncSettings(syncB).build())
                .build();

        ConfigSyncBus busA = null;
        ConfigSyncBus busB = null;
        try {
            serverA.start();
            serverB.start();

            busA = serverA.getConfigSyncBus();
            busB = serverB.getConfigSyncBus();
            assertNotNull(busA);
            assertNotNull(busB);
            assertSame(busA, serverA.getRuntime().getRouteTable().getConfigSyncBus());
            assertSame(busB, serverB.getRuntime().getRouteTable().getConfigSyncBus());
            assertEquals("gw-node-a", busA.nodeId());
            assertEquals("gw-node-b", busB.nodeId());

            // 节点 A 热更新新增路由 -> 节点 B 通过自动挂载的 ConfigSyncBus 感知并热切换
            serverA.getRuntime().addOrReplaceRoute(
                    0, "op-sync-1", staticRoute("payments", "/api/payments", "http://127.0.0.1:18082"));

            assertTrue(awaitCondition(() -> serverB.getRuntime().getRevision() == 1, 3_000L),
                    "节点 B 应通过启动自动挂载的 ConfigSyncBus 热同步到版本 1");
            assertNotNull(serverB.getRuntime().getRouteMatcher().match("/api/payments/pay"));
        } finally {
            serverA.close();
            serverB.close();
        }

        assertNull(serverA.getConfigSyncBus());
        assertNull(serverB.getConfigSyncBus());
        assertNull(serverA.getRuntime().getRouteTable().getConfigSyncBus());
        assertNull(serverB.getRuntime().getRouteTable().getConfigSyncBus());
        assertFalse(busA.isRunning());
        assertFalse(busB.isRunning());
    }

    private static RouteConfig staticRoute(String id, String prefix, String targetUrl) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl(targetUrl);
        return route;
    }

    private static int allocateFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(15L);
        }
        return condition.getAsBoolean();
    }
}
