package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.route.RouteConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 Keep-Alive 连续请求在跨线程异步插件与 64 KiB 大包流式 POST 场景下零 429 {@code CONNECTION_BUSY}，
 * 以及 {@link CorsHandler#isSameOrigin(String, String)} 零分配扫描语义。
 */
@Timeout(30)
class KeepAliveSlotReleaseAndCorsTest {

    @TempDir
    Path tempDir;

    @Test
    void rapidSequentialKeepAliveRequestsNeverHitConnectionBusyWithAsyncPlugin() throws Exception {
        ExecutorService pluginPool = Executors.newFixedThreadPool(2);
        try (ServerSocket upstream = new ServerSocket(0)) {
            Thread upstreamThread = startEchoUpstream(upstream);
            int port = freePort();
            RouteConfig route = new RouteConfig();
            route.setId("ka-async");
            route.setBusinessPrefix("/ka");
            route.setTargetUrl("http://127.0.0.1:" + upstream.getLocalPort());
            route.setPlugins(Map.of("async-hop", Map.of()));

            FilterSettings filters = new FilterSettings();
            filters.setAccessLog(false);

            for (boolean dispatchOnEventLoop : new boolean[]{true, false}) {
                GatewayOptions options = GatewayOptions.defaults().toBuilder()
                        .workerThreads(2)
                        .bizThreads(2)
                        .dispatchOnEventLoop(dispatchOnEventLoop)
                        .build();
                GatewayHttpServer server = GatewayHttpServer.builder(port)
                        .bindHost("127.0.0.1")
                        .routes(List.of(route))
                        .filterSettings(filters)
                        .adminEnabled(false)
                        .traceEnabled(false)
                        .routeOverlayPath(tempDir.resolve("ka-" + dispatchOnEventLoop + ".overlay.json"))
                        .options(options)
                        .registerPlugin("async-hop", 500, cfg -> (RoutePlugin) (ctx, chain) ->
                                CompletableFuture.runAsync(() -> {
                                    // 模拟外部插件在独立工作线程恢复执行链路或直接短路
                                    if ("/ka/deny".equals(ctx.requestPath())) {
                                        ctx.reject(403, "denied");
                                    }
                                }, pluginPool).thenCompose(ignored ->
                                        ctx.isCompleted()
                                                ? CompletableFuture.completedFuture(null)
                                                : chain.doFilter(ctx)))
                        .build();
                server.start();
                try (Socket socket = new Socket("127.0.0.1", port)) {
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(5_000);
                    OutputStream out = socket.getOutputStream();
                    InputStream in = socket.getInputStream();

                    // 同一条 Keep-Alive 连接背靠背连发 100 笔请求，断言 0 次 429 CONNECTION_BUSY
                    byte[] reqBytes = ("GET /ka/ping HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    for (int i = 0; i < 100; i++) {
                        out.write(reqBytes);
                        out.flush();
                        String resp = readHttpResponse(in);
                        assertTrue(resp.startsWith("HTTP/1.1 200"),
                                "dispatchOnEventLoop=" + dispatchOnEventLoop + " 第 " + i
                                        + " 笔 Keep-Alive 请求不应撞 429，实际: " + resp);
                    }
                    // 同时验证异步短路响应（403）也在 writeAndFlush 前释放槽位，连发 50 笔无 429
                    byte[] rejectBytes = ("GET /ka/deny HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    for (int i = 0; i < 50; i++) {
                        out.write(rejectBytes);
                        out.flush();
                        String resp = readHttpResponse(in);
                        assertTrue(resp.startsWith("HTTP/1.1 403"),
                                "dispatchOnEventLoop=" + dispatchOnEventLoop + " 第 " + i
                                        + " 笔异步短路请求不应撞 429，实际: " + resp);
                    }
                } finally {
                    server.shutdown();
                }
            }
            upstream.close();
            upstreamThread.join(2_000);
        } finally {
            pluginPool.shutdownNow();
        }
    }

    @Test
    void streamingLargePostOverSixtyFourKibEchoesIntactOverKeepAlive() throws Exception {
        try (ServerSocket upstream = new ServerSocket(0)) {
            Thread upstreamThread = startEchoUpstream(upstream);
            int port = freePort();
            RouteConfig route = new RouteConfig();
            route.setId("upload-big");
            route.setBusinessPrefix("/upload");
            route.setTargetUrl("http://127.0.0.1:" + upstream.getLocalPort());

            FilterSettings filters = new FilterSettings();
            filters.setAccessLog(false);
            GatewayHttpServer server = GatewayHttpServer.builder(port)
                    .bindHost("127.0.0.1")
                    .routes(List.of(route))
                    .maxContentLengthBytes(2 * 1024 * 1024)
                    .filterSettings(filters)
                    .adminEnabled(false)
                    .traceEnabled(false)
                    .dispatchOnEventLoop(true)
                    .routeOverlayPath(tempDir.resolve("big-post.overlay.json"))
                    .build();
            server.start();
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(10_000);
                OutputStream out = socket.getOutputStream();
                InputStream in = socket.getInputStream();

                // 发送 300 KiB 大包（跨多个 64 KiB chunk）并复用同一连接再发一笔 GET
                int bodyLen = 300 * 1024;
                byte[] payload = new byte[bodyLen];
                for (int i = 0; i < bodyLen; i++) {
                    payload[i] = (byte) ('a' + (i % 26));
                }
                String headers = "POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: "
                        + bodyLen + "\r\nConnection: keep-alive\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.US_ASCII));
                out.write(payload);
                out.flush();

                byte[] echoed = readHttpResponseBody(in);
                assertEquals(bodyLen, echoed.length);
                assertEquals(new String(payload, StandardCharsets.US_ASCII),
                        new String(echoed, StandardCharsets.US_ASCII));

                out.write(("GET /upload HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String followUp = readHttpResponse(in);
                assertTrue(followUp.startsWith("HTTP/1.1 200"));
            } finally {
                server.shutdown();
                upstream.close();
                upstreamThread.join(2_000);
            }
        }
    }

    @Test
    void corsSameOriginZeroAllocScanMatchesRfcSemantics() {
        assertTrue(CorsHandler.isSameOrigin("example.com", "http://example.com"));
        assertTrue(CorsHandler.isSameOrigin("example.com", "http://EXAMPLE.COM:80"));
        assertTrue(CorsHandler.isSameOrigin("example.com:8080", "http://example.com:8080/path?x=1"));
        assertTrue(CorsHandler.isSameOrigin("example.com:443", "https://example.com"));
        assertTrue(CorsHandler.isSameOrigin("[::1]:8080", "http://[::1]:8080"));

        assertFalse(CorsHandler.isSameOrigin("example.com", "https://example.com"));
        assertFalse(CorsHandler.isSameOrigin("example.com:8080", "http://example.com:9090"));
        assertFalse(CorsHandler.isSameOrigin("example.com", "http://evil.com"));
        assertFalse(CorsHandler.isSameOrigin("example.com", "null"));
        assertFalse(CorsHandler.isSameOrigin("example.com", "not a url"));
        assertFalse(CorsHandler.isSameOrigin("example.com", "http://example.com:99999"));
    }

    private static Thread startEchoUpstream(ServerSocket server) {
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread worker = new Thread(() -> handleUpstream(socket), "ka-test-upstream-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ignored) {
                    return;
                }
            }
        }, "ka-test-upstream");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void handleUpstream(Socket socket) {
        try (Socket s = socket) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(10_000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (true) {
                String headers = readHeaders(in);
                if (headers == null) {
                    return;
                }
                int contentLength = parseContentLength(headers);
                byte[] body = contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];
                if (body.length < contentLength) {
                    return;
                }
                String responseHead = "HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                        + "\r\nConnection: keep-alive\r\n\r\n";
                out.write(responseHead.getBytes(StandardCharsets.US_ASCII));
                if (body.length > 0) {
                    out.write(body);
                }
                out.flush();
            }
        } catch (IOException ignored) {
            // upstream socket closed
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            out.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    return out.toString(StandardCharsets.US_ASCII);
                }
            } else {
                state = b == '\r' ? 1 : 0;
            }
        }
        return null;
    }

    private static String readHttpResponse(InputStream in) throws IOException {
        String headers = readHeaders(in);
        if (headers == null) {
            return "";
        }
        int contentLength = parseContentLength(headers);
        byte[] body = contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];
        return headers + new String(body, StandardCharsets.US_ASCII);
    }

    private static byte[] readHttpResponseBody(InputStream in) throws IOException {
        String headers = readHeaders(in);
        if (headers == null) {
            return new byte[0];
        }
        int contentLength = parseContentLength(headers);
        return contentLength > 0 ? in.readNBytes(contentLength) : new byte[0];
    }

    private static int parseContentLength(String headers) {
        for (String line : headers.split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                return Integer.parseInt(line.substring("Content-Length:".length()).trim());
            }
        }
        return 0;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
