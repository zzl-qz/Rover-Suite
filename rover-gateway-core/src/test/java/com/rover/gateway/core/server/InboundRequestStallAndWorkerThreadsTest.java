package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.route.RouteConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证连接级入站半包超时检测（{@link InboundRequestStall}）与 Worker EventLoop 线程数解析策略。
 */
@Timeout(30)
class InboundRequestStallAndWorkerThreadsTest {

    @TempDir
    Path tempDir;

    @Test
    void resolveWorkerThreadsClampsAutoAndHonoursExplicit() {
        assertEquals(2, GatewayHttpServer.resolveWorkerThreads(0, 1));
        assertEquals(2, GatewayHttpServer.resolveWorkerThreads(0, 2));
        assertEquals(8, GatewayHttpServer.resolveWorkerThreads(0, 8));
        assertEquals(16, GatewayHttpServer.resolveWorkerThreads(0, 16));
        assertEquals(16, GatewayHttpServer.resolveWorkerThreads(0, 18));
        assertEquals(16, GatewayHttpServer.resolveWorkerThreads(0, 32));
        assertEquals(1, GatewayHttpServer.resolveWorkerThreads(1, 16));
        assertEquals(6, GatewayHttpServer.resolveWorkerThreads(6, 32));
        assertEquals(24, GatewayHttpServer.resolveWorkerThreads(24, 16));
    }

    @Test
    void stalledPartialBodyClosesConnectionNearShortTimeoutAndTrickleSurvives() throws Exception {
        try (ServerSocket upstream = new ServerSocket(0)) {
            Thread upstreamThread = startBodyEchoUpstream(upstream);
            int port = freePort();
            RouteConfig route = new RouteConfig();
            route.setId("upload");
            route.setBusinessPrefix("/upload");
            route.setTargetUrl("http://127.0.0.1:" + upstream.getLocalPort());

            FilterSettings filters = new FilterSettings();
            filters.setAccessLog(false);
            GatewayOptions options = GatewayOptions.defaults().toBuilder()
                    .requestIdleTimeoutSeconds(1)
                    .workerThreads(2)
                    .build();

            GatewayHttpServer server = GatewayHttpServer.builder(port)
                    .bindHost("127.0.0.1")
                    .routes(List.of(route))
                    .filterSettings(filters)
                    .adminEnabled(false)
                    .traceEnabled(false)
                    .routeOverlayPath(tempDir.resolve("stall-routes.overlay.json"))
                    .options(options)
                    .build();
            server.start();
            try {
                // 1. 客户端只发请求头，声明 64 字节 body 后彻底停发：约 1 秒后必须被服务端主动断开。
                long startNanos = System.nanoTime();
                try (Socket stalled = new Socket("127.0.0.1", port)) {
                    stalled.setSoTimeout(5_000);
                    OutputStream out = stalled.getOutputStream();
                    out.write(("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 64\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    InputStream in = stalled.getInputStream();
                    try {
                        while (in.read() != -1) {
                            // wait until server closes stalled connection
                        }
                    } catch (IOException ignored) {
                        // RST/closed proves server terminated stalled connection
                    }
                }
                long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
                assertTrue(
                        elapsedMillis >= 900 && elapsedMillis <= 3_500,
                        "1 秒短超时应在 [900ms, 3500ms] 内断开半包连接，实际=" + elapsedMillis + "ms");

                // 2. 客户端持续分片发送（每 350ms 发 1 字节，总计 1.4s > 1s 超时），每次 chunk 刷新截止时刻。
                try (Socket trickle = new Socket("127.0.0.1", port)) {
                    trickle.setSoTimeout(5_000);
                    OutputStream out = trickle.getOutputStream();
                    out.write(("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    for (int i = 0; i < 4; i++) {
                        Thread.sleep(350);
                        out.write('a');
                        out.flush();
                    }
                    String first = readHttpResponse(trickle.getInputStream());
                    assertTrue(first.contains("HTTP/1.1 200") && first.endsWith("aaaa"),
                            "持续发送分片不应触发半包断连，收到：" + first);

                    // 同一条 Keep-Alive 连接上继续发第二个完整请求，验证连接可继续复用。
                    out.write(("GET /upload HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    String second = new String(trickle.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                    assertTrue(second.contains("HTTP/1.1 200"), "Keep-Alive 复用请求应成功，收到：" + second);
                }
            } finally {
                server.shutdown();
                upstream.close();
                upstreamThread.join(2_000);
            }
        }
    }

    private static Thread startBodyEchoUpstream(ServerSocket server) {
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread worker = new Thread(() -> handleUpstreamSocket(socket), "stall-test-upstream-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ignored) {
                    return;
                }
            }
        }, "stall-test-upstream");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void handleUpstreamSocket(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5_000);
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
                out.write(body);
                out.flush();
            }
        } catch (IOException ignored) {
            // expected when stalled client disconnects
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            sb.append((char) b);
            int len = sb.length();
            if (len >= 4 && sb.charAt(len - 4) == '\r' && sb.charAt(len - 3) == '\n'
                    && sb.charAt(len - 2) == '\r' && sb.charAt(len - 1) == '\n') {
                return sb.toString();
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
