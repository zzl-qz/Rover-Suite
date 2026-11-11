package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.config.GatewaySystemProperties;
import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerKeepAliveHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * SSE / WebSocket 代理的“生产场景”测试。
 *
 * <p>和 GatewayStreamingProxyIntegrationTest 的区别：
 * <ul>
 *   <li>入站管道与 GatewayHttpServer.start() 完全一致（空闲检测、KeepAlive、CORS 都在），
 *       并使用平台原生 IoTransport；</li>
 *   <li>客户端用 JDK 自带的 HttpClient / WebSocket（真实 RFC 6455 实现），不是手搓帧；</li>
 *   <li>覆盖长连接、超时、断连、反压、并发、资源泄漏、实例故障等真实线上会碰到的情形。</li>
 * </ul>
 */
@Timeout(90)
class GatewayStreamingProductionScenariosTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @TempDir
    Path directory;

    private final Map<String, String> savedProps = new HashMap<>();
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanup() {
        for (AutoCloseable closeable : closeables) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
        closeables.clear();
        savedProps.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
        savedProps.clear();
    }

    // ------------------------------------------------------------------ SSE

    @Test
    void routesWithoutExplicitIdsStillProxyHttpSseAndWebSocket() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            if (request.path().endsWith("/plain")) {
                return plain(socket.getOutputStream(), 200, "ok", true);
            }
            sseHeaders(socket.getOutputStream(), "");
            chunk(socket.getOutputStream(), "data: ready\n\n");
            endChunks(socket.getOutputStream());
            return true;
        });
        WsUpstream wsUp = wsUpstream();
        Gw gw = startGateway(List.of(route(null, "/sse", "", up.port()),
                route(null, "/rt", "/rt", wsUp.port())), null, 3000);
        HttpClient http = httpClient();
        var plainResponse = http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, plainResponse.statusCode());
        assertEquals("ok", plainResponse.body());
        var stream = http.send(get(gw.port(), "/sse/stream"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, stream.statusCode());
        assertEquals("data: ready\n\n", stream.body());
        WsClient listener = new WsClient();
        WebSocket ws = connect(http, gw.port(), "/rt/ws", listener, b -> { });
        ws.sendText("ready", true).get(5, TimeUnit.SECONDS);
        assertEquals("ready", listener.texts.poll(5, TimeUnit.SECONDS));
        ws.sendClose(1000, "done").get(5, TimeUnit.SECONDS);
        listener.closed.get(5, TimeUnit.SECONDS);
    }

    @Test
    void sseHeartbeatStreamOutlivesRequestTimeoutAndEachEventIsFlushedImmediately() throws Exception {
        AtomicLongArray sentAt = new AtomicLongArray(10);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            for (int i = 0; i < 10; i++) {
                Thread.sleep(300);
                chunk(out, ": heartbeat\n\n");
                sentAt.set(i, System.nanoTime());
                chunk(out, "id: " + i + "\ndata: tick-" + i + "\n\n");
            }
            endChunks(out);
            return true;
        });
        // 网关 requestTimeout 只有 1s：SSE 必须不受它约束，否则 3s 的流会被切断
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 1000);

        long started = System.nanoTime();
        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"));

        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        int events = 0;
        long maxLagMillis = 0;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data: tick-")) {
                assertEquals("data: tick-" + events, line);
                long lag = (System.nanoTime() - sentAt.get(events)) / 1_000_000;
                maxLagMillis = Math.max(maxLagMillis, lag);
                events++;
            }
        }
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        assertEquals(10, events, "流被提前切断，elapsed=" + elapsedMillis + "ms");
        assertTrue(elapsedMillis >= 2800, "流应该持续整整 3s，elapsed=" + elapsedMillis);
        assertTrue(maxLagMillis < 500, "事件应该逐条即时 flush，而不是攒批；最大延迟=" + maxLagMillis + "ms");
    }

    @Test
    void sseForwardsRequestHeadersKeepsResponseHeadersAndSurvivesUtf8SplitAcrossChunks() throws Exception {
        byte[] event = "data: 你好，世界\n\n".getBytes(StandardCharsets.UTF_8);
        int split = "data: ".length() + 1; // 切在“你”的 3 个字节中间
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, Arrays.copyOfRange(event, 0, split));
            Thread.sleep(80);
            chunk(out, Arrays.copyOfRange(event, split, event.length));
            endChunks(out);
            return true;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/stream?topic=a&cursor=9",
                        "Accept", "text/event-stream",
                        "Last-Event-ID", "42",
                        "Authorization", "Bearer secret-token"),
                HttpResponse.BodyHandlers.ofInputStream());
        byte[] body = response.body().readAllBytes();

        assertArrayEquals(event, body, "多字节字符被切在 chunk 中间时也必须无损透传");
        assertEquals("no-cache", response.headers().firstValue("cache-control").orElse(null));
        assertEquals("no", response.headers().firstValue("x-accel-buffering").orElse(null));

        RawRequest seen = up.requests.get(0);
        assertEquals("GET /sse/stream?topic=a&cursor=9 HTTP/1.1", seen.line());
        assertEquals("42", seen.header("last-event-id"));
        assertEquals("Bearer secret-token", seen.header("authorization"));
        assertEquals("text/event-stream", seen.header("accept"));
        assertNotNull(seen.header("x-forwarded-for"));
    }

    @Test
    void sseStreamLargerThanTheOrdinaryResponseCapIsNotCut() throws Exception {
        long total = 24L * 1024 * 1024; // 普通响应硬上限 16MiB，SSE 不应受限
        byte[] block = new byte[32 * 1024];
        Arrays.fill(block, (byte) 'x');
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            for (long sent = 0; sent < total; sent += block.length) {
                chunk(out, block);
            }
            endChunks(out);
            return true;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/big", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        long received = 0;
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = response.body().read(buffer)) >= 0) {
            received += read;
        }
        assertEquals(total, received);
    }

    @Test
    void sseClientDisconnectByFinReleasesUpstreamAndInflightPermit() throws Exception {
        clientDisconnectReleasesResources(false);
    }

    @Test
    void sseClientDisconnectByResetReleasesUpstreamAndInflightPermit() throws Exception {
        clientDisconnectReleasesResources(true);
    }

    private void clientDisconnectReleasesResources(boolean reset) throws Exception {
        CountDownLatch upstreamNoticedClose = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, "data: first\n\n");
            Thread watcher = new Thread(() -> {
                try {
                    while (in.read() != -1) {
                        // 上游正常不会收到更多字节；读到 EOF 说明网关把上游连接关了
                    }
                } catch (IOException ignored) {
                    // reset 同样算关闭
                }
                upstreamNoticedClose.countDown();
            });
            watcher.setDaemon(true);
            watcher.start();
            while (upstreamNoticedClose.getCount() > 0) {
                try {
                    chunk(out, "data: tick\n\n");
                } catch (IOException closed) {
                    upstreamNoticedClose.countDown();
                    break;
                }
                Thread.sleep(100);
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        Socket client = rawSseConnect(gw.port(), "/sse/live");
        readUntil(client.getInputStream(), "data: first");
        // 识别为事件流后在途名额提前归还：长连接订阅不能挤占普通请求的名额。
        assertEquals(0, gw.runtime.inflightUsed(), "SSE 流存活期间不应占用在途名额");
        if (reset) {
            client.setSoLinger(true, 0);
        }
        client.close();

        assertTrue(upstreamNoticedClose.await(5, TimeUnit.SECONDS), "客户端走了，网关必须尽快拆掉上游连接");
        awaitTrue("在途名额归零", 5000, () -> gw.runtime.inflightUsed() == 0);
    }

    @Test
    void sseUpstreamDiesMidStreamClientSeesTerminationAndGatewayStaysHealthy() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, "data: before-crash\n\n");
            Thread.sleep(200);
            socket.setSoLinger(true, 0); // 模拟进程崩溃：RST，没有结束分块
            socket.close();
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        long started = System.nanoTime();
        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        assertEquals("data: before-crash", reader.readLine());
        try {
            while (reader.readLine() != null) {
                // 读到 EOF 或异常都算“客户端感知到断流”
            }
        } catch (IOException expected) {
            // 截断的 chunked 响应：JDK 以 IOException 形式报告
        }
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMillis < 4000, "断流必须被快速传递给客户端，而不是等超时；elapsed=" + elapsedMillis);
        awaitTrue("在途名额归零", 5000, () -> gw.runtime.inflightUsed() == 0);

        HttpResponse<String> after = httpClient().send(
                get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, after.statusCode(), "上游中途崩溃不能毒化连接池");
        assertEquals("ok", after.body());
    }

    @Test
    void sseSilentStreamIsClosedByIdleTimeoutAndUpstreamIsReleased() throws Exception {
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        CountDownLatch upstreamNoticedClose = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, "data: only-one\n\n");
            try {
                while (in.read() != -1) {
                    // 之后上游一直沉默
                }
            } catch (IOException ignored) {
                // closed
            }
            upstreamNoticedClose.countDown();
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/silent", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        assertEquals("data: only-one", reader.readLine());
        long waitStart = System.nanoTime();
        try {
            while (reader.readLine() != null) {
                // drain
            }
        } catch (IOException expected) {
            // idle close
        }
        long closedAfter = (System.nanoTime() - waitStart) / 1_000_000;
        assertTrue(closedAfter >= 1500 && closedAfter <= 6000, "应在约 2s 空闲后关闭，实际 " + closedAfter + "ms");
        assertTrue(upstreamNoticedClose.await(3, TimeUnit.SECONDS));
        awaitTrue("在途名额归零", 3000, () -> gw.runtime.inflightUsed() == 0);
    }

    @Test
    void sseHeartbeatsKeepAnIdleTimeoutStreamAlive() throws Exception {
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            for (int i = 0; i < 8; i++) {
                chunk(out, ": hb\n\n");
                Thread.sleep(800);
            }
            chunk(out, "data: done\n\n");
            endChunks(out);
            return true;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/hb", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(body.endsWith("data: done\n\n"), "有心跳的流超过空闲超时也应存活，body=" + body);
    }

    @Test
    void sseSlowConsumerBackpressuresTheUpstreamInsteadOfBufferingInGatewayMemory() throws Exception {
        AtomicLong written = new AtomicLong();
        AtomicBoolean stop = new AtomicBoolean();
        long cap = 512L * 1024 * 1024;
        byte[] block = new byte[64 * 1024];
        Arrays.fill(block, (byte) 'z');
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            while (!stop.get() && written.get() < cap) {
                chunk(out, block);
                written.addAndGet(block.length);
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        Socket client = new Socket();
        client.setReceiveBufferSize(4096);
        client.connect(new InetSocketAddress("127.0.0.1", gw.port()));
        client.setSoTimeout(15000);
        client.getOutputStream().write(("GET /sse/flood HTTP/1.1\r\nHost: x\r\nAccept: text/event-stream\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        client.getOutputStream().flush();
        readUntil(client.getInputStream(), "\r\n\r\n");

        Thread.sleep(3000); // 客户端不读，上游疯狂写
        long whileClientStalled = written.get();
        assertTrue(whileClientStalled < 64L * 1024 * 1024,
                "慢客户端不读时，上游被允许写出 " + (whileClientStalled >> 20)
                        + " MiB，说明网关在内存里无限缓冲（缺少反压）");

        // 客户端恢复读取后，流量应继续推进
        byte[] buffer = new byte[64 * 1024];
        long drained = 0;
        InputStream in = client.getInputStream();
        while (drained < 8L * 1024 * 1024) {
            int read = in.read(buffer);
            assertTrue(read > 0);
            drained += read;
        }
        awaitTrue("恢复读取后上游继续写", 5000, () -> written.get() > whileClientStalled + (1 << 20));
        stop.set(true);
        client.close();
    }

    @Test
    void sseWithoutChunkedEncodingReadUntilCloseStillStreams() throws Exception {
        // 很多简易后端（Flask/Node 原生 http）会用 HTTP/1.0 风格：无 Content-Length、无 chunked、Connection: close
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            for (int i = 0; i < 3; i++) {
                out.write(("data: raw-" + i + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(100);
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<InputStream> response = httpClient().send(
                get(gw.port(), "/sse/legacy", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("data: raw-0\n\ndata: raw-1\n\ndata: raw-2\n\n", body);
        awaitTrue("在途名额归零", 3000, () -> gw.runtime.inflightUsed() == 0);
    }

    @Test
    void sseEndingNormallyLeavesTheClientConnectionReusable() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, "data: bye\n\n");
            endChunks(out);
            return true;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        try (Socket client = new Socket("127.0.0.1", gw.port())) {
            client.setSoTimeout(5000);
            OutputStream out = client.getOutputStream();
            out.write("GET /sse/once HTTP/1.1\r\nHost: x\r\nAccept: text/event-stream\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String first = readUntil(client.getInputStream(), "0\r\n\r\n");
            assertTrue(first.contains("data: bye"), first);

            out.write("GET /sse/plain HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String second = readUntil(client.getInputStream(), "ok");
            assertTrue(second.startsWith("HTTP/1.1 200"), "同一条连接在 SSE 结束后必须能继续发请求: " + second);
        }
    }

    @Test
    void finiteSseUnderBackpressureDoesNotLeaveThePooledConnectionPaused() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch respond = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            requested.countDown();
            assertTrue(respond.await(5, TimeUnit.SECONDS));
            // 头、事件和结束块同批到达，流可以在反压任务执行前结束。
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\nb\r\ndata: bye\n\n\r\n0\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return true;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 1500);
        try (Socket client = new Socket("127.0.0.1", gw.port())) {
            client.setSoTimeout(5000);
            OutputStream out = client.getOutputStream();
            out.write("GET /sse/once HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            Channel downstream = gw.clients.get(0);
            // 用 Netty 的可写标记确定性模拟慢客户端，不依赖操作系统 TCP 缓冲区大小。
            downstream.eventLoop().submit(() -> downstream.unsafe().outboundBuffer()
                    .setUserDefinedWritability(1, false)).sync();
            respond.countDown();
            assertTrue(readUntil(client.getInputStream(), "0\r\n\r\n").contains("data: bye"));
            awaitTrue("SSE 交换结束", 3000, () -> gw.runtime.inflightUsed() == 0);
            downstream.eventLoop().submit(() -> { }).sync();
            downstream.eventLoop().submit(() -> { }).sync();
            downstream.eventLoop().submit(() -> downstream.unsafe().outboundBuffer()
                    .setUserDefinedWritability(1, true)).sync();
            out.write("GET /sse/plain HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String second = readUntil(client.getInputStream(), "\r\n\r\n");
            assertTrue(second.startsWith("HTTP/1.1 200"), second);
            assertEquals("ok", new String(client.getInputStream().readNBytes(2), StandardCharsets.US_ASCII));
            assertEquals(1, up.sockets.size(), "应复用同一条上游连接");
        } finally {
            respond.countDown();
        }
    }

    @Test
    void sseUpstreamErrorStatusIsForwardedUntouched() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) ->
                plain(socket.getOutputStream(), 401, "{\"error\":\"token expired\"}", true));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpResponse<String> response = httpClient().send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode());
        assertEquals("{\"error\":\"token expired\"}", response.body());
    }

    @Test
    void manyIdleSseStreamsMustNotStarveOrdinaryTraffic() throws Exception {
        // 线上典型：成百上千个页面开着 SSE 等推送，同一个网关还要处理普通 API。
        setProp(GatewaySystemProperties.MAX_INFLIGHT, "16");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            while (!release.await(200, TimeUnit.MILLISECONDS)) {
                chunk(out, ": hb\n\n");
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        HttpClient http = httpClient();
        List<InputStream> streams = new ArrayList<>();
        for (int i = 0; i < 40; i++) { // 远超 maxInflight=16
            HttpResponse<InputStream> response = http.send(
                    get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode(), "第 " + (i + 1) + " 条 SSE 流被拒绝");
            streams.add(response.body());
        }
        HttpResponse<String> ordinary = http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ordinary.statusCode(), "长连接 SSE 占满了在途闸门，普通请求被 503: " + ordinary.body());
        release.countDown();
        for (InputStream stream : streams) {
            stream.close();
        }
    }

    @Test
    void sseCrossOriginBrowserGetsCorsHeaderOnTheStream() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, "data: hi\n\n");
            endChunks(out);
            return true;
        });
        CorsSettings cors = new CorsSettings();
        cors.setEnabled(true);
        cors.setAllowedOrigins(new ArrayList<>(List.of("https://app.example.com")));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), cors, 3000);

        HttpResponse<String> allowed = httpClient().send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream", "Origin", "https://app.example.com"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, allowed.statusCode());
        assertEquals("https://app.example.com",
                allowed.headers().firstValue("access-control-allow-origin").orElse(null));
        assertEquals("data: hi\n\n", allowed.body());

        HttpResponse<String> denied = httpClient().send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream", "Origin", "https://evil.example.com"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, denied.statusCode());
    }

    @Test
    void sseSurvivesOneDeadInstanceWhenRetryIsEnabled() throws Exception {
        RawUpstream live = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, "data: from-live\n\n");
            endChunks(out);
            return true;
        });
        int deadPort = closedPort();
        FilterSettings filters = new FilterSettings();
        filters.getRetry().setEnabled(true);
        RouteConfig route = route("sse", "/sse", "", live.port());
        route.setTargetUrl(null);
        route.setTargetUrls(new ArrayList<>(List.of(
                "http://127.0.0.1:" + deadPort, "http://127.0.0.1:" + live.port())));
        Gw gw = startGateway(List.of(route), null, 3000, filters);

        HttpClient http = httpClient();
        for (int i = 0; i < 12; i++) {
            HttpResponse<String> response = http.send(
                    get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), "第 " + i + " 次请求落到死实例后没有换台: " + response.body());
            assertEquals("data: from-live\n\n", response.body());
        }
    }

    // ------------------------------------------------------------ WebSocket

    @Test
    void websocketCarriesAuthHeadersQueryStringSubprotocolAndBothFrameTypes() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws?token=abc&room=1", client,
                b -> b.subprotocols("chat.v1", "other")
                        .header("Authorization", "Bearer t0k")
                        .header("Cookie", "sid=1"));
        assertEquals("chat.v1", ws.getSubprotocol());

        String text = "héllo 世界 \uD83D\uDE00";
        ws.sendText(text, true).get(5, TimeUnit.SECONDS);
        assertEquals(text, client.texts.poll(5, TimeUnit.SECONDS));

        byte[] binary = new byte[4096];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) i;
        }
        ws.sendBinary(ByteBuffer.wrap(binary), true).get(5, TimeUnit.SECONDS);
        assertArrayEquals(binary, client.binaries.poll(5, TimeUnit.SECONDS));

        var handshake = up.handshakes.get(0);
        assertEquals("/ws?token=abc&room=1", handshake.requestUri(), "stripPrefix 之后 path 与 query 都要原样到达上游");
        assertEquals("Bearer t0k", handshake.requestHeaders().get("Authorization"));
        assertEquals("sid=1", handshake.requestHeaders().get("Cookie"));
        ws.sendClose(1000, "ok");
    }

    @Test
    void websocketRecognizesUpgradeAcrossMultipleConnectionHeaders() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        try (Socket client = new Socket("127.0.0.1", gw.port())) {
            client.setSoTimeout(5000);
            client.getOutputStream().write(("GET /rt/ws HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: keep-alive\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            String headers = readUntil(client.getInputStream(), "\r\n\r\n");
            assertTrue(headers.startsWith("HTTP/1.1 101"), headers);
        }
        awaitTrue("WebSocket 名额释放", 3000, () -> gw.runtime.getProxyClient().getActiveWebSocketCount() == 0);
    }

    @Test
    void websocketForwardsGreetingSentWithUpstreamUpgrade() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            byte[] challenge = (request.header("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                    .getBytes(StandardCharsets.US_ASCII);
            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(challenge));
            ByteArrayOutputStream greeting = new ByteArrayOutputStream();
            greeting.writeBytes(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            greeting.write(0x81);
            greeting.write("welcome".length());
            greeting.writeBytes("welcome".getBytes(StandardCharsets.US_ASCII));
            greeting.writeTo(socket.getOutputStream());
            socket.getOutputStream().flush();
            in.read();
            return false;
        });
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        try {
            assertEquals("welcome", client.texts.poll(5, TimeUnit.SECONDS));
        } finally {
            ws.abort();
        }
    }

    @Test
    void websocketLargeFragmentedAndOversizedMessages() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        HttpClient http = httpClient();

        // 900 KiB 单帧：低于 1 MiB 帧上限，必须无损
        WsClient client = new WsClient();
        WebSocket ws = connect(http, gw.port(), "/rt/ws", client, b -> { });
        byte[] big = new byte[900 * 1024];
        new java.util.Random(7).nextBytes(big);
        ws.sendBinary(ByteBuffer.wrap(big), true).get(10, TimeUnit.SECONDS);
        assertArrayEquals(big, client.binaries.poll(10, TimeUnit.SECONDS));

        // 分片消息（FIN=0 的多帧）必须被透明转发并由上游重组
        ws.sendText("part-1|", false).get(5, TimeUnit.SECONDS);
        ws.sendText("part-2|", false).get(5, TimeUnit.SECONDS);
        ws.sendText("part-3", true).get(5, TimeUnit.SECONDS);
        assertEquals("part-1|part-2|part-3", client.texts.poll(5, TimeUnit.SECONDS));
        ws.sendClose(1000, "ok");

        // 超过 1 MiB 的单帧：网关应当用协议方式拒绝（1009）并回收两端连接，而不是崩溃/泄漏
        WsClient oversized = new WsClient();
        WebSocket ws2 = connect(http, gw.port(), "/rt/ws", oversized, b -> { });
        awaitTrue("第二个会话建立", 3000, () -> up.open.get() == 1);
        byte[] tooBig = new byte[2 * 1024 * 1024];
        try {
            ws2.sendBinary(ByteBuffer.wrap(tooBig), true).get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 对端可能在发送过程中就关闭
        }
        CloseInfo close = oversized.closed.get(10, TimeUnit.SECONDS);
        assertTrue(close.code == 1009 || close.code == -1, "期望 1009 或连接终止，实际 " + close);
        awaitTrue("上游连接被回收", 5000, () -> up.open.get() == 0);
    }

    @Test
    void websocketPingPongWorksInBothDirections() throws Exception {
        WsUpstream up = wsUpstream();
        up.onOpen = ctx -> ctx.executor().schedule(
                () -> ctx.writeAndFlush(new PingWebSocketFrame(Unpooled.copiedBuffer("srv", StandardCharsets.UTF_8))),
                200, TimeUnit.MILLISECONDS);
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        awaitTrue("上游发的 ping 到达客户端", 5000, () -> client.pings.get() >= 1);
        awaitTrue("客户端自动回的 pong 回到上游", 5000, () -> up.pongs.get() >= 1);

        ws.sendPing(ByteBuffer.wrap("cli".getBytes(StandardCharsets.UTF_8))).get(5, TimeUnit.SECONDS);
        awaitTrue("客户端 ping 触发的 pong 回到客户端", 5000, () -> client.pongs.get() >= 1);
        ws.sendClose(1000, "ok");
    }

    @Test
    void websocketCloseHandshakeIsRelayedAndReleasesBothSidesInBothDirections() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        HttpClient http = httpClient();

        // 客户端主动关闭
        WsClient a = new WsClient();
        WebSocket wa = connect(http, gw.port(), "/rt/ws", a, b -> { });
        awaitTrue("上游会话建立", 3000, () -> up.open.get() == 1);
        wa.sendClose(1000, "bye").get(5, TimeUnit.SECONDS);
        assertEquals(1000, a.closed.get(5, TimeUnit.SECONDS).code);
        awaitTrue("上游会话释放", 3000, () -> up.open.get() == 0);

        // 上游主动关闭，带自定义关闭码与原因（例如维护下线）
        up.onFrame = (ctx, frame) -> {
            if (frame instanceof TextWebSocketFrame text && "shutdown".equals(text.text())) {
                ctx.writeAndFlush(new CloseWebSocketFrame(4001, "maintenance"));
            }
        };
        WsClient b = new WsClient();
        WebSocket wb = connect(http, gw.port(), "/rt/ws", b, builder -> { });
        wb.sendText("shutdown", true).get(5, TimeUnit.SECONDS);
        CloseInfo close = b.closed.get(5, TimeUnit.SECONDS);
        assertEquals(4001, close.code);
        assertEquals("maintenance", close.reason);
        awaitTrue("上游会话释放", 3000, () -> up.open.get() == 0);
    }

    @Test
    void websocketAbruptDisconnectsOnEitherSideAreNoticedAndCleanedUp() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        // 客户端直接掐线（手机断网/浏览器崩溃）：没有 Close 帧，甚至是 RST
        Socket raw = rawWsHandshake(gw.port(), "/rt/ws");
        awaitTrue("上游会话建立", 3000, () -> up.open.get() == 1);
        raw.setSoLinger(true, 0);
        raw.close();
        awaitTrue("客户端掐线后上游连接被回收", 5000, () -> up.open.get() == 0);

        // 上游进程崩溃：直接关 TCP
        up.onFrame = (ctx, frame) -> {
            if (frame instanceof TextWebSocketFrame text && "die".equals(text.text())) {
                ctx.channel().close();
            }
        };
        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        ws.sendText("die", true).get(5, TimeUnit.SECONDS);
        client.closed.get(5, TimeUnit.SECONDS);
        awaitTrue("上游已断", 3000, () -> up.open.get() == 0);
    }

    @Test
    void websocketPushOnlyFeedIsNotKilledByIdleTimeout() throws Exception {
        // 行情/通知推送：浏览器只收不发。只要上游在持续推，会话就不能被判空闲。
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        WsUpstream up = wsUpstream();
        up.onOpen = ctx -> ctx.executor().scheduleAtFixedRate(
                () -> ctx.writeAndFlush(new TextWebSocketFrame("tick")), 0, 500, TimeUnit.MILLISECONDS);
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        Thread.sleep(6000);
        assertFalse(client.closed.isDone(), "推送不断的会话被空闲超时误杀: " + client.closed.getNow(null));
        assertTrue(client.texts.size() >= 8, "收到的推送太少: " + client.texts.size());
        ws.sendClose(1000, "ok");
    }

    @Test
    void websocketUploadOnlyFeedIsNotKilledByIdleTimeout() throws Exception {
        // 终端上报/日志上传：客户端持续发，上游只消费不回。会话同样不能被误判空闲。
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        WsUpstream up = wsUpstream();
        up.onFrame = (ctx, frame) -> { };
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        for (int i = 0; i < 12; i++) {
            ws.sendText("telemetry-" + i, true).get(5, TimeUnit.SECONDS);
            Thread.sleep(500);
        }
        assertFalse(client.closed.isDone(), "持续上报的会话被空闲超时误杀: " + client.closed.getNow(null));
        assertEquals(1, up.open.get());
        ws.sendClose(1000, "ok");
    }

    @Test
    void websocketCompletelyIdleSessionIsClosedAndPingKeepsItAlive() throws Exception {
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        HttpClient http = httpClient();

        // 完全沉默：约 2s 后被回收
        WsClient silent = new WsClient();
        connect(http, gw.port(), "/rt/ws", silent, b -> { });
        long start = System.nanoTime();
        silent.closed.get(8, TimeUnit.SECONDS);
        long closedAfter = (System.nanoTime() - start) / 1_000_000;
        assertTrue(closedAfter >= 1500 && closedAfter <= 6500, "应在约 2s 空闲后关闭，实际 " + closedAfter + "ms");
        awaitTrue("上游连接释放", 3000, () -> up.open.get() == 0);

        // 每 700ms 一个 ping：用于穿透 LB/NAT 的标准做法，必须续命
        WsClient pinger = new WsClient();
        WebSocket ws = connect(http, gw.port(), "/rt/ws", pinger, b -> { });
        for (int i = 0; i < 8; i++) {
            ws.sendPing(ByteBuffer.wrap(new byte[] {1})).get(5, TimeUnit.SECONDS);
            Thread.sleep(700);
        }
        assertFalse(pinger.closed.isDone(), "心跳 ping 没能续命: " + pinger.closed.getNow(null));
        ws.sendClose(1000, "ok");
    }

    @Test
    void websocketConnectionLimitIsEnforcedAndSlotsAreNeverLeaked() throws Exception {
        setProp(GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS, "3");
        WsUpstream up = wsUpstream();
        up.onFrame = (ctx, frame) -> {
            if (frame instanceof TextWebSocketFrame text && "die".equals(text.text())) {
                ctx.channel().close();
            } else if (frame instanceof TextWebSocketFrame text && "close".equals(text.text())) {
                ctx.writeAndFlush(new CloseWebSocketFrame(4000, "server-close"));
            }
        };
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        HttpClient http = httpClient();

        // 各种结束方式各来 12 轮；若某种路径漏还名额，限制只有 3，很快就会开始被 503
        for (int round = 0; round < 12; round++) {
            // 1) 客户端正常关闭
            WsClient clean = new WsClient();
            WebSocket w1 = connect(http, gw.port(), "/rt/ws", clean, b -> { });
            w1.sendClose(1000, "bye").get(5, TimeUnit.SECONDS);
            clean.closed.get(5, TimeUnit.SECONDS);

            // 2) 客户端掐线
            Socket raw = rawWsHandshake(gw.port(), "/rt/ws");
            raw.setSoLinger(true, 0);
            raw.close();

            // 3) 上游崩溃
            WsClient crashed = new WsClient();
            WebSocket w3 = connect(http, gw.port(), "/rt/ws", crashed, b -> { });
            w3.sendText("die", true).get(5, TimeUnit.SECONDS);
            crashed.closed.get(5, TimeUnit.SECONDS);

            // 4) 上游主动 Close
            WsClient serverClosed = new WsClient();
            WebSocket w4 = connect(http, gw.port(), "/rt/ws", serverClosed, b -> { });
            w4.sendText("close", true).get(5, TimeUnit.SECONDS);
            serverClosed.closed.get(5, TimeUnit.SECONDS);

            // 5) 上游拒绝握手
            up.rejectStatus = 403;
            assertEquals(403, handshakeFailure(http, gw.port(), "/rt/ws"));
            up.rejectStatus = 0;
        }

        // 名额恢复后应能同时开满 3 个，第 4 个才被 503
        awaitTrue("所有会话回收", 5000, () -> up.open.get() == 0);
        List<WebSocket> held = new ArrayList<>();
        List<WsClient> heldClients = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            WsClient c = new WsClient();
            heldClients.add(c);
            held.add(connectWithRetry(http, gw.port(), "/rt/ws", c, 5000));
        }
        assertEquals(503, handshakeFailure(http, gw.port(), "/rt/ws"), "超过 maxWebSocketConnections 应返回 503");
        held.get(0).sendClose(1000, "free-one").get(5, TimeUnit.SECONDS);
        heldClients.get(0).closed.get(5, TimeUnit.SECONDS);
        WsClient replacement = new WsClient();
        WebSocket again = connectWithRetry(http, gw.port(), "/rt/ws", replacement, 5000);
        again.sendClose(1000, "ok");
        held.get(1).sendClose(1000, "ok");
        held.get(2).sendClose(1000, "ok");
    }

    @Test
    void websocketHandshakeFailuresAreReportedWithMeaningfulStatuses() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 2000);
        HttpClient http = httpClient();

        up.rejectStatus = 401; // 上游鉴权失败，应原样把 401 给客户端而不是吞成 502
        assertEquals(401, handshakeFailure(http, gw.port(), "/rt/ws"));
        up.rejectStatus = 0;

        assertEquals(404, handshakeFailure(http, gw.port(), "/not-routed/ws"), "没有匹配路由");

        up.blackhole = true; // 上游接受连接但永不应答握手
        long start = System.nanoTime();
        assertEquals(502, handshakeFailure(http, gw.port(), "/rt/ws"));
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsed < 6000, "握手超时应在 requestTimeout 附近触发，实际 " + elapsed + "ms");
        up.blackhole = false;

        Gw deadGateway = startGateway(List.of(route("dead", "/rt", "/rt", closedPort())), null, 2000);
        assertEquals(502, handshakeFailure(http, deadGateway.port(), "/rt/ws"), "上游宕机");
        awaitTrue("握手失败不占在途名额", 3000, () -> gw.runtime.inflightUsed() == 0);
    }

    @Test
    void websocketHundredsOfConcurrentSessionsKeepMessagesIsolatedAndOrdered() throws Exception {
        setProp(GatewaySystemProperties.MAX_INFLIGHT, "1000");
        setProp(GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS, "1000");
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 5000);
        HttpClient http = httpClient();

        int sessions = 150;
        int messages = 30;
        ExecutorService pool = Executors.newFixedThreadPool(48);
        closeables.add(pool::shutdownNow);
        List<Future<Void>> futures = new ArrayList<>();
        for (int s = 0; s < sessions; s++) {
            int id = s;
            futures.add(pool.submit((Callable<Void>) () -> {
                WsClient client = new WsClient();
                WebSocket ws = connect(http, gw.port(), "/rt/ws?s=" + id, client, b -> { });
                for (int m = 0; m < messages; m++) {
                    String payload = "s" + id + "-m" + m + "-" + "x".repeat(m * 11);
                    ws.sendText(payload, true).get(15, TimeUnit.SECONDS);
                    assertEquals(payload, client.texts.poll(15, TimeUnit.SECONDS));
                }
                ws.sendClose(1000, "done").get(5, TimeUnit.SECONDS);
                client.closed.get(10, TimeUnit.SECONDS);
                return null;
            }));
        }
        for (Future<Void> future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }
        awaitTrue("全部会话回收", 5000, () -> up.open.get() == 0);
    }

    @Test
    void websocketSlowClientBackpressuresTheUpstreamFlood() throws Exception {
        AtomicLong written = new AtomicLong();
        long cap = 512L * 1024 * 1024;
        WsUpstream up = wsUpstream();
        up.onOpen = ctx -> {
            byte[] block = new byte[64 * 1024];
            Runnable pump = new Runnable() {
                @Override
                public void run() {
                    Channel channel = ctx.channel();
                    while (channel.isActive() && channel.isWritable() && written.get() < cap) {
                        channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(block)));
                        written.addAndGet(block.length);
                    }
                    if (channel.isActive() && written.get() < cap) {
                        ctx.executor().schedule(this, 2, TimeUnit.MILLISECONDS);
                    }
                }
            };
            ctx.executor().execute(pump);
        };
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        client.throttle = true; // 只消费第一条，之后不再 request()
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        Thread.sleep(3000);
        long whileStalled = written.get();
        assertTrue(whileStalled < 64L * 1024 * 1024,
                "客户端不消费时上游仍被允许写出 " + (whileStalled >> 20) + " MiB，WebSocket 缺少反压");

        ws.request(1_000_000);
        awaitTrue("恢复消费后继续推进", 8000, () -> written.get() > whileStalled + (8L << 20));
        ws.abort();
    }

    @Test
    void websocketCrossOriginHandshakeHonoursCorsAllowList() throws Exception {
        WsUpstream up = wsUpstream();
        CorsSettings cors = new CorsSettings();
        cors.setEnabled(true);
        cors.setAllowedOrigins(new ArrayList<>(List.of("https://app.example.com")));
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), cors, 3000);
        HttpClient http = httpClient();

        WsClient allowed = new WsClient();
        WebSocket ws = connect(http, gw.port(), "/rt/ws", allowed, b -> b.header("Origin", "https://app.example.com"));
        ws.sendText("hi", true).get(5, TimeUnit.SECONDS);
        assertEquals("hi", allowed.texts.poll(5, TimeUnit.SECONDS));
        assertEquals("https://app.example.com", up.handshakes.get(0).requestHeaders().get("Origin"));
        ws.sendClose(1000, "ok");

        int deniedStatus = handshakeFailure(http, gw.port(), "/rt/ws", b -> b.header("Origin", "https://evil.example.com"));
        assertEquals(403, deniedStatus);
    }

    @Test
    void websocketSurvivesOneDeadInstanceWhenRetryIsEnabled() throws Exception {
        WsUpstream up = wsUpstream();
        int deadPort = closedPort();
        FilterSettings filters = new FilterSettings();
        filters.getRetry().setEnabled(true);
        RouteConfig route = route("ws", "/rt", "/rt", up.port());
        route.setTargetUrl(null);
        route.setTargetUrls(new ArrayList<>(List.of(
                "http://127.0.0.1:" + deadPort, "http://127.0.0.1:" + up.port())));
        Gw gw = startGateway(List.of(route), null, 3000, filters);
        HttpClient http = httpClient();

        for (int i = 0; i < 12; i++) {
            WsClient client = new WsClient();
            WebSocket ws = connect(http, gw.port(), "/rt/ws", client, b -> { });
            ws.sendText("n" + i, true).get(5, TimeUnit.SECONDS);
            assertEquals("n" + i, client.texts.poll(5, TimeUnit.SECONDS));
            ws.sendClose(1000, "ok").get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void longLivedWebSocketsDoNotStarveOrdinaryTraffic() throws Exception {
        setProp(GatewaySystemProperties.MAX_INFLIGHT, "16");
        setProp(GatewaySystemProperties.MAX_WEBSOCKET_CONNECTIONS, "200");
        WsUpstream wsUp = wsUpstream();
        RawUpstream httpUp = rawUpstream((socket, request, in) -> plain(socket.getOutputStream(), 200, "ok", true));
        Gw gw = startGateway(List.of(
                route("ws", "/rt", "/rt", wsUp.port()),
                route("api", "/api", "", httpUp.port())), null, 3000);
        HttpClient http = httpClient();

        List<WebSocket> sockets = new ArrayList<>();
        for (int i = 0; i < 60; i++) { // 远超 maxInflight=16
            sockets.add(connect(http, gw.port(), "/rt/ws", new WsClient(), b -> { }));
        }
        HttpResponse<String> ordinary = http.send(get(gw.port(), "/api/plain"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ordinary.statusCode(), ordinary.body());
        for (WebSocket socket : sockets) {
            socket.abort();
        }
    }

    @Test
    void gatewayShutdownTearsDownLiveWebSocketAndSseSessions() throws Exception {
        WsUpstream wsUp = wsUpstream();
        CountDownLatch sseUpstreamClosed = new CountDownLatch(1);
        RawUpstream sseUp = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, "data: hello\n\n");
            try {
                while (in.read() != -1) {
                    // wait for gateway to drop the connection
                }
            } catch (IOException ignored) {
                // closed
            }
            sseUpstreamClosed.countDown();
            return false;
        });
        Gw gw = startGateway(List.of(
                route("ws", "/rt", "/rt", wsUp.port()),
                route("sse", "/sse", "", sseUp.port())), null, 3000);
        HttpClient http = httpClient();

        List<WsClient> clients = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            WsClient client = new WsClient();
            clients.add(client);
            connect(http, gw.port(), "/rt/ws", client, b -> { });
        }
        HttpResponse<InputStream> sse = http.send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        BufferedReader reader = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8));
        assertEquals("data: hello", reader.readLine());

        gw.shutdownLikeProduction();

        for (WsClient client : clients) {
            assertEquals(1001, client.closed.get(10, TimeUnit.SECONDS).code,
                    "停机应先发 Close 1001 (Going Away)，让客户端可以重连而不是看到 1006");
        }
        awaitTrue("WebSocket 上游连接全部释放", 5000, () -> wsUp.open.get() == 0);
        assertTrue(sseUpstreamClosed.await(5, TimeUnit.SECONDS), "SSE 上游连接也必须释放");
        try {
            while (reader.readLine() != null) {
                // drain
            }
        } catch (IOException expected) {
            // truncated stream
        }
    }

    // ------------------------------------------- 对标主流网关补充的行为

    @Test
    void sseStreamLimitIsSeparateFromRequestGateAndSlotsAreReleased() throws Exception {
        // Envoy 的 max_connections / Nginx 的 limit_conn：长连接单独计数，超限 503 + Retry-After，
        // 并且不影响普通请求；流结束名额要还回来。
        setProp(GatewaySystemProperties.MAX_SSE_CONNECTIONS, "3");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            while (!release.await(200, TimeUnit.MILLISECONDS)) {
                chunk(out, ": hb\n\n");
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();

        List<InputStream> streams = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            HttpResponse<InputStream> ok = http.send(
                    get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, ok.statusCode());
            streams.add(ok.body());
        }
        assertTrue(gw.runtime.getMetricsRegistry().prometheusText()
                .contains("rover_gateway_active_streams{kind=\"sse\"} 3"), "活跃 SSE 指标应为 3");

        HttpResponse<String> rejected = http.send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(503, rejected.statusCode());
        assertRetryAfterJittered(rejected);

        HttpResponse<String> ordinary = http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ordinary.statusCode(), "SSE 满额不应影响普通请求");

        streams.get(0).close();
        awaitTrue("断开一条流后名额归还，新流可以建立", 8000, () -> {
            try {
                HttpResponse<InputStream> retry = http.send(
                        get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                        HttpResponse.BodyHandlers.ofInputStream());
                if (retry.statusCode() == 200) {
                    streams.add(retry.body());
                    return true;
                }
                return false;
            } catch (Exception error) {
                return false;
            }
        });

        release.countDown();
        for (InputStream stream : streams) {
            stream.close();
        }
        awaitTrue("流全部结束后活跃数归零", 8000, () -> gw.runtime.getMetricsRegistry().prometheusText()
                .contains("rover_gateway_active_streams{kind=\"sse\"} 0"));
    }

    @Test
    void websocketFrameLimitIsConfigurableAndOversizedFrameClosesWith1009() throws Exception {
        setProp(GatewaySystemProperties.WEBSOCKET_MAX_FRAME_PAYLOAD_BYTES, "1024");
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        String small = "x".repeat(512);
        ws.sendText(small, true).get(5, TimeUnit.SECONDS);
        assertEquals(small, client.texts.poll(5, TimeUnit.SECONDS), "低于上限的帧要无损往返");

        ws.sendText("y".repeat(4000), true);
        assertEquals(1009, client.closed.get(10, TimeUnit.SECONDS).code, "超限应以 1009 Message Too Big 关闭");
        awaitTrue("上游连接被回收", 5000, () -> up.open.get() == 0);
    }

    @Test
    void websocketUnsupportedVersionGets426WithoutTouchingUpstream() throws Exception {
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);

        try (Socket socket = new Socket("127.0.0.1", gw.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET /rt/ws HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 8\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String response = readUntil(socket.getInputStream(), "\r\n\r\n");
            assertTrue(response.startsWith("HTTP/1.1 426"), response);
            assertTrue(response.toLowerCase(java.util.Locale.ROOT).contains("sec-websocket-version: 13"), response);
        }
        assertEquals(0, up.open.get(), "版本不支持时不应去连上游");
        // 名额没有被占住
        WsClient ok = new WsClient();
        connect(httpClient(), gw.port(), "/rt/ws", ok, b -> { });
        awaitTrue("之后的正常连接可以建立", 3000, () -> up.open.get() == 1);
    }

    // ------------------------------------- 指标口径 / 长连接排空 / 路由级超时

    @Test
    void sseLatencyMetricIsFirstByteAndClientCloseIsNotAnError() throws Exception {
        // 长连的 SSE 不能把整条流的存活时间记成请求延迟，否则 p99 会被几分钟的订阅流拉爆；
        // 客户端自己关掉订阅也不是 499 之类的错误。
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch upstreamClosed = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, upstreamClosed);
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);

        InputStream stream = openSse(httpClient(), gw.port(), "/sse/stream");
        Thread.sleep(2000);
        stream.close();

        var metrics = gw.runtime.getMetricsRegistry();
        awaitTrue("流结束后记入时长指标", 8000,
                () -> metrics.prometheusText().contains("rover_gateway_stream_duration_seconds_count 1"));
        String text = metrics.prometheusText();
        assertTrue(metric(text, "rover_gateway_stream_duration_seconds_sum") >= 1.8,
                "流时长应单独记到 stream_duration 里");
        assertTrue(metric(text, "rover_gateway_request_duration_ms{stat=\"max\"}") < 1000,
                "请求延迟只算到首包，不应包含 2 秒的流存活时间:\n" + text);
        assertEquals(1, metric(text, "rover_gateway_requests_total{status=\"2xx\"}"));
        assertEquals(0, metric(text, "rover_gateway_requests_total{status=\"4xx\"}"), "客户端主动断开不是错误");
        assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS), "客户端断开后上游连接要被回收");
    }

    @Test
    void routeLevelStreamIdleTimeoutOverridesGlobalDefault() throws Exception {
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "2");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            release.await(60, TimeUnit.SECONDS); // 上游开了流之后一直不再发数据
            return false;
        });
        RouteConfig global = route("a", "/a", "", up.port());
        RouteConfig unlimited = route("b", "/b", "", up.port());
        unlimited.setStreamIdleTimeoutSeconds(0);
        RouteConfig longer = route("c", "/c", "", up.port());
        longer.setStreamIdleTimeoutSeconds(6);
        Gw gw = startGateway(List.of(global, unlimited, longer), null, 3000);
        HttpClient http = httpClient();
        openSse(http, gw.port(), "/a/s");
        openSse(http, gw.port(), "/b/s");
        openSse(http, gw.port(), "/c/s");
        assertEquals(3, gw.runtime.streamEntries().size());

        awaitTrue("没有覆盖的路由按全局 2 秒空闲回收", 6000, () -> !hasStream(gw, "a"));
        assertTrue(hasStream(gw, "b") && hasStream(gw, "c"), "有覆盖的路由不应跟着被回收");
        awaitTrue("覆盖为 6 秒的路由到点回收", 10_000, () -> !hasStream(gw, "c"));
        assertTrue(hasStream(gw, "b"), "idle=0 表示不限，应该一直保留");
        release.countDown();
    }

    @Test
    void routeLevelRequestTimeoutOverridesGlobalOne() throws Exception {
        RawUpstream up = rawUpstream((socket, request, in) -> {
            Thread.sleep(3000);
            return plain(socket.getOutputStream(), 200, "late", false);
        });
        RouteConfig fast = route("fast", "/fast", "", up.port());
        fast.setRequestTimeoutMillis(500);
        Gw gw = startGateway(List.of(fast), null, 30_000);

        long start = System.nanoTime();
        HttpResponse<String> response = httpClient().send(get(gw.port(), "/fast/x"), HttpResponse.BodyHandlers.ofString());
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertEquals(504, response.statusCode());
        assertTrue(elapsedMillis < 2500, "应按路由的 500ms 超时，而不是全局 30s，实际 " + elapsedMillis + "ms");
    }

    @Test
    void routeLevelWebSocketIdleOverrideKeepsQuietSessionAlive() throws Exception {
        setProp(GatewaySystemProperties.STREAM_IDLE_TIMEOUT_SECONDS, "1");
        WsUpstream up = wsUpstream();
        RouteConfig quiet = route("quiet", "/q", "/q", up.port());
        quiet.setStreamIdleTimeoutSeconds(0);
        RouteConfig normal = route("normal", "/n", "/n", up.port());
        Gw gw = startGateway(List.of(quiet, normal), null, 3000);
        HttpClient http = httpClient();

        WsClient quietClient = new WsClient();
        WebSocket quietWs = connect(http, gw.port(), "/q/ws", quietClient, b -> { });
        WsClient normalClient = new WsClient();
        connect(http, gw.port(), "/n/ws", normalClient, b -> { });

        normalClient.closed.get(8, TimeUnit.SECONDS); // 没有覆盖的路由静默超过全局空闲时间应被网关关闭
        assertFalse(quietClient.closed.isDone(), "idle=0 的路由不应被空闲回收");
        quietWs.sendText("still-here", true).get(5, TimeUnit.SECONDS);
        assertEquals("still-here", quietClient.texts.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void routeRemovalEndsItsSseStreamsCleanlyAndUnrelatedEditsDoNot() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch upstreamClosed = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, upstreamClosed);
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        InputStream stream = openSse(httpClient(), gw.port(), "/sse/stream");
        assertEquals(1, gw.runtime.streamEntries().size());

        // 只改超时：目标没变，存量连接不能被打断（与 Envoy 一致）
        RouteConfig edited = route("sse", "/sse", "", up.port());
        edited.setRequestTimeoutMillis(5000);
        replaceRoutes(gw, "op-edit", edited);
        Thread.sleep(1500);
        assertEquals(1, gw.runtime.streamEntries().size(), "无关改动不应排空长连接");
        assertEquals(1, upstreamClosed.getCount(), "上游连接应还在");

        // 路由被删：存量 SSE 要正常收尾，客户端重连才会走新路由
        replaceRoutes(gw, "op-remove", route("other", "/other", "", up.port()));
        assertTrue(readToCleanEnd(stream, 8000), "SSE 应以正常的流结束收尾，而不是被 reset");
        assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS), "上游连接要被回收");
        awaitTrue("登记表清空", 3000, () -> gw.runtime.streamEntries().isEmpty());
        awaitTrue("活跃数归零", 3000, () -> gw.runtime.getMetricsRegistry().prometheusText()
                .contains("rover_gateway_active_streams{kind=\"sse\"} 0"));
    }

    @Test
    void routeRemovalRejectsSseStillWaitingForUpstreamHeaders() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch sendHeaders = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            requested.countDown();
            if (sendHeaders.await(10, TimeUnit.SECONDS)) {
                OutputStream out = socket.getOutputStream();
                sseHeaders(out, "");
                chunk(out, "data: late\n\n");
                endChunks(out);
            }
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 15_000);
        var pending = httpClient().sendAsync(get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(requested.await(5, TimeUnit.SECONDS));
        try {
            replaceRoutes(gw, "op-remove-pending", route("other", "/other", "", up.port()));
        } finally {
            sendHeaders.countDown();
        }
        var response = pending.get(5, TimeUnit.SECONDS);
        assertEquals(503, response.statusCode());
        assertRetryAfterJittered(response);
        assertTrue(gw.runtime.streamEntries().isEmpty());
        assertEquals(0, gw.runtime.getProxyClient().getActiveSseCount());
        assertEquals(0, gw.runtime.getProxyClient().getStreamTrackedIps());
    }

    @Test
    void routeRemovalEndsFixedLengthSseWithoutWaitingForOriginalLength() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        byte[] firstEvent = "data: first\n\n".getBytes(StandardCharsets.US_ASCII);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                    + "Content-Length: 4096\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(firstEvent);
            out.flush();
            in.read();
            return false;
        });
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        try (InputStream stream = openSse(httpClient(), gw.port(), "/sse/stream")) {
            assertArrayEquals(firstEvent, stream.readNBytes(firstEvent.length));
            replaceRoutes(gw, "op-remove-fixed", route("other", "/other", "", up.port()));
            assertTrue(readToCleanEnd(stream, 5000), "排空应正常结束下游 SSE");
        }
    }

    @Test
    void routeRemovalSendsGoingAwayToWebSocketClients() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        WsUpstream up = wsUpstream();
        Gw gw = startGateway(List.of(route("ws", "/rt", "/rt", up.port())), null, 3000);
        WsClient client = new WsClient();
        WebSocket ws = connect(httpClient(), gw.port(), "/rt/ws", client, b -> { });
        ws.sendText("hello", true).get(5, TimeUnit.SECONDS);
        assertEquals("hello", client.texts.poll(5, TimeUnit.SECONDS));

        replaceRoutes(gw, "op-remove", route("other", "/other", "", up.port()));
        assertEquals(1001, client.closed.get(8, TimeUnit.SECONDS).code, "路由被删应收到 Close 1001");
        awaitTrue("上游连接被回收", 5000, () -> up.open.get() == 0);
        awaitTrue("登记表清空", 3000, () -> gw.runtime.streamEntries().isEmpty());
    }

    @Test
    void isolatingAnInstanceDrainsOnlyStreamsOnThatInstanceAndGeneration() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch upstreamClosed = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, upstreamClosed);
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        InputStream stream = openSse(httpClient(), gw.port(), "/sse/stream");

        var entry = gw.runtime.streamEntries().get(0);
        String uid = entry.owner().routeUid();
        long generation = entry.owner().generation();
        assertNotNull(uid, "长连接要记录它属于哪条路由");
        assertEquals(0, gw.runtime.drainStreamsOfIsolatedInstance(uid, generation + 1, "127.0.0.1", up.port()),
                "路由代次不同不能误伤");
        assertEquals(0, gw.runtime.drainStreamsOfIsolatedInstance(uid, generation, "127.0.0.1", up.port() + 1),
                "别的实例不能误伤");
        assertEquals(1, gw.runtime.streamEntries().size());

        assertEquals(1, gw.runtime.drainStreamsOfIsolatedInstance(uid, generation, "127.0.0.1", up.port()));
        assertTrue(readToCleanEnd(stream, 8000));
        assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS));
    }

    @Test
    void isolationRejectsSseStillWaitingForUpstreamHeaders() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch respond = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            requested.countDown();
            if (respond.await(5, TimeUnit.SECONDS)) {
                sseHeaders(socket.getOutputStream(), "");
                chunk(socket.getOutputStream(), "data: late\n\n");
                endChunks(socket.getOutputStream());
            }
            return true;
        });
        ServiceInstance selected = instance("svc", up.port());
        FakeDiscovery discovery = new FakeDiscovery();
        discovery.instances = List.of(selected);
        RouteConfig route = dynamicRoute("sse", "/sse", "svc");
        route.setRequestTimeoutMillis(15_000);
        Gw gw = startDiscoveryGateway(discovery, route);
        var pending = httpClient().sendAsync(get(gw.port(), "/sse/stream", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(requested.await(5, TimeUnit.SECONDS));
        try {
            isolateSelectedInstance(gw, selected);
        } finally {
            respond.countDown();
        }
        var response = pending.get(5, TimeUnit.SECONDS);
        assertEquals(503, response.statusCode(), "已被隔离的实例不能在排空后补建长连接");
        assertRetryAfterJittered(response);
        awaitTrue("拒绝后归还名额", 3000, () -> gw.runtime.getProxyClient().getStreamTrackedIps() == 0);
        assertTrue(gw.runtime.streamEntries().isEmpty());
    }

    @Test
    void isolationRejectsWebSocketStillWaitingForUpstreamUpgrade() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch respond = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            requested.countDown();
            if (respond.await(5, TimeUnit.SECONDS)) {
                byte[] challenge = (request.header("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                        .getBytes(StandardCharsets.US_ASCII);
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(challenge));
                socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                        + "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                in.read();
            }
            return false;
        });
        ServiceInstance selected = instance("svc", up.port());
        FakeDiscovery discovery = new FakeDiscovery();
        discovery.instances = List.of(selected);
        RouteConfig route = dynamicRoute("ws", "/rt", "svc");
        route.setRequestTimeoutMillis(15_000);
        Gw gw = startDiscoveryGateway(discovery, route);
        var pending = httpClient().newWebSocketBuilder().buildAsync(
                URI.create("ws://127.0.0.1:" + gw.port() + "/rt/ws"), new WsClient());
        try {
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            isolateSelectedInstance(gw, selected);
        } finally {
            respond.countDown();
        }
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                () -> pending.get(5, TimeUnit.SECONDS));
        assertTrue(error.getCause() instanceof WebSocketHandshakeException, error.toString());
        assertEquals(503, ((WebSocketHandshakeException) error.getCause()).getResponse().statusCode());
        awaitTrue("WebSocket 拒绝后归还名额", 3000, () -> gw.runtime.getProxyClient().getActiveWebSocketCount() == 0
                && gw.runtime.getProxyClient().getStreamTrackedIps() == 0);
        assertTrue(gw.runtime.streamEntries().isEmpty());
    }

    private static void isolateSelectedInstance(Gw gw, ServiceInstance instance) {
        RouteConfig current = gw.runtime.getRouteMatcher().listRoutes().get(0);
        var key = new RouteInstanceIsolationStore.Key(current.getResourceUid(), current.getGeneration(),
                current.getId(), instance.getServiceName(), instance.getGroup(), instance.getInstanceId(),
                instance.getHost(), instance.getPort());
        long now = System.currentTimeMillis();
        gw.runtime.getInstanceIsolationStore().isolate(key, RouteInstanceIsolationStore.Source.MANUAL,
                "test", "test isolation", "test capacity", 1, now + 60_000, 0, "pending-isolation", now);
        gw.runtime.drainStreamsOfIsolatedInstance(key.routeUid(), key.generation(), key.host(), key.port());
    }

    @Test
    void instanceLeavingDiscoveryDrainsItsStreamsButEmptyDiscoveryDoesNot() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        setProp(GatewaySystemProperties.STREAM_RECONCILE_INTERVAL_MILLIS, "200");
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed1 = new CountDownLatch(1);
        RawUpstream up1 = holdingSse(release, closed1);
        RawUpstream up2 = holdingSse(release, new CountDownLatch(1));
        FakeDiscovery discovery = new FakeDiscovery();
        discovery.instances = List.of(instance("svc", up1.port()));
        Gw gw = startDiscoveryGateway(discovery, dynamicRoute("dyn", "/dyn", "svc"));
        HttpClient http = httpClient();
        InputStream stream = openSse(http, gw.port(), "/dyn/stream");
        assertEquals("127.0.0.1:" + up1.port(), gw.runtime.streamEntries().get(0).hostPort());

        // 注册中心整体返回空：更像是它自己出了故障，不能把所有长连接都杀掉
        discovery.instances = List.of();
        Thread.sleep(1200);
        assertEquals(1, gw.runtime.streamEntries().size(), "发现结果为空时不应排空");
        assertEquals(1, closed1.getCount());

        // 实例被换成另一台：原实例下线，连在它上面的流要结束
        discovery.instances = List.of(instance("svc", up2.port()));
        assertTrue(readToCleanEnd(stream, 8000), "实例下线后其上的 SSE 应被正常收尾");
        assertTrue(closed1.await(5, TimeUnit.SECONDS));

        InputStream again = openSse(http, gw.port(), "/dyn/stream");
        assertEquals("127.0.0.1:" + up2.port(), gw.runtime.streamEntries().get(0).hostPort(), "重连后走新实例");
        again.close();
    }

    @Test
    void removingTheServiceTargetFromARouteDrainsItsStreams() throws Exception {
        setProp(GatewaySystemProperties.STREAM_DRAIN_JITTER_MILLIS, "0");
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, closed);
        FakeDiscovery discovery = new FakeDiscovery();
        discovery.instances = List.of(instance("svc", up.port()), instance("svc2", up.port()));
        Gw gw = startDiscoveryGateway(discovery, dynamicRoute("dyn", "/dyn", "svc"));
        InputStream stream = openSse(httpClient(), gw.port(), "/dyn/stream");

        // 目标不变的修改不动存量
        RouteConfig same = dynamicRoute("dyn", "/dyn", "svc");
        same.setStreamIdleTimeoutSeconds(100);
        replaceRoutes(gw, "op-same", same);
        Thread.sleep(1200);
        assertEquals(1, gw.runtime.streamEntries().size());

        // 目标被换掉：依据没了，存量流要结束
        replaceRoutes(gw, "op-swap", dynamicRoute("dyn", "/dyn", "svc2"));
        assertTrue(readToCleanEnd(stream, 8000));
        assertTrue(closed.await(5, TimeUnit.SECONDS));
    }

    // ------------------------------------- 流量治理：每 IP 上限 / 建连速率 / 熔断

    @Test
    void perIpLimitStopsOneClientFromTakingAllSlotsAndOthersAreUnaffected() throws Exception {
        // 对应 Nginx limit_conn $binary_remote_addr：一个异常客户端（或重连死循环）不能挤掉别人
        setProp(GatewaySystemProperties.MAX_STREAMS_PER_IP, "2");
        setProp(GatewaySystemProperties.TRUSTED_PROXIES, "127.0.0.1");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, new CountDownLatch(1));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();

        InputStream first = openSseAs(http, gw.port(), "10.1.1.1");
        openSseAs(http, gw.port(), "10.1.1.1");
        HttpResponse<String> rejected = http.send(
                getAs(gw.port(), "/sse/stream", "10.1.1.1", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(429, rejected.statusCode());
        assertRetryAfterJittered(rejected);
        assertEquals(2, up.requests.size(), "Accept 声明了事件流，超限请求在碰上游之前就被拒，不放大成后端请求");

        openSseAs(http, gw.port(), "10.1.1.2"); // 另一个客户端照常
        assertEquals(3, gw.runtime.streamEntries().size());

        first.close();
        awaitTrue("断开一条后，原客户端又能建立新流", 8000, () -> {
            try {
                HttpResponse<InputStream> retry = http.send(
                        getAs(gw.port(), "/sse/stream", "10.1.1.1", "Accept", "text/event-stream"),
                        HttpResponse.BodyHandlers.ofInputStream());
                return retry.statusCode() == 200;
            } catch (Exception error) {
                return false;
            }
        });
        String text = gw.runtime.getMetricsRegistry().prometheusText();
        assertTrue(metric(text, "rover_gateway_rejects_total{reason=\"stream_ip_limit\"}") >= 1);
        assertEquals(2, metric(text, "rover_gateway_stream_tracked_ips"));
        release.countDown();
    }

    @Test
    void forwardedForIsNotTrustedWithoutConfiguredProxies() throws Exception {
        // 没配可信代理时 XFF 可以随便伪造，绝不能拿它当配额维度，否则每条请求换个头就绕过上限
        setProp(GatewaySystemProperties.MAX_STREAMS_PER_IP, "1");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, new CountDownLatch(1));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();

        openSseAs(http, gw.port(), "10.1.1.1");
        HttpResponse<String> spoofed = http.send(
                getAs(gw.port(), "/sse/stream", "10.9.9.9", "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(429, spoofed.statusCode(), "换个 XFF 不能换来新的名额");
        release.countDown();
    }

    @Test
    void perIpLimitAlsoAppliesWhenClientDoesNotSendAcceptHeader() throws Exception {
        // 不带 Accept 的订阅只能等上游响应头才知道是流：此时补做准入，并且被拒后名额不泄漏
        setProp(GatewaySystemProperties.MAX_STREAMS_PER_IP, "1");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, new CountDownLatch(1));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();

        HttpResponse<InputStream> first = http.send(get(gw.port(), "/sse/stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, first.statusCode());
        HttpResponse<String> second = http.send(get(gw.port(), "/sse/stream"), HttpResponse.BodyHandlers.ofString());
        assertEquals(429, second.statusCode());
        assertRetryAfterJittered(second);
        assertEquals(2, up.requests.size(), "没有 Accept 头，只能连上游后才发现是流");
        assertEquals(1, gw.runtime.streamEntries().size());

        first.body().close();
        awaitTrue("第一条结束后名额归还", 8000, () -> {
            try {
                HttpResponse<InputStream> retry = http.send(get(gw.port(), "/sse/stream"),
                        HttpResponse.BodyHandlers.ofInputStream());
                return retry.statusCode() == 200;
            } catch (Exception error) {
                return false;
            }
        });
        release.countDown();
    }

    @Test
    void sseAndWebSocketShareOnePerIpQuotaAndPlainRequestsAreNotCounted() throws Exception {
        setProp(GatewaySystemProperties.MAX_STREAMS_PER_IP, "1");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream sseUp = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            while (!release.await(200, TimeUnit.MILLISECONDS)) {
                chunk(out, ": hb\n\n");
            }
            return false;
        });
        WsUpstream wsUp = wsUpstream();
        Gw gw = startGateway(List.of(
                route("sse", "/sse", "", sseUp.port()), route("ws", "/rt", "/rt", wsUp.port())), null, 3000);
        HttpClient http = httpClient();

        InputStream sse = openSse(http, gw.port(), "/sse/stream");
        for (int i = 0; i < 5; i++) {
            assertEquals(200, http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString())
                    .statusCode(), "普通请求不占长连接名额");
        }
        assertEquals(429, handshakeFailure(http, gw.port(), "/rt/ws"), "SSE 已占满该 IP 的名额，WS 握手应被拒");
        assertEquals(0, wsUp.open.get(), "WS 在握手前就被拒，不应碰上游");

        sse.close();
        WsClient client = new WsClient();
        WebSocket ws = connectWithRetry(http, gw.port(), "/rt/ws", client, 8000);
        ws.sendText("hi", true).get(5, TimeUnit.SECONDS);
        assertEquals("hi", client.texts.poll(5, TimeUnit.SECONDS));
        assertEquals(429, handshakeFailure(http, gw.port(), "/rt/ws"), "WS 占着名额，再来一个应被拒");
        ws.sendClose(1000, "bye").get(5, TimeUnit.SECONDS);
        client.closed.get(5, TimeUnit.SECONDS);
        awaitTrue("WS 结束后名额归还", 8000, () -> gw.runtime.streamEntries().isEmpty());
        release.countDown();
    }

    @Test
    void connectRateLimitRejectsAStormWithJitteredRetryAfterAndRecovers() throws Exception {
        // 重连风暴：同一瞬间的一批握手超过令牌桶就拒，带抖动的 Retry-After 让它们错开回来
        setProp(GatewaySystemProperties.STREAM_CONNECT_RATE_PER_SECOND, "1");
        setProp(GatewaySystemProperties.STREAM_CONNECT_BURST, "2");
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, new CountDownLatch(1));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();

        openSse(http, gw.port(), "/sse/stream");
        openSse(http, gw.port(), "/sse/stream");
        HttpResponse<String> storm = http.send(
                get(gw.port(), "/sse/stream", "Accept", "text/event-stream"), HttpResponse.BodyHandlers.ofString());
        assertEquals(429, storm.statusCode());
        assertRetryAfterJittered(storm);
        assertEquals(2, up.requests.size(), "被限速的握手没有放大成对上游的请求");
        assertEquals(2, gw.runtime.streamEntries().size());
        assertTrue(metric(gw.runtime.getMetricsRegistry().prometheusText(),
                "rover_gateway_rejects_total{reason=\"stream_rate_limit\"}") >= 1);

        Thread.sleep(1300); // 令牌桶回填
        openSse(http, gw.port(), "/sse/stream");
        release.countDown();
    }

    @Test
    void breakerTreatsSseHandshakeAsHealthyInsteadOfWaitingForTheStreamToEnd() throws Exception {
        // 半开探测恰好是一条 SSE 时，如果要等流结束才报结果，实例会在整条流存活期间一直卡在半开，
        // 别的请求全被当成「熔断中」拒掉。
        AtomicBoolean broken = new AtomicBoolean(true);
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            if (broken.get()) {
                return false; // 不回响应直接断开：算上游故障
            }
            if (request.path().endsWith("/plain")) {
                return plain(out, 200, "ok", true);
            }
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            while (!release.await(200, TimeUnit.MILLISECONDS)) {
                chunk(out, ": hb\n\n");
            }
            return false;
        });
        FilterSettings filters = new FilterSettings();
        filters.getCircuitBreaker().setEnabled(true);
        filters.getCircuitBreaker().setFailureThreshold(1);
        filters.getCircuitBreaker().setOpenSeconds(1);
        filters.getCircuitBreaker().setRecovery(CircuitBreakerSettings.HALF);
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000, filters);
        HttpClient http = httpClient();

        int failed = http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString()).statusCode();
        assertTrue(failed >= 500, "上游断连应记为失败");
        assertEquals(503, http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString()).statusCode(),
                "熔断打开期间拒绝");

        broken.set(false);
        Thread.sleep(1300);
        InputStream probe = openSse(http, gw.port(), "/sse/stream"); // 半开探测，流一直不结束
        assertEquals(200, http.send(get(gw.port(), "/sse/plain"), HttpResponse.BodyHandlers.ofString()).statusCode(),
                "握手成功即视为健康，熔断应已闭合，不能等这条流结束");
        probe.close();
        release.countDown();
    }

    @Test
    void shutdownSpreadsStreamEndingsInsteadOfDroppingEveryoneAtOnce() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        RawUpstream up = holdingSse(release, new CountDownLatch(1));
        Gw gw = startGateway(List.of(route("sse", "/sse", "", up.port())), null, 3000);
        HttpClient http = httpClient();
        List<InputStream> streams = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            streams.add(openSse(http, gw.port(), "/sse/stream"));
        }
        long start = System.nanoTime();
        List<CompletableFuture<Long>> endedAt = new ArrayList<>();
        for (InputStream stream : streams) {
            endedAt.add(CompletableFuture.supplyAsync(() -> {
                try {
                    while (stream.read() >= 0) {
                        // 丢弃心跳
                    }
                } catch (IOException ignored) {
                    // 被重置也算结束
                }
                return (System.nanoTime() - start) / 1_000_000;
            }));
        }
        gw.runtime.drainLongLivedConnections(2000); // 2s 总时限 → 各连接在 [0,1s] 内随机错开
        long min = Long.MAX_VALUE;
        long max = 0;
        for (CompletableFuture<Long> future : endedAt) {
            long at = future.get(8, TimeUnit.SECONDS);
            min = Math.min(min, at);
            max = Math.max(max, at);
        }
        assertTrue(max - min >= 150, "12 条流应分散结束，而不是同一时刻全断: spread=" + (max - min) + "ms");
        assertEquals(0, gw.runtime.streamEntries().size());
        release.countDown();
    }

    // --------------------------------------------------------------- harness

    private static void assertRetryAfterJittered(HttpResponse<?> response) {
        int seconds = Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(seconds >= 5 && seconds <= 10, "Retry-After 应在 [5,10] 内随机: " + seconds);
    }

    private static HttpRequest getAs(int port, String path, String clientIp, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET().header("X-Forwarded-For", clientIp);
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return builder.build();
    }

    private static InputStream openSseAs(HttpClient http, int port, String clientIp) throws Exception {
        HttpResponse<InputStream> response = http.send(
                getAs(port, "/sse/stream", clientIp, "Accept", "text/event-stream"),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    private RawUpstream holdingSse(CountDownLatch release, CountDownLatch upstreamClosed) throws IOException {
        return rawUpstream((socket, request, in) -> {
            OutputStream out = socket.getOutputStream();
            sseHeaders(out, "");
            chunk(out, ": open\n\n");
            try {
                while (!release.await(200, TimeUnit.MILLISECONDS)) {
                    chunk(out, ": hb\n\n");
                }
            } finally {
                upstreamClosed.countDown();
            }
            return false;
        });
    }

    private static InputStream openSse(HttpClient http, int port, String path) throws Exception {
        HttpResponse<InputStream> response = http.send(
                get(port, path, "Accept", "text/event-stream"), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    /** 一直读到流结束：正常收尾返回 true，被 reset 返回 false，超时则测试失败。 */
    private static boolean readToCleanEnd(InputStream in, long timeoutMillis) throws Exception {
        CompletableFuture<Boolean> done = CompletableFuture.supplyAsync(() -> {
            try {
                while (in.read() >= 0) {
                    // 丢弃心跳
                }
                return true;
            } catch (IOException reset) {
                return false;
            }
        });
        return done.get(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private static boolean hasStream(Gw gw, String routeId) {
        return gw.runtime.streamEntries().stream()
                .anyMatch(entry -> entry.owner() != null && routeId.equals(entry.owner().routeId()));
    }

    private static double metric(String text, String name) {
        for (String line : text.split("\n")) {
            if (line.startsWith(name + " ")) {
                return Double.parseDouble(line.substring(name.length() + 1).trim());
            }
        }
        throw new AssertionError("指标不存在: " + name + "\n" + text);
    }

    private static void replaceRoutes(Gw gw, String operationId, RouteConfig... routes) {
        gw.runtime.applyRoutes(gw.runtime.getRevision(), operationId, List.of(routes));
    }

    private static RouteConfig dynamicRoute(String id, String prefix, String serviceName) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargets(new ArrayList<>(List.of(new RouteTarget(serviceName, null, 100))));
        return route;
    }

    private static ServiceInstance instance(String serviceName, int port) {
        ServiceInstance instance = new ServiceInstance();
        instance.setServiceName(serviceName);
        instance.setHost("127.0.0.1");
        instance.setPort(port);
        instance.setInstanceId(serviceName + "-" + port);
        return instance;
    }

    private Gw startDiscoveryGateway(FakeDiscovery discovery, RouteConfig... routes) throws Exception {
        DiscoverySettings settings = new DiscoverySettings();
        settings.setType(DiscoveryType.NAMESERVER);
        GatewayRuntime runtime = new GatewayRuntime(
                0, List.of(routes), 1000, 3000, new FilterSettings(), settings, discovery,
                new GatewayRuntimeConfigManager(), null,
                new RouteOverlayStore(directory.resolve("gw-" + SEQ.incrementAndGet() + ".json")));
        return serve(runtime, null);
    }

    /** 可以随时改返回值的假注册中心。 */
    private static final class FakeDiscovery implements ServiceDiscovery {
        volatile List<ServiceInstance> instances = List.of();

        @Override
        public void start() {
        }

        @Override
        public List<ServiceInstance> getInstances(String serviceName, String group) {
            return instances.stream().filter(item -> serviceName.equals(item.getServiceName())).toList();
        }

        @Override
        public void close() {
        }
    }

    private void setProp(String key, String value) {
        savedProps.putIfAbsent(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private RouteConfig route(String id, String prefix, String strip, int upstreamPort) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl("http://127.0.0.1:" + upstreamPort);
        route.setStripPrefix(strip);
        return route;
    }

    private Gw startGateway(List<RouteConfig> routes, CorsSettings cors, int requestTimeoutMillis) throws Exception {
        return startGateway(routes, cors, requestTimeoutMillis, new FilterSettings());
    }

    private Gw startGateway(
            List<RouteConfig> routes, CorsSettings cors, int requestTimeoutMillis, FilterSettings filters)
            throws Exception {
        GatewayRuntime runtime = new GatewayRuntime(
                0, routes, 1000, requestTimeoutMillis, filters,
                DiscoverySettings.staticDefaults(), null, new GatewayRuntimeConfigManager(), null,
                new RouteOverlayStore(directory.resolve("gw-" + SEQ.incrementAndGet() + ".json")));
        return serve(runtime, cors);
    }

    /** 用已构建好的运行时起入站服务（需要自定义服务发现的场景用）。 */
    private Gw serve(GatewayRuntime runtime, CorsSettings cors) throws Exception {
        CorsSettings corsSettings = cors == null ? new CorsSettings() : cors;
        IoTransport io = IoTransport.current();
        EventLoopGroup boss = io.newGroup(1);
        EventLoopGroup workers = io.newGroup(0);
        List<Channel> clients = new CopyOnWriteArrayList<>();
        // 与 GatewayHttpServer.start() 的入站管道保持一致
        Channel server = new ServerBootstrap().group(boss, workers)
                .channel(io.serverChannelClass())
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        clients.add(ch);
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new IdleStateHandler(60, 0, 0, TimeUnit.SECONDS))
                                .addLast("inboundIdleCloser", new InboundIdleCloser())
                                .addLast(new HttpServerKeepAliveHandler())
                                .addLast(new CorsHandler(corsSettings))
                                .addLast(new GatewayHttpServerHandler(runtime, false));
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        Gw gw = new Gw(server, boss, workers, runtime, clients);
        closeables.add(gw);
        return gw;
    }

    private RawUpstream rawUpstream(RawHandler handler) throws IOException {
        RawUpstream upstream = new RawUpstream(handler);
        closeables.add(upstream);
        return upstream;
    }

    private WsUpstream wsUpstream() throws Exception {
        WsUpstream upstream = new WsUpstream();
        closeables.add(upstream);
        return upstream;
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static HttpClient httpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    private static HttpRequest get(int port, String path, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return builder.build();
    }

    private static void awaitTrue(String what, long timeoutMillis, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "等待超时: " + what);
    }

    private static Socket rawSseConnect(int port, String path) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Accept: text/event-stream\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        return socket;
    }

    private static Socket rawWsHandshake(int port, String path) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5000);
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        String headers = readUntil(socket.getInputStream(), "\r\n\r\n");
        assertTrue(headers.startsWith("HTTP/1.1 101"), headers);
        return socket;
    }

    private static String readUntil(InputStream in, String marker) throws IOException {
        StringBuilder text = new StringBuilder();
        while (!text.toString().contains(marker)) {
            int next = in.read();
            if (next < 0) {
                break;
            }
            text.append((char) (next & 0xff));
        }
        return text.toString();
    }

    // ---- JDK WebSocket client helpers

    private static WebSocket connect(
            HttpClient http, int port, String path, WsClient listener, Consumer<WebSocket.Builder> customizer)
            throws Exception {
        WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8));
        customizer.accept(builder);
        return builder.buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener).get(10, TimeUnit.SECONDS);
    }

    private static WebSocket connectWithRetry(HttpClient http, int port, String path, WsClient listener, long millis)
            throws Exception {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                return connect(http, port, path, listener, b -> { });
            } catch (Exception failure) {
                last = failure;
                Thread.sleep(50);
            }
        }
        throw last == null ? new IllegalStateException("no attempt") : last;
    }

    private static int handshakeFailure(HttpClient http, int port, String path) throws Exception {
        return handshakeFailure(http, port, path, b -> { });
    }

    private static int handshakeFailure(
            HttpClient http, int port, String path, Consumer<WebSocket.Builder> customizer) throws Exception {
        try {
            WebSocket ws = connect(http, port, path, new WsClient(), customizer);
            ws.abort();
            throw new AssertionError("握手本应失败，却成功了");
        } catch (java.util.concurrent.ExecutionException failure) {
            Throwable cause = failure.getCause();
            while (cause != null && !(cause instanceof WebSocketHandshakeException)) {
                cause = cause.getCause();
            }
            if (cause == null) {
                throw new AssertionError("握手失败但不是 HTTP 状态码错误: " + failure.getCause(), failure);
            }
            return ((WebSocketHandshakeException) cause).getResponse().statusCode();
        }
    }

    private record CloseInfo(int code, String reason) {
    }

    private static final class WsClient implements WebSocket.Listener {
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<byte[]> binaries = new LinkedBlockingQueue<>();
        final AtomicInteger pings = new AtomicInteger();
        final AtomicInteger pongs = new AtomicInteger();
        final CompletableFuture<CloseInfo> closed = new CompletableFuture<>();
        volatile boolean throttle;
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                texts.add(text.toString());
                text.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            binary.write(bytes, 0, bytes.length);
            if (last) {
                binaries.add(binary.toByteArray());
                binary.reset();
            }
            if (!throttle) {
                webSocket.request(1);
            }
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            pings.incrementAndGet();
            webSocket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            pongs.incrementAndGet();
            webSocket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(new CloseInfo(statusCode, reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(new CloseInfo(-1, String.valueOf(error)));
        }
    }

    // ---- raw HTTP upstream (SSE & plain)

    private interface RawHandler {
        /** @return true 表示连接保持（keep-alive），false 表示处理完就关闭。 */
        boolean handle(Socket socket, RawRequest request, BufferedReader in) throws Exception;
    }

    private record RawRequest(String line, Map<String, String> headers) {
        String path() {
            return line.split(" ")[1];
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private static final class RawUpstream implements AutoCloseable {
        final ServerSocket server;
        final List<Socket> sockets = new CopyOnWriteArrayList<>();
        final List<RawRequest> requests = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        RawUpstream(RawHandler handler) throws IOException {
            server = new ServerSocket(0, 512, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket socket = server.accept();
                        sockets.add(socket);
                        Thread worker = new Thread(() -> serve(socket, handler), "raw-upstream-conn");
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException shutdown) {
                        return;
                    }
                }
            }, "raw-upstream-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve(Socket socket, RawHandler handler) {
            try (socket) {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                while (true) {
                    RawRequest request = readRequest(in);
                    if (request == null) {
                        return;
                    }
                    requests.add(request);
                    if (!handler.handle(socket, request, in)) {
                        return;
                    }
                }
            } catch (Exception ignored) {
                // 连接被对端关闭是测试里的常态
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException ignored) {
                // best effort
            }
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    private static RawRequest readRequest(BufferedReader in) throws IOException {
        String line = in.readLine();
        if (line == null) {
            return null;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        String header;
        while ((header = in.readLine()) != null && !header.isEmpty()) {
            int colon = header.indexOf(':');
            if (colon > 0) {
                headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        header.substring(colon + 1).trim());
            }
        }
        return new RawRequest(line, headers);
    }

    private static void sseHeaders(OutputStream out, String extraHeaders) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\n"
                + "X-Accel-Buffering: no\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Connection: keep-alive\r\n"
                + extraHeaders + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void chunk(OutputStream out, String data) throws IOException {
        chunk(out, data.getBytes(StandardCharsets.UTF_8));
    }

    private static void chunk(OutputStream out, byte[] data) throws IOException {
        out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void endChunks(OutputStream out) throws IOException {
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static boolean plain(OutputStream out, int status, String body, boolean keepAlive) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = switch (status) {
            case 200 -> "OK";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            default -> "Status";
        };
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
        return keepAlive;
    }

    // ---- Netty WebSocket upstream

    private static final class WsUpstream implements AutoCloseable {
        final EventLoopGroup boss = new NioEventLoopGroup(1);
        final EventLoopGroup workers = new NioEventLoopGroup(4);
        final Channel server;
        final List<WebSocketServerProtocolHandler.HandshakeComplete> handshakes = new CopyOnWriteArrayList<>();
        final AtomicInteger open = new AtomicInteger();
        final AtomicInteger pongs = new AtomicInteger();
        volatile int rejectStatus;
        volatile boolean blackhole;
        volatile BiConsumer<ChannelHandlerContext, WebSocketFrame> onFrame = WsUpstream::echo;
        volatile Consumer<ChannelHandlerContext> onOpen = ctx -> { };

        WsUpstream() throws Exception {
            WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                    .websocketPath("/ws")
                    .checkStartsWith(true)
                    .subprotocols("chat.v1")
                    .maxFramePayloadLength(16 << 20)
                    .dropPongFrames(false)
                    .build();
            server = new ServerBootstrap().group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(65536))
                                    .addLast(new ChannelInboundHandlerAdapter() {
                                        @Override
                                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                            if (msg instanceof FullHttpRequest && (blackhole || rejectStatus > 0)) {
                                                ReferenceCountUtil.release(msg);
                                                if (!blackhole) {
                                                    FullHttpResponse response = new DefaultFullHttpResponse(
                                                            HttpVersion.HTTP_1_1,
                                                            HttpResponseStatus.valueOf(rejectStatus),
                                                            Unpooled.EMPTY_BUFFER);
                                                    response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
                                                    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
                                                }
                                                return;
                                            }
                                            ctx.fireChannelRead(msg);
                                        }
                                    })
                                    .addLast(new WebSocketServerProtocolHandler(config))
                                    .addLast(new WebSocketFrameAggregator(16 << 20))
                                    .addLast(new Session());
                        }
                    }).bind("127.0.0.1", 0).sync().channel();
        }

        int port() {
            return ((InetSocketAddress) server.localAddress()).getPort();
        }

        private static void echo(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (frame instanceof TextWebSocketFrame text) {
                ctx.writeAndFlush(new TextWebSocketFrame(text.text()));
            } else if (frame instanceof BinaryWebSocketFrame binary) {
                ctx.writeAndFlush(new BinaryWebSocketFrame(binary.content().retainedDuplicate()));
            }
        }

        private final class Session extends SimpleChannelInboundHandler<WebSocketFrame> {
            private boolean opened;

            @Override
            public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
                if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete complete) {
                    opened = true;
                    open.incrementAndGet();
                    handshakes.add(complete);
                    onOpen.accept(ctx);
                }
                super.userEventTriggered(ctx, event);
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                if (opened) {
                    opened = false;
                    open.decrementAndGet();
                }
                super.channelInactive(ctx);
            }

            @Override
            protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
                if (frame instanceof PongWebSocketFrame) {
                    pongs.incrementAndGet();
                    return;
                }
                onFrame.accept(ctx, frame);
            }
        }

        @Override
        public void close() {
            server.close();
            workers.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    // ---- gateway under test

    private static final class Gw implements AutoCloseable {
        final Channel server;
        final EventLoopGroup boss;
        final EventLoopGroup workers;
        final GatewayRuntime runtime;
        final List<Channel> clients;
        private final AtomicBoolean closed = new AtomicBoolean();

        Gw(Channel server, EventLoopGroup boss, EventLoopGroup workers, GatewayRuntime runtime, List<Channel> clients) {
            this.server = server;
            this.boss = boss;
            this.workers = workers;
            this.runtime = runtime;
            this.clients = clients;
        }

        int port() {
            return ((InetSocketAddress) server.localAddress()).getPort();
        }

        /** 与 GatewayHttpServer.shutdown() 同序：关监听、关 worker/boss、最后关 runtime。 */
        void shutdownLikeProduction() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            server.close();
            // 与 GatewayHttpServer.shutdown 一致：先排空长连接（WS Close 1001），再关事件循环。
            runtime.drainLongLivedConnections(1500);
            // 与生产顺序一致：先异步发起事件循环关闭，再 runtime.close()，最后等终止。
            var workersDown = workers.shutdownGracefully(0, 3, TimeUnit.SECONDS);
            var bossDown = boss.shutdownGracefully(0, 3, TimeUnit.SECONDS);
            runtime.close();
            workersDown.syncUninterruptibly();
            bossDown.syncUninterruptibly();
        }

        @Override
        public void close() {
            shutdownLikeProduction();
        }
    }
}
