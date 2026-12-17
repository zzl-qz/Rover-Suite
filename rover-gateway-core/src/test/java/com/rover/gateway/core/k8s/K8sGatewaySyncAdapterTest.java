package com.rover.gateway.core.k8s;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.route.RouteConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link K8sGatewaySyncAdapter} 端到端集成测试：使用本地内嵌真实 HTTP Server 模拟 Kubernetes API Server，
 * 验证 List + NDJSON Watch 增量流（ADDED / MODIFIED / DELETED / BOOKMARK）、410 Gone 自动全量重同步、
 * ServiceAccount Token 文件认证与优雅 {@code close()}。
 */
class K8sGatewaySyncAdapterTest {

    @TempDir
    Path tempDir;

    @Test
    void watchesIngressAndHttpRouteLifecycleAndHandles410GoneResync() throws Exception {
        String expectedToken = "sa-projected-token-xyz";
        Path tokenFile = tempDir.resolve("token");
        Files.writeString(tokenFile, expectedToken + "\n", StandardCharsets.UTF_8);

        AtomicInteger ingressListCount = new AtomicInteger();
        AtomicInteger ingressWatchCount = new AtomicInteger();
        AtomicInteger httpRouteListCount = new AtomicInteger();
        AtomicInteger httpRouteWatchCount = new AtomicInteger();
        List<String> observedAuthHeaders = new CopyOnWriteArrayList<>();
        BlockingQueue<String> ingressWatchQueue = new LinkedBlockingQueue<>();
        BlockingQueue<String> httpRouteWatchQueue = new LinkedBlockingQueue<>();
        CountDownLatch secondIngressWatchStarted = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        // Ingress endpoint: List -> Watch #1 (ADDED + MODIFIED + 410 ERROR) -> List #2 -> Watch #2 (DELETED)
        server.createContext("/apis/networking.k8s.io/v1/namespaces/prod/ingresses", exchange -> {
            observedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String query = exchange.getRequestURI().getQuery();
            boolean isWatch = query != null && query.contains("watch=true");
            if (!isWatch) {
                int listSeq = ingressListCount.incrementAndGet();
                String body = listSeq == 1
                        ? ingressListJson("10", List.of(ingressItem("shop", "10", "/shop", "shop-v1", 8080, 100)))
                        : ingressListJson("20", List.of(
                                ingressItem("shop", "20", "/shop", "shop-v2", 8080, 150),
                                ingressItem("resynced", "20", "/resynced", "resync-svc", 9090, 50)));
                respondJson(exchange, 200, body);
                return;
            }
            int watchSeq = ingressWatchCount.incrementAndGet();
            if (watchSeq == 2) {
                secondIngressWatchStarted.countDown();
            }
            streamNdjson(exchange, ingressWatchQueue);
        });

        // HTTPRoute endpoint: List -> Watch #1 (HTTP 410 Gone) -> List #2 -> Watch #2 (ADDED + DELETED)
        server.createContext("/apis/gateway.networking.k8s.io/v1/namespaces/prod/httproutes", exchange -> {
            observedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String query = exchange.getRequestURI().getQuery();
            boolean isWatch = query != null && query.contains("watch=true");
            if (!isWatch) {
                int listSeq = httpRouteListCount.incrementAndGet();
                String body = listSeq == 1
                        ? httpRouteListJson("100", List.of())
                        : httpRouteListJson("110", List.of(httpRouteItem("canary-api", "110", 80, 20)));
                respondJson(exchange, 200, body);
                return;
            }
            int watchSeq = httpRouteWatchCount.incrementAndGet();
            if (watchSeq == 1) {
                // 首次 Watch 直接返回 HTTP 410 Gone，验证立即全量 List 重同步
                respondJson(exchange, 410, "{\"kind\":\"Status\",\"code\":410,\"reason\":\"Expired\"}");
                return;
            }
            streamNdjson(exchange, httpRouteWatchQueue);
        });

        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        AtomicReference<List<RouteConfig>> latestSnapshot = new AtomicReference<>(List.of());

        K8sSyncSettings settings = K8sSyncSettings.builder()
                .apiServerUrl(baseUrl)
                .tokenFilePath(tokenFile)
                .namespace("prod")
                .ingressClassName("rover")
                .watchIngress(true)
                .watchHttpRoute(true)
                .initialBackoffMillis(50)
                .maxBackoffMillis(200)
                .build();

        try (K8sGatewaySyncAdapter adapter = new K8sGatewaySyncAdapter(settings, latestSnapshot::set)) {
            adapter.start();

            // 1. 等待初始 List + HTTPRoute 的 HTTP 410 重同步完成
            awaitCondition(() -> hasRouteId(latestSnapshot.get(), "k8s-ingress-prod-shop-r0-p0")
                    && hasRouteId(latestSnapshot.get(), "k8s-httproute-prod-canary-api-r0-m0"), 5_000);

            RouteConfig canary = findRoute(latestSnapshot.get(), "k8s-httproute-prod-canary-api-r0-m0");
            assertNotNull(canary);
            assertEquals(List.of(
                    "http://orders-v1.prod.svc.cluster.local:8080|80",
                    "http://orders-v2.prod.svc.cluster.local:8080|20"), canary.getTargetUrls());
            assertEquals("header", canary.getConditions().get(0).source());
            assertEquals("X-Canary", canary.getConditions().get(0).name());

            // 2. 通过 Ingress Watch 推送 ADDED + BOOKMARK + MODIFIED
            ingressWatchQueue.offer(watchEvent("ADDED",
                    ingressItem("billing", "11", "/billing", "billing-svc", 8088, 90)));
            ingressWatchQueue.offer("{\"type\":\"BOOKMARK\",\"object\":{\"metadata\":{\"resourceVersion\":\"12\"}}}");
            awaitCondition(() -> hasRouteId(latestSnapshot.get(), "k8s-ingress-prod-billing-r0-p0"), 5_000);

            RouteConfig billing = findRoute(latestSnapshot.get(), "k8s-ingress-prod-billing-r0-p0");
            assertNotNull(billing);
            assertEquals("http://billing-svc.prod.svc.cluster.local:8088", billing.getTargetUrl());
            assertTrue(billing.getPlugins().containsKey("rate-limit"));

            // 3. 推送 Watch ERROR 410 Gone，触发 Ingress 全量 List #2 重同步（billing 消失，resynced 出现）
            ingressWatchQueue.offer(
                    "{\"type\":\"ERROR\",\"object\":{\"kind\":\"Status\",\"code\":410,\"message\":\"too old rv\"}}");
            ingressWatchQueue.offer("__EOF__");

            assertTrue(secondIngressWatchStarted.await(5, TimeUnit.SECONDS), "应触发第二次 Ingress Watch");
            awaitCondition(() -> hasRouteId(latestSnapshot.get(), "k8s-ingress-prod-resynced-r0-p0")
                    && !hasRouteId(latestSnapshot.get(), "k8s-ingress-prod-billing-r0-p0"), 5_000);

            RouteConfig shopAfterResync = findRoute(latestSnapshot.get(), "k8s-ingress-prod-shop-r0-p0");
            assertNotNull(shopAfterResync);
            assertEquals("http://shop-v2.prod.svc.cluster.local:8080", shopAfterResync.getTargetUrl());
            assertEquals(150, shopAfterResync.getPriority());

            // 4. 通过 Watch 推送 DELETED，验证 Ingress 与 HTTPRoute 均被清理
            ingressWatchQueue.offer(watchEvent("DELETED",
                    ingressItem("resynced", "21", "/resynced", "resync-svc", 9090, 50)));
            httpRouteWatchQueue.offer(watchEvent("DELETED",
                    httpRouteItem("canary-api", "111", 80, 20)));
            awaitCondition(() -> !hasRouteId(latestSnapshot.get(), "k8s-ingress-prod-resynced-r0-p0")
                    && !hasRouteId(latestSnapshot.get(), "k8s-httproute-prod-canary-api-r0-m0"), 5_000);

            assertTrue(adapter.resyncCount() >= 4, "应记录 2 次 Ingress List + 2 次 HTTPRoute List");
            assertTrue(adapter.eventCount() >= 3);
            assertTrue(adapter.lastSyncEpochMillis() > 0);
            assertTrue(observedAuthHeaders.stream().allMatch(("Bearer " + expectedToken)::equals),
                    "所有请求应携带从 ServiceAccount Token 文件读取的 Bearer Token");

            // 释放阻塞队列，避免测试结束等待
            ingressWatchQueue.offer("__EOF__");
            httpRouteWatchQueue.offer("__EOF__");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void syncOnceSupportsExplicitBearerTokenAndCloseIsIdempotent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> authHeader = new AtomicReference<>();
        server.createContext("/apis/networking.k8s.io/v1/ingresses", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respondJson(exchange, 200, ingressListJson("1",
                    List.of(ingressItem("root", "1", "/root", "root-svc", 80, 10))));
        });
        server.start();
        try {
            K8sSyncSettings settings = K8sSyncSettings.builder()
                    .apiServerUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .bearerToken("explicit-token-123")
                    .namespace("*")
                    .watchIngress(true)
                    .watchHttpRoute(false)
                    .build();
            AtomicReference<List<RouteConfig>> pushed = new AtomicReference<>();
            K8sGatewaySyncAdapter adapter = new K8sGatewaySyncAdapter(settings, pushed::set);
            List<RouteConfig> routes = adapter.syncOnce();
            assertEquals(1, routes.size());
            assertEquals(routes, pushed.get());
            assertEquals("Bearer explicit-token-123", authHeader.get());

            adapter.close();
            adapter.close();
            assertFalse(adapter.isRunning());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void toleratesMissingHttpRouteCrd404AndSkipsInvalidOrConflictingRoutes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        BlockingQueue<String> ingressQueue = new LinkedBlockingQueue<>();

        server.createContext("/apis/networking.k8s.io/v1/ingresses", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null && query.contains("watch=true")) {
                streamNdjson(exchange, ingressQueue);
                return;
            }
            // 同路径同主机冲突路由应自动去重跳过，合法路由仍生效
            String validA = ingressItem("alpha", "1", "/dup", "svc-a", 8080, 100);
            String duplicateB = "{"
                    + "\"metadata\":{\"name\":\"beta\",\"namespace\":\"prod\",\"resourceVersion\":\"1\"},"
                    + "\"spec\":{\"ingressClassName\":\"rover\",\"rules\":[{\"host\":\"alpha.example.com\","
                    + "\"http\":{\"paths\":[{\"path\":\"/dup\",\"pathType\":\"Prefix\","
                    + "\"backend\":{\"service\":{\"name\":\"svc-b\",\"port\":{\"number\":8080}}}}]}}]}"
                    + "}";
            respondJson(exchange, 200, ingressListJson("1", List.of(validA, duplicateB)));
        });
        server.createContext("/apis/gateway.networking.k8s.io/v1/httproutes", exchange ->
                respondJson(exchange, 404, "{\"kind\":\"Status\",\"code\":404,\"reason\":\"NotFound\"}"));

