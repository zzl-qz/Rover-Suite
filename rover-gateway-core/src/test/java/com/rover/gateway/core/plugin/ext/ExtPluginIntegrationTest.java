package com.rover.gateway.core.plugin.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.ExtPluginPreReqFactory;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 跨语言外部插件真实集成测试：
 * <ul>
 *   <li>真实 Python 3 Runner（Unix Domain Socket + TCP）全链路改写、短路、并发连接复用与 EventLoop 非阻塞验证；</li>
 *   <li>真实编译的 Rust Runner 二进制（Unix Domain Socket + TCP）全链路改写、拦截与并发验证；</li>
 *   <li>超时 + 降级（fail-open vs fail-closed 502）以及恶意 HTTP 帧头注入拦截验证。</li>
 * </ul>
 */
class ExtPluginIntegrationTest {

    private final ExtPluginPreReqFactory factory = new ExtPluginPreReqFactory();

    @Test
    void pythonRunnerOverUnixDomainSocketRewritesHeadersUriResponseAndShortCircuits() throws Exception {
        Path pythonScript = resolveExtRunnersDir().resolve("python-runner/example_plugins.py");
        assertTrue(Files.isRegularFile(pythonScript), "缺少 Python runner 脚本: " + pythonScript);

        Path sockFile = shortUnixSocketPath("py-uds");
        String socketUri = "unix://" + sockFile;
        try (RunnerProcess ignored = startRunner(List.of("python3", pythonScript.toString(), "--socket", socketUri))) {
            // 1. 验证 PING/PONG
            try (ExtPluginClient pingClient = new ExtPluginClient(ExtPluginEndpoint.parse(socketUri), 2_000, 2)) {
                assertTrue(pingClient.pingAsync().get(2, TimeUnit.SECONDS));
            }

            // 2. 验证 py-guard + py-tag 放行并改写请求头、URI 与响应头
            RoutePlugin plugin = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 2_000,
                    "poolSize", 4,
                    "conf", List.of(
                            Map.of("name", "py-guard", "value", Map.of("header", "X-Api-Token", "token", "py-secret")),
                            Map.of("name", "py-tag", "value", Map.of(
                                    "setHeaders", Map.of("X-From-Py", "uds-ok"),
                                    "addHeaders", Map.of("X-Trace-Hop", "py-runner"),
                                    "removeHeaders", List.of("X-Remove-Me"),
                                    "rewriteUri", "/v2/orders?from=py",
                                    "setRespHeaders", Map.of("X-Powered-Ext", "python"),
                                    "addRespHeaders", Map.of("Vary", "X-From-Py"),
                                    "removeRespHeaders", List.of("X-Internal-Server"))))));
            try {
                GatewayHarness okReq = newGatewayContext("GET", "/v1/orders?raw=1", Map.of(
                        "X-Api-Token", "py-secret",
                        "X-Remove-Me", "bye",
                        "X-Trace-Hop", "edge"));
                AtomicBoolean chainCalled = new AtomicBoolean();
                plugin.execute(okReq.context, ctx -> {
                    chainCalled.set(true);
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertTrue(chainCalled.get());
                assertEquals("passed", okReq.context.requestHeader("X-Py-Guard"));
                assertEquals("uds-ok", okReq.context.requestHeader("X-From-Py"));
                assertEquals(List.of("edge", "py-runner"), okReq.requestHeaders("X-Trace-Hop"));
                assertNull(okReq.context.requestHeader("X-Remove-Me"));
                assertEquals("/v2/orders?from=py", okReq.context.requestUri());
                assertEquals(
                        List.of(
                                ResponseHeaderOp.set("X-Powered-Ext", "python"),
                                ResponseHeaderOp.add("Vary", "X-From-Py"),
                                ResponseHeaderOp.remove("X-Internal-Server")),
                        okReq.context.responseHeaderOps());
                okReq.close();

                // 3. 验证 py-guard 缺少令牌时直接短路返回 403 且不调用后续链路
                GatewayHarness blockedReq = newGatewayContext("POST", "/v1/orders", Map.of("X-Api-Token", "wrong"));
                AtomicBoolean blockedChainCalled = new AtomicBoolean();
                plugin.execute(blockedReq.context, ctx -> {
                    blockedChainCalled.set(true);
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertFalse(blockedChainCalled.get());
                assertTrue(blockedReq.context.isCompleted());
                FullHttpResponse httpResp = blockedReq.readOutboundResponse();
                try {
                    assertNotNull(httpResp);
                    assertEquals(403, httpResp.status().code());
                    assertEquals("py-guard", httpResp.headers().get("X-Blocked-By"));
                    assertTrue(httpResp.content().toString(StandardCharsets.UTF_8).contains("py-guard"));
                } finally {
                    if (httpResp != null) {
                        httpResp.release();
                    }
                    blockedReq.close();
                }
            } finally {
                plugin.close();
            }
        } finally {
            Files.deleteIfExists(sockFile);
        }
    }

    @Test
    void pythonRunnerOverTcpReusesPooledConnectionsUnderConcurrencyAndNeverBlocksCallerThread() throws Exception {
        Path pythonScript = resolveExtRunnersDir().resolve("python-runner/example_plugins.py");
        try (RunnerProcess proc = startRunner(List.of("python3", pythonScript.toString(), "--socket", "tcp://127.0.0.1:0"))) {
            String tcpUri = proc.readySocketUri;
            assertTrue(tcpUri.startsWith("tcp://127.0.0.1:"), "非预期 TCP 地址: " + tcpUri);

            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse(tcpUri);
            try (ExtPluginClient client = new ExtPluginClient(endpoint, 3_000, 4)) {
                int totalCalls = 32;
                ExecutorService callers = Executors.newFixedThreadPool(8);
                try {
                    List<CompletableFuture<ExtPluginResponse>> futures = new ArrayList<>(totalCalls);
                    for (int i = 0; i < totalCalls; i++) {
                        final int idx = i;
                        futures.add(CompletableFuture.supplyAsync(() -> {
                            ExtPluginRequest req = new ExtPluginRequest(
                                    List.of(new ExtPluginConf("py-tag", Map.of("tag", "req-" + idx))),
                                    "GET",
                                    "/items/" + idx,
                                    "/items/" + idx,
                                    "127.0.0.1",
                                    Map.of());
                            return client.callAsync(req).join();
                        }, callers));
                    }
                    for (int i = 0; i < totalCalls; i++) {
                        ExtPluginResponse resp = futures.get(i).get(5, TimeUnit.SECONDS);
                        assertFalse(resp.isStop());
                        assertEquals("req-" + i, resp.setHeaders().get("X-Py-Tag"));
                    }
                } finally {
                    callers.shutdownNow();
                }

                // 验证连接池复用：32 次并发调用最多创建 <= poolSize(4) 条底层长连接
                int created = client.transportPool().totalCreatedConnections();
                assertTrue(created >= 1 && created <= 4, "应复用连接池内长连接，实际新建数: " + created);
                assertTrue(client.transportPool().idleCount() >= 1);
            }
        }
    }

    @Test
    void timeoutHonorsAllowDegradationFailClosed502AndFailOpenContinue() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (ServerSocket hangingServer = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                while (!hangingServer.isClosed()) {
                    try {
                        Socket accepted = hangingServer.accept();
                        Thread holder = new Thread(() -> {
                            try (accepted) {
                                // 刻意不回写任何字节，模拟 Runner 挂起超时
                                releaseServer.await(10, TimeUnit.SECONDS);
                            } catch (Exception ignored) {
                                // 结束
                            }
                        });
                        holder.setDaemon(true);
                        holder.start();
                    } catch (IOException ex) {
                        break;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            String socketUri = "tcp://127.0.0.1:" + hangingServer.getLocalPort();

            // 1. allowDegradation = false -> 不阻塞调用方线程（EventLoop），超时后返回 502 "External plugin unavailable"
            RoutePlugin failClosed = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 150,
                    "poolSize", 2,
                    "allowDegradation", false,
                    "conf", List.of(Map.of("name", "slow"))));
            try {
                GatewayHarness ctx1 = newGatewayContext("GET", "/slow", Map.of());
                AtomicBoolean chainCalled1 = new AtomicBoolean();
                long callStartNanos = System.nanoTime();
                CompletableFuture<Void> future1 = failClosed.execute(ctx1.context, c -> {
                    chainCalled1.set(true);
                    return CompletableFuture.completedFuture(null);
                });
                long submitElapsedMillis = (System.nanoTime() - callStartNanos) / 1_000_000L;
                assertTrue(submitElapsedMillis < 80L, "execute() 必须非阻塞立即返回，实际耗时: " + submitElapsedMillis + " ms");
                future1.get(3, TimeUnit.SECONDS);

                assertFalse(chainCalled1.get());
                assertTrue(ctx1.context.isCompleted());
                FullHttpResponse resp = ctx1.readOutboundResponse();
                try {
                    assertNotNull(resp);
                    assertEquals(502, resp.status().code());
                    assertEquals("External plugin unavailable", resp.content().toString(StandardCharsets.UTF_8));
                } finally {
                    if (resp != null) {
                        resp.release();
                    }
                    ctx1.close();
                }
            } finally {
                failClosed.close();
            }

            // 2. allowDegradation = true -> 超时后在守护工作线程降级放行后续 FilterChain
            RoutePlugin failOpen = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 150,
                    "poolSize", 2,
                    "allowDegradation", true,
                    "conf", List.of(Map.of("name", "slow"))));
            try {
                String callerThread = Thread.currentThread().getName();
                AtomicReference<String> continuationThread = new AtomicReference<>();
                GatewayHarness ctx2 = newGatewayContext("GET", "/slow", Map.of());
                AtomicBoolean chainCalled2 = new AtomicBoolean();
                failOpen.execute(ctx2.context, c -> {
                    chainCalled2.set(true);
                    continuationThread.set(Thread.currentThread().getName());
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertTrue(chainCalled2.get());
                assertFalse(ctx2.context.isCompleted());
                assertNotNull(continuationThread.get());
                assertNotEquals(callerThread, continuationThread.get());
                assertTrue(continuationThread.get().startsWith("rover-ext-plugin-"));
                ctx2.close();
            } finally {
                failOpen.close();
            }
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void maliciousRunnerAttemptingToInjectFramingHeadersIsBlockedAtomically() throws Exception {
        String evilJson = """
                {
                  "action": "continue",
                  "setRespHeaders": {"X-Safe": "1", "Content-Length": "9999"}
                }
                """;
        ByteBuffer replyBuf = ExtPluginProtocol.encodeFrame(
                ExtPluginProtocol.TYPE_RESP_CALL,
                evilJson.getBytes(StandardCharsets.UTF_8));
        byte[] replyBytes = new byte[replyBuf.remaining()];
        replyBuf.get(replyBytes);

        try (ServerSocket evilServer = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                while (!evilServer.isClosed()) {
                    try (Socket conn = evilServer.accept()) {
                        InputStream in = conn.getInputStream();
                        byte[] header = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
                        if (header.length < ExtPluginProtocol.HEADER_BYTES) {
                            continue;
                        }
                        int len = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).getInt(6);
                        in.readNBytes(len);
                        OutputStream out = conn.getOutputStream();
                        out.write(replyBytes);
                        out.flush();
                    } catch (IOException ex) {
                        break;
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            String socketUri = "tcp://127.0.0.1:" + evilServer.getLocalPort();

            // 1. 直接通过 Client 调用抛出 ExtPluginProtocolException
            try (ExtPluginClient client = new ExtPluginClient(ExtPluginEndpoint.parse(socketUri), 2_000, 2)) {
                assertThrows(
                        ExtPluginProtocolException.class,
                        () -> client.call(new ExtPluginRequest(
                                List.of(new ExtPluginConf("evil", Map.of())),
                                "GET",
                                "/evil",
                                "/evil",
                                "127.0.0.1",
                                Map.of())));
            }

            // 2. 通过 RoutePlugin 调用：既不注入 Content-Length，也不残留部分 X-Safe，并拒绝 502
            RoutePlugin plugin = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 2_000,
                    "allowDegradation", false,
                    "conf", List.of(Map.of("name", "evil"))));
            try {
                GatewayHarness harness = newGatewayContext("GET", "/evil", Map.of());
                plugin.execute(harness.context, c -> CompletableFuture.completedFuture(null))
                        .get(3, TimeUnit.SECONDS);

                assertTrue(harness.context.responseHeaderOps().isEmpty(), "非法帧头响应不得产生任何部分响应头改写");
                FullHttpResponse resp = harness.readOutboundResponse();
                try {
                    assertNotNull(resp);
                    assertEquals(502, resp.status().code());
                } finally {
                    if (resp != null) {
                        resp.release();
                    }
                    harness.close();
                }
            } finally {
                plugin.close();
            }
        }
    }

    @Test
    void compiledRustRunnerWorksEndToEndOverUnixSocketAndTcp() throws Exception {
        Assumptions.assumeTrue(isCargoAvailable(), "cargo 不可用，跳过 Rust runner 跨语言集成测试");

        Path rustDir = resolveExtRunnersDir().resolve("rust-runner");
        assertTrue(Files.isDirectory(rustDir), "缺少 rust-runner 目录: " + rustDir);

        Process build = new ProcessBuilder("cargo", "build", "--offline")
                .directory(rustDir.toFile())
                .redirectErrorStream(true)
                .start();
        String buildOutput = new String(build.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(build.waitFor(60, TimeUnit.SECONDS), "cargo build 超时");
        assertEquals(0, build.exitValue(), "cargo build 失败:\n" + buildOutput);

        Path binary = rustDir.resolve("target/debug/rover-rust-runner");
        assertTrue(Files.isExecutable(binary), "缺少编译产物: " + binary);

        // 1. Unix Domain Socket 测试 rust-guard + rust-tag
        Path sockFile = shortUnixSocketPath("rs-uds");
        String unixUri = "unix://" + sockFile;
        try (RunnerProcess ignored = startRunner(List.of(binary.toString(), "--socket", unixUri))) {
            RoutePlugin plugin = factory.create(Map.of(
                    "socket", unixUri,
                    "timeoutMillis", 2_000,
                    "poolSize", 4,
                    "conf", List.of(
                            Map.of("name", "rust-guard", "value", Map.of("header", "X-Api-Token", "token", "rs-token")),
                            Map.of("name", "rust-tag", "value", Map.of(
                                    "setHeaders", Map.of("X-From-Rust", "uds-fast"),
                                    "rewriteUri", "/v3/rust-rewritten",
                                    "setRespHeaders", Map.of("X-Ext-Lang", "rust"))))));
            try {
                GatewayHarness okReq = newGatewayContext("GET", "/v1/rust", Map.of("X-Api-Token", "rs-token"));
                AtomicBoolean chainCalled = new AtomicBoolean();
                plugin.execute(okReq.context, c -> {
                    chainCalled.set(true);
                    return CompletableFuture.completedFuture(null);
                }).get(3, TimeUnit.SECONDS);

                assertTrue(chainCalled.get());
                assertEquals("passed", okReq.context.requestHeader("X-Rust-Guard"));
                assertEquals("uds-fast", okReq.context.requestHeader("X-From-Rust"));
                assertEquals("/v3/rust-rewritten", okReq.context.requestUri());
                assertEquals(List.of(ResponseHeaderOp.set("X-Ext-Lang", "rust")), okReq.context.responseHeaderOps());
                okReq.close();

                // 缺少令牌时 rust-guard 直接返回 403
                GatewayHarness deniedReq = newGatewayContext("GET", "/v1/rust", Map.of());
                plugin.execute(deniedReq.context, c -> CompletableFuture.completedFuture(null))
                        .get(3, TimeUnit.SECONDS);
                FullHttpResponse resp = deniedReq.readOutboundResponse();
                try {
                    assertNotNull(resp);
                    assertEquals(403, resp.status().code());
                    assertEquals("rust-guard", resp.headers().get("X-Blocked-By"));
                } finally {
                    if (resp != null) {
                        resp.release();
                    }
                    deniedReq.close();
                }
            } finally {
                plugin.close();
            }
        } finally {
            Files.deleteIfExists(sockFile);
        }

        // 2. TCP 测试并发连接复用与 close() 资源回收
        try (RunnerProcess proc = startRunner(List.of(binary.toString(), "--socket", "tcp://127.0.0.1:0"))) {
            ExtPluginClient client = new ExtPluginClient(ExtPluginEndpoint.parse(proc.readySocketUri), 2_000, 3);
            try {
                assertTrue(client.pingAsync().get(2, TimeUnit.SECONDS));
                for (int i = 0; i < 12; i++) {
                    ExtPluginResponse resp = client.call(new ExtPluginRequest(
                            List.of(new ExtPluginConf("rust-tag", Map.of("tag", "v-" + i))),
                            "GET",
                            "/rust/" + i,
                            "/rust/" + i,
                            "127.0.0.1",
                            Map.of()));
                    assertEquals("v-" + i, resp.setHeaders().get("X-Rust-Tag"));
                }
                assertEquals(1, client.transportPool().totalCreatedConnections(), "顺序调用应 100% 复用同一长连接");
            } finally {
                client.close();
            }
            assertEquals(0, client.transportPool().liveConnectionCount());
            assertEquals(0, client.transportPool().idleCount());
        }
    }

    @Test
    void asyncCallbackSwitchesBackToRealNettyEventLoopUnderHighConcurrencyWithZeroErrors() throws Exception {
        Path pythonScript = resolveExtRunnersDir().resolve("python-runner/example_plugins.py");
        try (RunnerProcess proc = startRunner(List.of("python3", pythonScript.toString(), "--socket", "tcp://127.0.0.1:0"))) {
            RoutePlugin plugin = factory.create(Map.of(
                    "socket", proc.readySocketUri,
                    "timeoutMillis", 3_000,
                    "poolSize", 8,
                    "conf", List.of(Map.of(
                            "name", "py-tag",
                            "value", Map.of(
                                    "setHeaders", Map.of("X-From-Py", "loop-safe"),
                                    "rewriteUri", "/v2/loop-ok",
                                    "setRespHeaders", Map.of("X-Resp-Loop", "ok"))))));
            EventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(4);
            int concurrency = 128;
            List<LocalChannel> channels = new ArrayList<>(concurrency);
            List<DefaultFullHttpRequest> requests = new ArrayList<>(concurrency);
            try {
                List<CompletableFuture<Boolean>> futures = new ArrayList<>(concurrency);
                for (int i = 0; i < concurrency; i++) {
                    LocalChannel channel = new LocalChannel();
                    channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    eventLoopGroup.register(channel).sync();
                    channels.add(channel);

                    DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                            HttpVersion.HTTP_1_1,
                            HttpMethod.GET,
                            "/v1/item/" + i);
                    req.headers().set(HttpHeaderNames.HOST, "gateway.local");
                    req.headers().set("X-Req-Index", Integer.toString(i));
                    requests.add(req);

                    GatewayRequestContext gwCtx = new GatewayRequestContext(
                            channel.pipeline().firstContext(),
                            req,
                            "/v1/item/" + i);

                    AtomicBoolean ranOnEventLoop = new AtomicBoolean();
                    CompletableFuture<Boolean> done = new CompletableFuture<>();
                    channel.eventLoop().execute(() -> plugin.execute(gwCtx, ctx -> {
                        ranOnEventLoop.set(channel.eventLoop().inEventLoop());
                        return CompletableFuture.completedFuture(null);
                    }).whenComplete((ignored, err) -> {
                        if (err != null) {
                            done.completeExceptionally(err);
                            return;
                        }
                        boolean ok = ranOnEventLoop.get()
                                && "loop-safe".equals(gwCtx.requestHeader("X-From-Py"))
                                && "/v2/loop-ok".equals(gwCtx.requestUri())
                                && List.of(ResponseHeaderOp.set("X-Resp-Loop", "ok"))
                                        .equals(gwCtx.responseHeaderOps());
                        done.complete(ok);
                    }));
                    futures.add(done);
                }

                for (int i = 0; i < concurrency; i++) {
                    assertTrue(
                            futures.get(i).get(10, TimeUnit.SECONDS),
                            "高并发外部插件回调必须在对应客户端 EventLoop 上完成且零错误，index=" + i);
                }
            } finally {
                plugin.close();
                for (DefaultFullHttpRequest req : requests) {
                    req.release();
                }
                for (LocalChannel ch : channels) {
                    ch.close().syncUninterruptibly();
                }
                eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            }
        }
    }

    private static Path resolveExtRunnersDir() {
        Path direct = Path.of("ext-runners").toAbsolutePath().normalize();
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Path.of("..", "ext-runners").toAbsolutePath().normalize();
        if (Files.isDirectory(parent)) {
            return parent;
        }
        throw new IllegalStateException("未找到 ext-runners 目录（cwd=" + Path.of("").toAbsolutePath() + "）");
    }

    private static Path shortUnixSocketPath(String prefix) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        return Path.of("/tmp", "rv-" + prefix + "-" + id + ".sock");
    }

    private static boolean isCargoAvailable() {
        try {
            Process proc = new ProcessBuilder("cargo", "--version").start();
            return proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private static RunnerProcess startRunner(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        CompletableFuture<String> readyLineFuture = CompletableFuture.supplyAsync(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("READY ")) {
                        return line.substring("READY ".length()).strip();
                    }
                }
                return null;
            } catch (IOException ex) {
                return null;
            }
        });
        String readyUri;
        try {
            readyUri = readyLineFuture.get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            process.destroyForcibly();
            throw new IllegalStateException("等待外部 Runner 启动就绪超时: " + command, ex);
        }
        if (readyUri == null || readyUri.isBlank()) {
            process.destroyForcibly();
            throw new IllegalStateException("外部 Runner 提前退出，未输出 READY 行: " + command);
        }
        return new RunnerProcess(process, readyUri);
    }

    private static GatewayHarness newGatewayContext(String method, String uri, Map<String, String> headers) {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        ChannelHandlerContext chc = channel.pipeline().firstContext();
        DefaultFullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.valueOf(method),
                uri);
        request.headers().set(HttpHeaderNames.HOST, "gateway.local");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            request.headers().set(entry.getKey(), entry.getValue());
        }
        int queryIdx = uri.indexOf('?');
        String path = queryIdx >= 0 ? uri.substring(0, queryIdx) : uri;
        GatewayRequestContext context = new GatewayRequestContext(chc, request, path);
        return new GatewayHarness(channel, request, context);
    }

    private record RunnerProcess(Process process, String readySocketUri) implements AutoCloseable {

        @Override
        public void close() {
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }

    private record GatewayHarness(
            EmbeddedChannel channel,
            DefaultFullHttpRequest request,
            GatewayRequestContext context) {

        List<String> requestHeaders(String name) {
            return request.headers().getAll(name);
        }

        FullHttpResponse readOutboundResponse() {
            channel.runPendingTasks();
            return channel.readOutbound();
        }

        void close() {
            request.release();
            channel.finishAndReleaseAll();
        }
    }
}
