package com.rover.gateway.core.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.json.JsonCodec;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.AccessLogFilter;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.AccessLogPluginFactory;
import com.rover.gateway.core.route.RouteConfig;
import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 异步无锁结构化访问日志引擎与插件测试：
 * 覆盖高并发非阻塞入队、满队列计数丢弃不阻塞、敏感头脱敏、慢/错全采、文件滚动、HTTP/OTLP 批量上报与 Filter 兼容性。
 */
class AsyncAccessLogEngineTest {

    @TempDir
    Path tempDir;

    @Test
    void highConcurrencyLockFreeEnqueueDrainsAllRecordsOnClose() throws Exception {
        List<AccessLogRecord> received = new CopyOnWriteArrayList<>();
        AccessLogSettings settings = AccessLogSettings.builder()
                .maxQueueSize(16_384)
                .batchSize(128)
                .flushIntervalMs(20)
                .build();

        int threads = 8;
        int perThread = 600;
        int total = threads * perThread;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(settings, received::addAll)) {
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneGate = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final int workerId = t;
                pool.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < perThread; i++) {
                            writer.offer(sampleRecord("req-" + workerId + "-" + i, 200, 5L));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneGate.countDown();
                    }
                });
            }
            startGate.countDown();
            assertTrue(doneGate.await(10, TimeUnit.SECONDS));
            writer.close();
            assertFalse(writer.isWorkerAlive());
            assertEquals(total, writer.writtenCount() + writer.droppedCount());
            assertEquals(0L, writer.droppedCount(), "队列容量足够时不应丢弃");
            assertEquals(total, received.size());
            assertEquals(0L, writer.failedCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fullQueueDropsNonBlockingAndCountsDroppedRecords() throws Exception {
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        AtomicInteger writtenBatches = new AtomicInteger();

        AccessLogSink blockingSink = batch -> {
            writtenBatches.incrementAndGet();
            sinkEntered.countDown();
            try {
                releaseSink.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };

        AccessLogSettings settings = AccessLogSettings.builder()
                .maxQueueSize(16)
                .batchSize(4)
                .flushIntervalMs(5)
                .build();

        try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(settings, blockingSink)) {
            // 先推入一批让后台刷盘线程卡在 blockingSink 中
            for (int i = 0; i < 4; i++) {
                writer.offer(sampleRecord("seed-" + i, 200, 1L));
            }
            assertTrue(sinkEntered.await(3, TimeUnit.SECONDS), "后台刷盘线程应进入阻塞 Sink");

            int burst = 200;
            long startNanos = System.nanoTime();
            int accepted = 0;
            for (int i = 0; i < burst; i++) {
                if (writer.offer(sampleRecord("burst-" + i, 200, 2L))) {
                    accepted++;
                }
            }
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
            assertTrue(elapsedMillis < 500L, "队列满时 offer 必须立即非阻塞返回，实际耗时: " + elapsedMillis + "ms");
            assertTrue(writer.droppedCount() > 0L, "超出有界队列容量的记录必须被丢弃并计数");
            assertEquals(burst - accepted, writer.droppedCount());

            releaseSink.countDown();
            writer.close();
            assertEquals(4L + accepted, writer.writtenCount());
            assertTrue(writtenBatches.get() >= 1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void redactsSensitiveHeadersAndSerializesCompactSingleLineJson() {
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/v1/pay?secret=1");
        try {
            req.headers().set("X-Request-Id", "req-99");
            req.headers().set("Authorization", "Bearer super-secret-jwt");
            req.headers().set("Cookie", "sid=abc123; theme=dark");
            req.headers().set("X-Api-Key", "ak_live_987654");
            req.headers().set("X-Custom-Secret", "top-secret");
            req.headers().set("X-Tenant", "acme\"corp\\t1");

            GatewayRequestContext gw = new GatewayRequestContext(null, req, "/api/v1/pay");
            RouteConfig route = new RouteConfig();
            route.setId("route-pay");
            gw.setRoute(route);
            gw.setUpstreamHostPort("10.0.0.12:8080");
            gw.setStatusCode(201);

            AccessLogSettings settings = AccessLogSettings.builder()
                    .includeHeaders(List.of(
                            "Authorization", "Cookie", "X-Api-Key", "X-Custom-Secret", "X-Tenant", "X-Missing"))
                    .redactHeaders(List.of("X-Custom-Secret"))
                    .build();

            AccessLogRecord record = AccessLogRecord.fromContext(gw, settings, 201, 42L);
            String jsonLine = record.toJsonLine();

            assertFalse(jsonLine.contains("\n"), "结构化访问日志必须为紧凑单行 JSON");
            assertFalse(jsonLine.contains("\r"), "结构化访问日志不能包含未转义回车");
            assertFalse(jsonLine.contains("super-secret-jwt"), "Authorization 原始值不得泄露");
            assertFalse(jsonLine.contains("sid=abc123"), "Cookie 原始值不得泄露");
            assertFalse(jsonLine.contains("ak_live_987654"), "X-Api-Key 原始值不得泄露");
            assertFalse(jsonLine.contains("top-secret"), "自定义脱敏头原始值不得泄露");

            Map<String, Object> parsed = JsonCodec.parseObjectMap(jsonLine);
            assertNotNull(parsed.get("timestamp"));
            assertEquals("req-99", parsed.get("requestId"));
            assertEquals(gw.traceId(), parsed.get("traceId"));
            assertEquals("route-pay", parsed.get("routeId"));
            assertEquals("POST", parsed.get("method"));
            assertEquals("/api/v1/pay", parsed.get("path"));
            assertEquals(201, parsed.get("status"));
            assertEquals(42, parsed.get("latencyMs"));
            assertEquals("10.0.0.12:8080", parsed.get("upstream"));
            assertEquals("UNKNOWN", parsed.get("responseOrigin"));

            Map<String, Object> headers = (Map<String, Object>) parsed.get("headers");
            assertEquals("[REDACTED]", headers.get("Authorization"));
            assertEquals("[REDACTED]", headers.get("Cookie"));
            assertEquals("[REDACTED]", headers.get("X-Api-Key"));
            assertEquals("[REDACTED]", headers.get("X-Custom-Secret"));
            assertEquals("acme\"corp\\t1", headers.get("X-Tenant"));
            assertFalse(headers.containsKey("X-Missing"));

            // 额外验证含换行与控制字符的记录序列化仍保持紧凑单行 JSON
            AccessLogRecord escapedRecord = new AccessLogRecord(
                    System.currentTimeMillis(), "id\n1", "trace", "r", "GET", "/p\r\n",
                    200, 1L, "127.0.0.1", "", "UPSTREAM", Map.of("X-Note", "a\nb\tc\u0001"));
            String escapedJson = escapedRecord.toJsonLine();
            assertFalse(escapedJson.contains("\n") || escapedJson.contains("\r"));
            assertEquals("id\n1", JsonCodec.parseObjectMap(escapedJson).get("requestId"));
        } finally {
            req.release();
        }
    }

    @Test
    void samplingAlwaysCapturesErrorsAndSlowRequestsWhileRespectingSampleRate() {
        AccessLogSettings zeroRateSettings = AccessLogSettings.builder()
                .alwaysLogErrors(true)
                .slowThresholdMs(100L)
                .sampleRate(0.0d)
                .build();

        assertFalse(zeroRateSettings.shouldSample(200, 10L), "正常快请求在 sampleRate=0 时应跳过");
        assertFalse(zeroRateSettings.shouldSample(302, 99L));
        assertTrue(zeroRateSettings.shouldSample(400, 1L), "4xx 必须 100% 采集");
        assertTrue(zeroRateSettings.shouldSample(404, 1L));
        assertTrue(zeroRateSettings.shouldSample(502, 1L), "5xx 必须 100% 采集");
        assertTrue(zeroRateSettings.shouldSample(200, 100L), "达到慢请求阈值必须 100% 采集");
        assertTrue(zeroRateSettings.shouldSample(200, 250L));

        AccessLogSettings noErrorBoost = AccessLogSettings.builder()
                .alwaysLogErrors(false)
                .slowThresholdMs(0L)
                .sampleRate(0.0d)
                .build();
        assertFalse(noErrorBoost.shouldSample(500, 5000L));

        AccessLogSettings halfSample = AccessLogSettings.builder()
                .alwaysLogErrors(false)
                .slowThresholdMs(0L)
                .sampleRate(0.5d)
                .build();
        int sampled = 0;
        int trials = 2_000;
        for (int i = 0; i < trials; i++) {
            if (halfSample.shouldSample(200, 5L)) {
                sampled++;
            }
        }
        assertTrue(sampled > 700 && sampled < 1_300, "0.5 采样率命中数应合理收敛: " + sampled);
    }

    @Test
    void fileSinkRotatesByMaxSizeAndKeepsBoundedBackups() throws Exception {
        Path logFile = tempDir.resolve("logs").resolve("access.jsonl");
        AccessLogSettings settings = AccessLogSettings.builder()
                .sinkType(AccessLogSettings.SinkType.FILE)
                .filePath(logFile.toString())
                .maxFileSizeBytes(350L)
                .maxBackups(2)
                .batchSize(4)
                .flushIntervalMs(15)
                .build();

        try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(settings)) {
            for (int i = 0; i < 20; i++) {
                writer.offer(sampleRecord("rot-req-" + i, 200, i));
            }
            writer.flush();
        }

        Path backup1 = tempDir.resolve("logs").resolve("access.jsonl.1");
        Path backup2 = tempDir.resolve("logs").resolve("access.jsonl.2");
        Path backup3 = tempDir.resolve("logs").resolve("access.jsonl.3");

        assertTrue(Files.exists(logFile), "主日志文件应存在");
        assertTrue(Files.exists(backup1), "滚动备份 .1 应存在");
        assertTrue(Files.exists(backup2), "滚动备份 .2 应存在");
        assertFalse(Files.exists(backup3), "超出 maxBackups=2 的旧备份应被清理");

        List<String> activeLines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
        assertFalse(activeLines.isEmpty());
        for (String line : activeLines) {
            Map<String, Object> parsed = JsonCodec.parseObjectMap(line);
            assertEquals("GET", parsed.get("method"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpSinkPostsNdjsonAndOtlpLogsBatches() throws Exception {
        List<String> capturedNdjsonBodies = new CopyOnWriteArrayList<>();
        List<String> capturedOtlpBodies = new CopyOnWriteArrayList<>();
        AtomicReference<String> capturedToken = new AtomicReference<>();
        AtomicReference<String> capturedOtlpContentType = new AtomicReference<>();

        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        collector.createContext("/logs", exchange -> {
            capturedToken.set(exchange.getRequestHeaders().getFirst("X-Log-Token"));
            capturedNdjsonBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        collector.createContext("/v1/logs", exchange -> {
            capturedOtlpContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            capturedOtlpBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();

        int port = collector.getAddress().getPort();
        try {
            AccessLogSettings ndjsonSettings = AccessLogSettings.builder()
                    .sinkType(AccessLogSettings.SinkType.HTTP)
                    .httpEndpoint("http://127.0.0.1:" + port + "/logs")
                    .httpHeaders(Map.of("X-Log-Token", "collector-secret"))
                    .batchSize(10)
                    .flushIntervalMs(20)
                    .build();
            try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(ndjsonSettings)) {
                writer.offer(sampleRecord("http-1", 200, 12L));
                writer.offer(sampleRecord("http-2", 500, 35L));
                writer.flush();
                assertEquals(2L, writer.writtenCount());
                assertEquals(0L, writer.failedCount());
            }
            assertEquals("collector-secret", capturedToken.get());
            String ndjson = String.join("", capturedNdjsonBodies);
            String[] lines = ndjson.strip().split("\n");
            assertEquals(2, lines.length);
            assertEquals("http-1", JsonCodec.parseObjectMap(lines[0]).get("requestId"));
            assertEquals(500, JsonCodec.parseObjectMap(lines[1]).get("status"));

            // OTLP Logs 自动按 /v1/logs 路径识别
            AccessLogSettings otlpSettings = AccessLogSettings.builder()
                    .sinkType(AccessLogSettings.SinkType.HTTP)
                    .httpEndpoint("http://127.0.0.1:" + port + "/v1/logs")
                    .batchSize(10)
                    .flushIntervalMs(20)
                    .build();
            try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(otlpSettings)) {
                writer.offer(sampleRecord("otlp-1", 503, 90L));
                writer.flush();
                assertEquals(1L, writer.writtenCount());
            }
            assertEquals("application/json", capturedOtlpContentType.get());
            assertEquals(1, capturedOtlpBodies.size());
            Map<String, Object> otlpRoot = JsonCodec.parseObjectMap(capturedOtlpBodies.get(0));
            List<Map<String, Object>> resourceLogs = (List<Map<String, Object>>) otlpRoot.get("resourceLogs");
            assertEquals(1, resourceLogs.size());
            List<Map<String, Object>> scopeLogs = (List<Map<String, Object>>) resourceLogs.get(0).get("scopeLogs");
            List<Map<String, Object>> logRecords = (List<Map<String, Object>>) scopeLogs.get(0).get("logRecords");
            assertEquals(1, logRecords.size());
            assertEquals("ERROR", logRecords.get(0).get("severityText"));
        } finally {
            collector.stop(0);
        }
    }

    @Test
    void pluginFactoryWritesFileDrainsOnCloseAndValidatesConfig() throws Exception {
        AccessLogPluginFactory factory = new AccessLogPluginFactory();
        assertEquals("access-log", factory.name());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("sink", "kafka")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("sink", "file")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("sink", "http")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("sampleRate", 1.5)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("slowThresholdMs", -1)));

        Path outFile = tempDir.resolve("plugin-access.jsonl");
        RoutePlugin plugin = factory.create(Map.of(
                "sink", "file",
                "filePath", outFile.toString(),
                "sampleRate", 0.0,
                "alwaysLogErrors", true,
                "slowThresholdMs", 5000,
                "includeHeaders", List.of("Authorization", "X-Client"),
                "flushIntervalMs", 500));

        DefaultFullHttpRequest okReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ok");
        DefaultFullHttpRequest errReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/fail");
        try {
            errReq.headers().set("Authorization", "Bearer hide-me");
            errReq.headers().set("X-Client", "mobile-app");

            GatewayRequestContext okCtx = new GatewayRequestContext(null, okReq, "/ok");
            okCtx.setStatusCode(200);
            plugin.execute(okCtx, ctx -> CompletableFuture.completedFuture(null)).join();

            GatewayRequestContext errCtx = new GatewayRequestContext(null, errReq, "/fail");
            errCtx.setStatusCode(502);
            plugin.execute(errCtx, ctx -> CompletableFuture.completedFuture(null)).join();

            // close() 必须排空尚未到刷盘间隔的队列记录
            plugin.close();

            List<String> lines = Files.readAllLines(outFile, StandardCharsets.UTF_8);
            assertEquals(1, lines.size(), "sampleRate=0 时仅应采集 502 错误请求");
            Map<String, Object> record = JsonCodec.parseObjectMap(lines.get(0));
            assertEquals(502, record.get("status"));
            assertEquals("/fail", record.get("path"));
            assertFalse(lines.get(0).contains("hide-me"));
        } finally {
            okReq.release();
            errReq.release();
        }
    }

    @Test
    void accessLogFilterPreservesDefaultCompatibilityAndSupportsAsyncWriter() throws IOException {
        // 默认构造保持低开销兼容行为
        AccessLogFilter defaultFilter = new AccessLogFilter();
        assertEquals("access-log", defaultFilter.getName());
        assertEquals(AccessLogFilter.ORDER, defaultFilter.getOrder());
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/compat");
        try {
            GatewayRequestContext gw = new GatewayRequestContext(null, req, "/compat");
            gw.setStatusCode(200);
            CompletableFuture<Void> passThrough = defaultFilter.doFilter(gw, c -> CompletableFuture.completedFuture(null));
            assertTrue(passThrough.isDone());
            assertTrue(AccessLogFilter.formatAccessLog(gw, 7L).contains("requestPath=/compat"));
            defaultFilter.close();

            // 挂载 StdoutAccessLogSink 验证异步结构化输出
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            AccessLogSettings settings = AccessLogSettings.builder()
                    .flushIntervalMs(10)
                    .build();
            try (AsyncAccessLogWriter writer = new AsyncAccessLogWriter(
                    settings, new AccessLogSink.StdoutAccessLogSink(new PrintStream(captured, true, StandardCharsets.UTF_8)))) {
                AccessLogFilter asyncFilter = new AccessLogFilter(writer, settings);
                asyncFilter.doFilter(gw, c -> CompletableFuture.completedFuture(null)).join();
                writer.flush();
            }
            String output = captured.toString(StandardCharsets.UTF_8).strip();
            Map<String, Object> parsed = JsonCodec.parseObjectMap(output);
            assertEquals("/compat", parsed.get("path"));
            assertEquals(200, parsed.get("status"));
        } finally {
            req.release();
        }
    }

    private static AccessLogRecord sampleRecord(String requestId, int status, long latencyMs) {
        return new AccessLogRecord(
                System.currentTimeMillis(),
                requestId,
                "0123456789abcdef0123456789abcdef",
                "route-demo",
                "GET",
                "/api/items",
                status,
                latencyMs,
                "127.0.0.1",
                "127.0.0.1:8080",
                "UPSTREAM",
                Map.of());
    }
}