        server.start();
        AtomicReference<List<RouteConfig>> latest = new AtomicReference<>(List.of());
        K8sSyncSettings settings = K8sSyncSettings.builder()
                .apiServerUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .watchIngress(true)
                .watchHttpRoute(true)
                .initialBackoffMillis(100)
                .maxBackoffMillis(400)
                .build();

        try (K8sGatewaySyncAdapter adapter = new K8sGatewaySyncAdapter(settings, latest::set)) {
            adapter.start();
            awaitCondition(() -> hasRouteId(latest.get(), "k8s-ingress-prod-alpha-r0-p0"), 5_000);
            assertEquals(1, latest.get().size(), "冲突签名路由应被跳过且不影响合法路由生效");
            ingressQueue.offer("__EOF__");
        } finally {
            server.stop(0);
        }
    }

    private static void streamNdjson(HttpExchange exchange, BlockingQueue<String> queue) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            while (true) {
                String line = queue.poll(5, TimeUnit.SECONDS);
                if (line == null || "__EOF__".equals(line)) {
                    break;
                }
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // client closed watch stream during graceful shutdown
        }
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "等待 K8s 路由同步条件超时 (" + timeoutMillis + "ms)");
    }

    private static boolean hasRouteId(List<RouteConfig> routes, String id) {
        return findRoute(routes, id) != null;
    }

    private static RouteConfig findRoute(List<RouteConfig> routes, String id) {
        if (routes == null) {
            return null;
        }
        for (RouteConfig route : routes) {
            if (id.equals(route.getId())) {
                return route;
            }
        }
        return null;
    }

    private static String watchEvent(String type, String objectJson) {
        return "{\"type\":\"" + type + "\",\"object\":" + objectJson + "}";
    }

    private static String ingressListJson(String rv, List<String> items) {
        return "{\"apiVersion\":\"networking.k8s.io/v1\",\"kind\":\"IngressList\","
                + "\"metadata\":{\"resourceVersion\":\"" + rv + "\"},"
                + "\"items\":[" + String.join(",", items) + "]}";
    }

    private static String httpRouteListJson(String rv, List<String> items) {
        return "{\"apiVersion\":\"gateway.networking.k8s.io/v1\",\"kind\":\"HTTPRouteList\","
                + "\"metadata\":{\"resourceVersion\":\"" + rv + "\"},"
                + "\"items\":[" + String.join(",", items) + "]}";
    }

    private static String ingressItem(
            String name, String rv, String path, String svc, int port, int priority) {
        return "{"
                + "\"metadata\":{"
                + "\"name\":\"" + name + "\","
                + "\"namespace\":\"prod\","
                + "\"resourceVersion\":\"" + rv + "\","
                + "\"annotations\":{"
                + "\"rover.gateway/priority\":\"" + priority + "\","
                + "\"rover.gateway/plugins\":\"{\\\"rate-limit\\\":{\\\"permitsPerSecond\\\":500}}\""
                + "}"
                + "},"
                + "\"spec\":{"
                + "\"ingressClassName\":\"rover\","
                + "\"rules\":[{"
                + "\"host\":\"" + name + ".example.com\","
                + "\"http\":{\"paths\":[{\"path\":\"" + path + "\",\"pathType\":\"Prefix\","
                + "\"backend\":{\"service\":{\"name\":\"" + svc + "\",\"port\":{\"number\":" + port + "}}}}]}"
                + "}]"
                + "}"
                + "}";
    }

    private static String httpRouteItem(String name, String rv, int w1, int w2) {
        return "{"
                + "\"metadata\":{"
                + "\"name\":\"" + name + "\","
                + "\"namespace\":\"prod\","
                + "\"resourceVersion\":\"" + rv + "\""
                + "},"
                + "\"spec\":{"
                + "\"hostnames\":[\"orders.example.com\"],"
                + "\"rules\":[{"
                + "\"matches\":[{"
                + "\"path\":{\"type\":\"PathPrefix\",\"value\":\"/orders\"},"
                + "\"headers\":[{\"type\":\"Exact\",\"name\":\"X-Canary\",\"value\":\"true\"}]"
                + "}],"
                + "\"backendRefs\":["
                + "{\"name\":\"orders-v1\",\"port\":8080,\"weight\":" + w1 + "},"
                + "{\"name\":\"orders-v2\",\"port\":8080,\"weight\":" + w2 + "}"
                + "]"
                + "}]"
                + "}"
                + "}";
    }
}
