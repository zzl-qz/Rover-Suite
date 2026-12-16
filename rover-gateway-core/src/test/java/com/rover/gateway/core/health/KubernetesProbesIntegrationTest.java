package com.rover.gateway.core.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.config.RuntimeConfigOverlayStore;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigApplier;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.rover.gateway.core.server.GatewayHttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证真实 GatewayHttpServer 下的 Kubernetes /healthz、/readyz 探针与优雅摘流（beginDrain）行为。 */
class KubernetesProbesIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void healthzAndReadyzRespondWithoutAdminTokenAndFlipReadyzTo503OnDrain() throws Exception {
        int port = findFreePort();
        GatewayHttpServer server = GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .adminToken("secret-admin-token-for-test")
                .adminEnabled(true)
                .routeOverlayPath(tempDir.resolve("probes-routes.json"))
                .build();

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        server.start();
        try {
            GatewayRuntime runtime = server.getRuntime();
            assertTrue(runtime.isLive());
            assertTrue(runtime.isReady());

            // 1. 正常状态：不带任何 admin token，/healthz -> 200 UP，/readyz -> 200 READY
            HttpResponse<String> healthz = get(client, port, "/healthz");
            assertEquals(200, healthz.statusCode());
            assertEquals("{\"status\":\"UP\"}", healthz.body());
            assertTrue(healthz.headers().firstValue("Content-Type").orElse("").contains("application/json"));

            HttpResponse<String> readyz = get(client, port, "/readyz");
            assertEquals(200, readyz.statusCode());
            assertEquals("{\"status\":\"READY\"}", readyz.body());
            assertTrue(readyz.headers().firstValue("Content-Type").orElse("").contains("application/json"));

            // 带 query 参数的探针同样应正常匹配
            HttpResponse<String> healthzQuery = get(client, port, "/healthz?verbose=1");
            assertEquals(200, healthzQuery.statusCode());
            assertEquals("{\"status\":\"UP\"}", healthzQuery.body());

            // 2. 触发优雅摘流：/healthz 依然保持 200 UP，/readyz 立刻翻转为 503 DRAINING
            runtime.beginDrain();
            assertTrue(runtime.isLive(), "摘流阶段 liveness 必须仍为 true，避免 kubelet 重启容器");
            assertFalse(runtime.isReady(), "摘流阶段 readiness 必须立刻变为 false");

            HttpResponse<String> healthzDraining = get(client, port, "/healthz");
            assertEquals(200, healthzDraining.statusCode());
            assertEquals("{\"status\":\"UP\"}", healthzDraining.body());

            HttpResponse<String> readyzDraining = get(client, port, "/readyz");
            assertEquals(503, readyzDraining.statusCode());
            assertEquals("{\"status\":\"DRAINING\"}", readyzDraining.body());
            assertTrue(readyzDraining.headers().firstValue("Content-Type").orElse("").contains("application/json"));

            // 3. 同一 HTTP/1.1 Keep-Alive 连接上连续探测多次均应稳定返回
            for (int i = 0; i < 3; i++) {
                assertEquals(200, get(client, port, "/healthz").statusCode());
                assertEquals(503, get(client, port, "/readyz").statusCode());
            }
        } finally {
            server.shutdown();
        }

        // shutdown 后 runtime.close() 应使 isLive / isReady 均为 false
        assertFalse(server.getRuntime().isLive());
        assertFalse(server.getRuntime().isReady());
    }

    @Test
    void probesWorkWhenAdminApiIsDisabled() throws Exception {
        int port = findFreePort();
        GatewayHttpServer server = GatewayHttpServer.builder(port)
                .bindHost("127.0.0.1")
                .adminEnabled(false)
                .routeOverlayPath(tempDir.resolve("probes-no-admin.json"))
                .build();

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        server.start();
        try {
            assertEquals(200, get(client, port, "/healthz").statusCode());
            assertEquals(200, get(client, port, "/readyz").statusCode());
            server.getRuntime().beginDrain();
            assertEquals(200, get(client, port, "/healthz").statusCode());
            assertEquals(503, get(client, port, "/readyz").statusCode());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void runtimeWiresActiveHealthCheckerLifecycleAndDrainsOnClose() throws Exception {
        ServerSocket upstream = new ServerSocket();
        upstream.setReuseAddress(true);
        upstream.bind(new InetSocketAddress("127.0.0.1", 0));
        int upstreamPort = upstream.getLocalPort();
        String hostPort = "127.0.0.1:" + upstreamPort;

        RouteConfig route = new RouteConfig();
        route.setId("rt-health");
        route.setBusinessPrefix("/api/rt");
        route.setTargetUrl("http://" + hostPort);

        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .type(HealthCheckSettings.Type.TCP)
                .intervalMillis(100L)
                .timeoutMillis(200)
                .unhealthyThreshold(2)
                .healthyThreshold(2)
                .build();

        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager(
                new GatewayRuntimeConfigApplier(),
                new RuntimeConfigOverlayStore(tempDir.resolve("cfg-overlay.json")));
        GatewayRuntime runtime = new GatewayRuntime(
                0,
                List.of(route),
                1_000,
                3_000,
                new FilterSettings(),
                DiscoverySettings.staticDefaults(),
                null,
                configManager,
                null,
                new RouteOverlayStore(tempDir.resolve("rt-routes.json")),
                GatewayOptions.defaults(),
                settings);
        try {
            assertNotNull(runtime.getHealthTracker());
            assertTrue(runtime.getActiveHealthChecker().isRunning());
            assertTrue(runtime.isLive());
            assertTrue(runtime.isReady());

            // 停掉上游后，GatewayRuntime 内置主动健康检查应自动探测到并更新 healthTracker
            upstream.close();
            long deadline = System.currentTimeMillis() + 3_000L;
            while (System.currentTimeMillis() < deadline && runtime.getHealthTracker().isHealthy(hostPort)) {
                Thread.sleep(25L);
            }
            assertFalse(runtime.getHealthTracker().isHealthy(hostPort),
                    "GatewayRuntime 托管的 ActiveHealthChecker 应自动发现并摘除宕机上游");
        } finally {
            runtime.close();
            try {
                upstream.close();
            } catch (IOException ignored) {
                // ignore
            }
        }

        assertFalse(runtime.isReady(), "close() 必须先触发摘流，isReady 应为 false");
        assertFalse(runtime.isLive(), "close() 后 isLive 应为 false");
        assertFalse(runtime.getActiveHealthChecker().isRunning(), "close() 必须关闭 ActiveHealthChecker");
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
