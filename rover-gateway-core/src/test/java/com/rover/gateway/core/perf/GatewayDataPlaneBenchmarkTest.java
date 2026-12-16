package com.rover.gateway.core.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.perf.FastNettyUpstreamServer.CapturedRequest;
import com.rover.gateway.core.perf.KeepAliveBenchClient.BenchmarkResult;
import com.rover.gateway.core.perf.KeepAliveBenchClient.ProbeResponse;
import com.rover.gateway.core.plugin.RoutePluginCompiler;
import com.rover.gateway.core.plugin.RoutePluginFilter;
import com.rover.gateway.core.plugin.RoutePluginRegistry;
import com.rover.gateway.core.plugin.RoutePluginSnapshot;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.server.GatewayHttpServer;
import com.rover.gateway.core.server.IoTransport;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Rover Gateway 真实 Netty 数据面性能基准测试套件：
 * <ul>
 *   <li>场景 1：0 插件透传基线（HTTP/1.1 Keep-Alive 多线程并发代理）</li>
 *   <li>场景 2：5 插件生产链路（ip-restriction + key-auth + rate-limit + header-rewrite + response-rewrite）</li>
 *   <li>场景 3：mock-response 短路入口极限吞吐（零上游往返）</li>
 *   <li>场景 4：RoutePluginFilter 进程内热路径微基准（0 插件 100 万次 vs 5 插件预编译链 20 万次）</li>
 * </ul>
 */
class GatewayDataPlaneBenchmarkTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final String BENCH_API_KEY = "bench-api-key-01";
    private static final String BENCH_CONSUMER = "bench-consumer";

    private static final int CONCURRENCY = 16;
    private static final int GLOBAL_WARMUP_PER_THREAD = 300;
    private static final int SCENARIO_WARMUP_PER_THREAD = 100;
    private static final int ABBA_HALF_PER_THREAD = 750;
    private static final int MEASURED_PER_THREAD = ABBA_HALF_PER_THREAD * 2;

    private static final int MICRO_ZERO_WARMUP = 100_000;
    private static final int MICRO_ZERO_ITERATIONS = 1_000_000;
    private static final int MICRO_FIVE_WARMUP = 20_000;
    private static final int MICRO_FIVE_ITERATIONS = 200_000;

    private static final double MIN_BASELINE_QPS = 1_000.0d;
    private static final double MIN_PIPELINE_QPS = 800.0d;
    private static final double MIN_MOCK_QPS = 2_000.0d;
    private static final double MAX_BASELINE_P99_MS = 200.0d;
    private static final double MAX_PIPELINE_P99_MS = 250.0d;
    private static final double MAX_MOCK_P99_MS = 150.0d;
    private static final double MAX_ZERO_PLUGIN_NS_PER_OP = 2_000.0d;
    private static final double MAX_FIVE_PLUGIN_NS_PER_OP = 15_000.0d;

    @TempDir
    Path tempDir;

    @Test
    void realNettyDataPlaneBenchmarks() throws Exception {
        try (FastNettyUpstreamServer upstream = FastNettyUpstreamServer.start()) {
            int gatewayPort = freePort();
            List<RouteConfig> routes = buildBenchmarkRoutes(upstream.port());
            GatewayHttpServer gateway = startBenchmarkGateway(gatewayPort, routes);
            try {
                verifyEndToEndProbes(gatewayPort, upstream);

                Map<String, String> pipelineHeaders = Map.of(
                        "X-API-Key", BENCH_API_KEY,
                        "X-Drop-Me", "remove-me");

                // 统一预热 C2 JIT 与 Netty 连接池，并用 ABBA 对称轮次抵消宿主调度与 JIT 顺序漂移
                warmupAllRoutes(gatewayPort, pipelineHeaders);

                BenchmarkResult baselineRound1 = KeepAliveBenchClient.runConcurrent(
                        "baseline-r1",
                        LOOPBACK,
                        gatewayPort,
                        "/bench/baseline/item",
                        Map.of(),
                        CONCURRENCY,
                        SCENARIO_WARMUP_PER_THREAD,
                        ABBA_HALF_PER_THREAD);

                BenchmarkResult pipelineRound1 = KeepAliveBenchClient.runConcurrent(
                        "pipeline-r1",
                        LOOPBACK,
                        gatewayPort,
                        "/bench/pipeline/item",
                        pipelineHeaders,
                        CONCURRENCY,
                        SCENARIO_WARMUP_PER_THREAD,
                        ABBA_HALF_PER_THREAD);

                BenchmarkResult pipelineRound2 = KeepAliveBenchClient.runConcurrent(
                        "pipeline-r2",
                        LOOPBACK,
                        gatewayPort,
                        "/bench/pipeline/item",
                        pipelineHeaders,
                        CONCURRENCY,
                        SCENARIO_WARMUP_PER_THREAD,
                        ABBA_HALF_PER_THREAD);

                BenchmarkResult baselineRound2 = KeepAliveBenchClient.runConcurrent(
                        "baseline-r2",
                        LOOPBACK,
                        gatewayPort,
                        "/bench/baseline/item",
                        Map.of(),
                        CONCURRENCY,
                        SCENARIO_WARMUP_PER_THREAD,
                        ABBA_HALF_PER_THREAD);

                BenchmarkResult baseline = BenchmarkResult.combine(
                        "1. Baseline Pass-Through (0 plugins)", baselineRound1, baselineRound2);
                BenchmarkResult pipeline = BenchmarkResult.combine(
                        "2. Multi-Plugin Pipeline (5 plugins)", pipelineRound1, pipelineRound2);

                long upstreamHitsBeforeMock = upstream.hitCount();
                BenchmarkResult mock = KeepAliveBenchClient.runConcurrent(
                        "3. Short-Circuit Mock (mock-response)",
                        LOOPBACK,
                        gatewayPort,
                        "/bench/mock/ping",
                        Map.of(),
                        CONCURRENCY,
                        SCENARIO_WARMUP_PER_THREAD,
                        MEASURED_PER_THREAD);
                long upstreamHitsDuringMock = upstream.hitCount() - upstreamHitsBeforeMock;

                double avgOverheadMicros = pipeline.avgLatencyMicros() - baseline.avgLatencyMicros();
                double p50OverheadMicros = (pipeline.p50Millis() - baseline.p50Millis()) * 1_000.0d;
                double qpsDeltaPct = ((pipeline.qps() - baseline.qps()) / baseline.qps()) * 100.0d;

                printDataPlaneSummary(baseline, pipeline, mock, avgOverheadMicros, p50OverheadMicros, qpsDeltaPct);

                assertDataPlaneResult(baseline, MIN_BASELINE_QPS, MAX_BASELINE_P99_MS);
                assertDataPlaneResult(pipeline, MIN_PIPELINE_QPS, MAX_PIPELINE_P99_MS);
                assertDataPlaneResult(mock, MIN_MOCK_QPS, MAX_MOCK_P99_MS);
                assertEquals(0L, upstreamHitsDuringMock, "mock-response 短路场景不得产生任何上游转发请求");
            } finally {
                gateway.shutdown();
            }
        }
    }

    @Test
    void inProcessRoutePluginFilterMicroBenchmarks() {
        RouteConfig zeroRoute = baseRoute("micro-zero", "/micro/zero", 18080);
        RouteConfig fiveRoute = baseRoute("micro-five", "/micro/five", 18080);
        fiveRoute.setPlugins(buildFivePluginConfigs(false, "/micro/five"));

        RoutePluginRegistry registry = new RoutePluginRegistry(null);
        RoutePluginCompiler compiler = new RoutePluginCompiler(registry);
        RoutePluginSnapshot snapshot = compiler.compile(List.of(zeroRoute, fiveRoute), Map.of());
        RoutePluginFilter filter = new RoutePluginFilter(() -> snapshot);

        CompletableFuture<Void> completed = CompletableFuture.completedFuture(null);
        int[] sink = new int[1];
        FilterChain terminalChain = ctx -> {
            sink[0]++;
            return completed;
        };

        try {
            ReusableBenchRequestContext zeroCtx = newContext(zeroRoute, "/micro/zero/item", false);
            ReusableBenchRequestContext fiveCtx = newContext(fiveRoute, "/micro/five/item", true);

            // 预检：确认 5 插件链全部实际生效而非静默拒绝或跳过
            filter.doFilter(fiveCtx, terminalChain);
            assertEquals(1, sink[0], "5 插件微基准探针应成功穿透至终端链");
            assertFalse(fiveCtx.isCompleted());
            assertEquals(BENCH_CONSUMER, fiveCtx.requestHeader("X-Consumer-Id"));
            assertEquals("rover-bench", fiveCtx.requestHeader("X-Gateway"));
            assertEquals("/upstream/v2/item", fiveCtx.requestUri());
            assertEquals(2, fiveCtx.capturedResponseOpCount());
            fiveCtx.resetForIteration();
            sink[0] = 0;

            // 0 插件快速路径预热 + 1,000,000 次测量
            for (int i = 0; i < MICRO_ZERO_WARMUP; i++) {
                filter.doFilter(zeroCtx, terminalChain);
            }
            sink[0] = 0;
            long zeroStart = System.nanoTime();
            for (int i = 0; i < MICRO_ZERO_ITERATIONS; i++) {
                filter.doFilter(zeroCtx, terminalChain);
            }
            long zeroElapsedNanos = System.nanoTime() - zeroStart;
            int zeroCompleted = sink[0];
            assertEquals(MICRO_ZERO_ITERATIONS, zeroCompleted);

            // 5 插件预编译链预热 + 200,000 次测量
            for (int i = 0; i < MICRO_FIVE_WARMUP; i++) {
                fiveCtx.resetForIteration();
                filter.doFilter(fiveCtx, terminalChain);
            }
            sink[0] = 0;
            long fiveStart = System.nanoTime();
            for (int i = 0; i < MICRO_FIVE_ITERATIONS; i++) {
                fiveCtx.resetForIteration();
                filter.doFilter(fiveCtx, terminalChain);
            }
            long fiveElapsedNanos = System.nanoTime() - fiveStart;
            int fiveCompleted = sink[0];
            assertEquals(MICRO_FIVE_ITERATIONS, fiveCompleted);

            double zeroNsPerOp = zeroElapsedNanos / (double) MICRO_ZERO_ITERATIONS;
            double zeroOpsPerSec = MICRO_ZERO_ITERATIONS / (zeroElapsedNanos / 1_000_000_000.0d);
            double fiveNsPerOp = fiveElapsedNanos / (double) MICRO_FIVE_ITERATIONS;
            double fiveOpsPerSec = MICRO_FIVE_ITERATIONS / (fiveElapsedNanos / 1_000_000_000.0d);
            double chainDeltaNs = fiveNsPerOp - zeroNsPerOp;

            printMicroBenchmarkSummary(
                    zeroElapsedNanos, zeroNsPerOp, zeroOpsPerSec,
                    fiveElapsedNanos, fiveNsPerOp, fiveOpsPerSec,
                    chainDeltaNs);

            assertTrue(
                    zeroNsPerOp < MAX_ZERO_PLUGIN_NS_PER_OP,
                    String.format(Locale.ROOT, "0 插件快速路径单次耗时过高: %.2f ns/op", zeroNsPerOp));
            assertTrue(
                    fiveNsPerOp < MAX_FIVE_PLUGIN_NS_PER_OP,
                    String.format(Locale.ROOT, "5 插件编译链单次耗时过高: %.2f ns/op", fiveNsPerOp));
        } finally {
            snapshot.closeAll();
        }
    }

    private GatewayHttpServer startBenchmarkGateway(int gatewayPort, List<RouteConfig> routes) {
        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setAccessLog(false);

        DatabaseConfig tempStorage = DatabaseConfig.resolve(
                "sqlite", tempDir.resolve("bench-gateway.db").toString(), null, null, null, 1);
        GatewayOptions options = GatewayOptions.defaults().toBuilder()
                .storage(tempStorage)
                .build();

        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost(LOOPBACK)
                .routes(routes)
                .filterSettings(filterSettings)
                .adminEnabled(false)
                .metricsEnabled(true)
                .traceEnabled(false)
                .routeOverlayPath(tempDir.resolve("bench-routes.overlay.json"))
                .options(options)
                .build();
        server.start();
        return server;
    }

    private void warmupAllRoutes(int gatewayPort, Map<String, String> pipelineHeaders) throws Exception {
        KeepAliveBenchClient.runConcurrent(
                "warmup-baseline",
                LOOPBACK,
                gatewayPort,
                "/bench/baseline/item",
                Map.of(),
                CONCURRENCY,
                0,
                GLOBAL_WARMUP_PER_THREAD);
        KeepAliveBenchClient.runConcurrent(
                "warmup-pipeline",
                LOOPBACK,
                gatewayPort,
                "/bench/pipeline/item",
                pipelineHeaders,
                CONCURRENCY,
                0,
                GLOBAL_WARMUP_PER_THREAD);
        KeepAliveBenchClient.runConcurrent(
                "warmup-mock",
                LOOPBACK,
                gatewayPort,
                "/bench/mock/ping",
                Map.of(),
                CONCURRENCY,
                0,
                GLOBAL_WARMUP_PER_THREAD);
    }

    private void verifyEndToEndProbes(int gatewayPort, FastNettyUpstreamServer upstream) throws IOException {
        ProbeResponse baselineProbe = KeepAliveBenchClient.probe(
                LOOPBACK, gatewayPort, "/bench/baseline/item", Map.of());
        assertEquals(200, baselineProbe.statusCode());
        assertEquals("{\"ok\":true}", baselineProbe.body());
        assertEquals(
                FastNettyUpstreamServer.UPSTREAM_SECRET_VALUE,
                baselineProbe.header(FastNettyUpstreamServer.UPSTREAM_SECRET_HEADER));

        ProbeResponse pipelineProbe = KeepAliveBenchClient.probe(
                LOOPBACK,
                gatewayPort,
                "/bench/pipeline/item?" + FastNettyUpstreamServer.PROBE_QUERY,
                Map.of("X-API-Key", BENCH_API_KEY, "X-Drop-Me", "remove-me"));
        assertEquals(200, pipelineProbe.statusCode());
        assertEquals("rover-bench", pipelineProbe.header("X-Served-By"));
        assertNull(pipelineProbe.header(FastNettyUpstreamServer.UPSTREAM_SECRET_HEADER));

        CapturedRequest captured = upstream.lastProbeRequest();
        assertNotNull(captured, "上游应捕获 5 插件链探针请求");
        assertEquals("/upstream/v2/item?" + FastNettyUpstreamServer.PROBE_QUERY, captured.uri());
        assertEquals(BENCH_CONSUMER, captured.header("X-Consumer-Id"));
        assertEquals("rover-bench", captured.header("X-Gateway"));
        assertNull(captured.header("X-API-Key"), "key-auth hideCredentials=true 应剥离 X-API-Key");
        assertNull(captured.header("X-Drop-Me"), "header-rewrite remove 应移除 X-Drop-Me");

        long hitsBeforeMockProbe = upstream.hitCount();
        ProbeResponse mockProbe = KeepAliveBenchClient.probe(
                LOOPBACK, gatewayPort, "/bench/mock/ping", Map.of());
        assertEquals(200, mockProbe.statusCode());
        assertEquals("1", mockProbe.header("X-Mock-Bench"));
        assertEquals("{\"mock\":true}", mockProbe.body());
        assertEquals(hitsBeforeMockProbe, upstream.hitCount(), "mock-response 探针不得穿透上游");
    }

    private static List<RouteConfig> buildBenchmarkRoutes(int upstreamPort) {
        RouteConfig baseline = baseRoute("bench-baseline", "/bench/baseline", upstreamPort);

        RouteConfig pipeline = baseRoute("bench-pipeline", "/bench/pipeline", upstreamPort);
        pipeline.setPlugins(buildFivePluginConfigs(true, "/bench/pipeline"));

        RouteConfig mock = baseRoute("bench-mock", "/bench/mock", upstreamPort);
        mock.setPlugins(Map.of(
                "mock-response", Map.of(
                        "status", 200,
                        "contentType", HttpConstants.MEDIA_TYPE_JSON_UTF8,
                        "headers", Map.of("X-Mock-Bench", "1"),
                        "body", "{\"mock\":true}")));

        return List.of(baseline, pipeline, mock);
    }

    private static Map<String, Map<String, Object>> buildFivePluginConfigs(
            boolean hideCredentials,
            String prefixFrom) {
        Map<String, Map<String, Object>> plugins = new LinkedHashMap<>();
        plugins.put("ip-restriction", Map.of(
                "whitelist", List.of("127.0.0.1/32", "::1/128")));
        plugins.put("key-auth", Map.of(
                "header", "X-API-Key",
                "keys", Map.of(BENCH_API_KEY, BENCH_CONSUMER),
                "hideCredentials", hideCredentials,
                "consumerHeader", "X-Consumer-Id"));
        plugins.put("rate-limit", Map.of(
                "algorithm", "token_bucket",
                "key", "route",
                "permitsPerSecond", 1_000_000,
                "burst", 1_000_000));
        plugins.put("header-rewrite", Map.of(
                "set", Map.of("X-Gateway", "rover-bench"),
                "remove", List.of("X-Drop-Me"),
                "uriPrefix", List.of(prefixFrom, "/upstream/v2")));
        plugins.put("response-rewrite", Map.of(
                "set", Map.of("X-Served-By", "rover-bench"),
                "remove", List.of(FastNettyUpstreamServer.UPSTREAM_SECRET_HEADER)));
        return plugins;
    }

    private static RouteConfig baseRoute(String id, String prefix, int upstreamPort) {
        RouteConfig cfg = new RouteConfig();
        cfg.setId(id);
        cfg.setBusinessPrefix(prefix);
        cfg.setTargetUrl("http://" + LOOPBACK + ":" + upstreamPort);
        return cfg;
    }

    private static ReusableBenchRequestContext newContext(RouteConfig route, String uri, boolean withAuthHeader) {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        if (withAuthHeader) {
            req.headers().set("X-API-Key", BENCH_API_KEY);
        }
        ReusableBenchRequestContext ctx = new ReusableBenchRequestContext(req, uri);
        ctx.setRoute(route);
        return ctx;
    }

    private static void assertDataPlaneResult(BenchmarkResult result, double minQps, double maxP99Millis) {
        assertEquals(0, result.errorCount(), result.scenario() + " 不应出现非 200 错误响应");
        assertEquals(result.totalRequests(), result.successCount(), result.scenario() + " 应全部成功");
        assertTrue(
                result.qps() >= minQps,
                String.format(Locale.ROOT, "%s QPS 过低: %.1f (阈值 >= %.1f)",
                        result.scenario(), result.qps(), minQps));
        assertTrue(
                result.p99Millis() < maxP99Millis,
                String.format(Locale.ROOT, "%s P99 延迟过高: %.3f ms (阈值 < %.1f ms)",
                        result.scenario(), result.p99Millis(), maxP99Millis));
    }

    private static void printDataPlaneSummary(
            BenchmarkResult baseline,
            BenchmarkResult pipeline,
            BenchmarkResult mock,
            double avgOverheadMicros,
            double p50OverheadMicros,
            double qpsDeltaPct) {
        String transport = IoTransport.resolve("auto").name().toLowerCase(Locale.ROOT);
        System.out.println();
        System.out.println("====================================================================================");
        System.out.printf(Locale.ROOT,
                "Rover Gateway Netty Data-Plane Benchmark | OS=%s %s (%s) | CPUs=%d | Java=%s | IO=%s%n",
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(),
                System.getProperty("java.version"),
                transport);
        System.out.printf(Locale.ROOT,
                "Config: concurrency=%d, warmup=%d+%d/thread, measured=%d/thread (%d total), accessLog=false%n",
                CONCURRENCY, GLOBAL_WARMUP_PER_THREAD, SCENARIO_WARMUP_PER_THREAD,
                MEASURED_PER_THREAD, CONCURRENCY * MEASURED_PER_THREAD);
        System.out.println("------------------------------------------------------------------------------------");
        System.out.printf(Locale.ROOT,
                "%-38s %10s %9s %8s %8s %8s %7s%n",
                "Scenario", "QPS", "Avg(us)", "P50(ms)", "P95(ms)", "P99(ms)", "Errors");
        printRow(baseline);
        printRow(pipeline);
        printRow(mock);
        System.out.println("------------------------------------------------------------------------------------");
        System.out.printf(Locale.ROOT,
                "5-Plugin Chain Overhead Delta vs Baseline: avg=%+.1f us/req | P50=%+.1f us/req | QPS=%+.2f%%%n",
                avgOverheadMicros, p50OverheadMicros, qpsDeltaPct);
        System.out.println("====================================================================================");
    }

    private static void printRow(BenchmarkResult r) {
        System.out.printf(Locale.ROOT,
                "%-38s %10.1f %9.1f %8.3f %8.3f %8.3f %7d%n",
                r.scenario(),
                r.qps(),
                r.avgLatencyMicros(),
                r.p50Millis(),
                r.p95Millis(),
                r.p99Millis(),
                r.errorCount());
    }

    private static void printMicroBenchmarkSummary(
            long zeroElapsedNanos,
            double zeroNsPerOp,
            double zeroOpsPerSec,
            long fiveElapsedNanos,
            double fiveNsPerOp,
            double fiveOpsPerSec,
            double chainDeltaNs) {
        System.out.println();
        System.out.println("====================================================================================");
        System.out.println("RoutePluginFilter In-Process Hot-Path Micro-Benchmark");
        System.out.println("------------------------------------------------------------------------------------");
        System.out.printf(Locale.ROOT,
                "0-Plugin Fast-Path  (%7d calls): %12.0f ops/sec | %8.2f ns/op | total=%6.1f ms%n",
                MICRO_ZERO_ITERATIONS, zeroOpsPerSec, zeroNsPerOp, zeroElapsedNanos / 1_000_000.0d);
        System.out.printf(Locale.ROOT,
                "5-Plugin Chain      (%7d calls): %12.0f ops/sec | %8.2f ns/op | total=%6.1f ms%n",
                MICRO_FIVE_ITERATIONS, fiveOpsPerSec, fiveNsPerOp, fiveElapsedNanos / 1_000_000.0d);
        System.out.printf(Locale.ROOT,
                "Compiled 5-Plugin Chain Delta:      %+8.2f ns/op (%.3f us/req)%n",
                chainDeltaNs, chainDeltaNs / 1_000.0d);
        System.out.println("====================================================================================");
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * 面向进程内微基准的可复用上下文：保留真实 Netty HttpRequest 头操作，
     * 同时避免单对象响应头列表在 20 万次循环中无限膨胀。
     */
    private static final class ReusableBenchRequestContext extends GatewayRequestContext {

        private final String originalUri;
        private final List<ResponseHeaderOp> ops = new ArrayList<>(4);
        private String currentUri;

        private ReusableBenchRequestContext(HttpRequest request, String originalUri) {
            super(null, request, originalUri);
            this.originalUri = originalUri;
            this.currentUri = originalUri;
        }

        @Override
        public String clientIp() {
            return LOOPBACK;
        }

        @Override
        public String requestUri() {
            return currentUri;
        }

        @Override
        public void setRequestUri(String uri) {
            this.currentUri = uri;
        }

        @Override
        public void addResponseHeaderOp(ResponseHeaderOp op) {
            if (op != null) {
                ops.add(op);
            }
        }

        int capturedResponseOpCount() {
            return ops.size();
        }

        void resetForIteration() {
            this.currentUri = originalUri;
            this.ops.clear();
        }
    }
}
