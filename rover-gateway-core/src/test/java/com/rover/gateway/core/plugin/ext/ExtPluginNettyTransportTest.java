package com.rover.gateway.core.plugin.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.ExtPluginPreReqFactory;
import com.rover.gateway.core.server.IoTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ResourceLeakDetector;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Netty EventLoop 非阻塞外部插件传输专项测试：
 * <ul>
 *   <li>验证入站 EventLoop 0 线程切换（TCP 与原生 Epoll/KQueue UDS）；</li>
 *   <li>验证原生 Netty UDS 与纯 NIO 回退 JDK 17 UDS 双路径端到端通信；</li>
 *   <li>验证 >64KiB 大帧收发、多插件顺序编排、连接中断自动剔除重建、超时脏连接驱逐与 ByteBuf 零泄漏。</li>
 * </ul>
 */
class ExtPluginNettyTransportTest {

    private final ExtPluginPreReqFactory factory = new ExtPluginPreReqFactory();

    @Test
    void tcpCallbackRunsDirectlyOnInboundEventLoopWithZeroThreadHopsAndChainsMultiplePlugins() throws Exception {
        IoTransport transport = IoTransport.current();
        EventLoopGroup group = transport.newGroup(2);
        ServerSocket runnerServer = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        Thread runnerThread = startEchoRvrpServer(runnerServer);
        Channel serverChannel = null;
        Channel inboundClientChannel = null;
        RoutePlugin pluginA = null;
        RoutePlugin pluginB = null;
        DefaultFullHttpRequest httpRequest = null;

        try {
            serverChannel = new ServerBootstrap()
                    .group(group)
                    .channel(transport.serverChannelClass())
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    })
                    .bind(InetAddress.getLoopbackAddress(), 0)
                    .sync()
                    .channel();
            InetSocketAddress localServerAddr = (InetSocketAddress) serverChannel.localAddress();

            inboundClientChannel = new Bootstrap()
                    .group(group)
                    .channel(transport.clientChannelClass())
                    .handler(new ChannelInboundHandlerAdapter())
                    .connect(localServerAddr)
                    .sync()
                    .channel();

            EventLoop inboundLoop = inboundClientChannel.eventLoop();
            Thread inboundThread = inboundLoop.submit(Thread::currentThread).get(2, TimeUnit.SECONDS);
            String socketUri = "tcp://127.0.0.1:" + runnerServer.getLocalPort();

            // 1. 直接验证 ExtPluginClient.callAsync(req, inboundLoop) 回调直接发生在入站 EventLoop（0 hop）
            try (ExtPluginClient client = new ExtPluginClient(ExtPluginEndpoint.parse(socketUri), 2_000, 4)) {
                AtomicReference<Thread> callbackThread = new AtomicReference<>();
                CompletableFuture<ExtPluginResponse> rpc = new CompletableFuture<>();
                inboundLoop.execute(() -> {
                    ExtPluginRequest req = new ExtPluginRequest(
                            List.of(new ExtPluginConf("hop-check", Map.of("step", "direct"))),
                            "GET",
                            "/hop",
                            "/hop",
                            "127.0.0.1",
                            Map.of());
                    client.callAsync(req, inboundLoop).whenComplete((resp, err) -> {
                        callbackThread.set(Thread.currentThread());
                        if (err != null) {
                            rpc.completeExceptionally(err);
                        } else {
                            rpc.complete(resp);
                        }
                    });
                });
                ExtPluginResponse resp = rpc.get(3, TimeUnit.SECONDS);
                assertFalse(resp.isStop());
                assertEquals("hop-check", resp.setHeaders().get("X-Echo-Plugin"));
                assertSame(inboundThread, callbackThread.get(), "外部插件 TCP 回调必须直接发生在入站 EventLoop（0 线程切换）");
            }

            // 2. 验证多插件顺序编排全部在同一个入站 EventLoop 上无切换完成
            pluginA = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 2_000,
                    "poolSize", 4,
                    "conf", List.of(Map.of("name", "plugin-a", "value", Map.of("tag", "a")))));
            pluginB = factory.create(Map.of(
                    "socket", socketUri,
                    "timeoutMillis", 2_000,
                    "poolSize", 4,
                    "conf", List.of(Map.of("name", "plugin-b", "value", Map.of("tag", "b")))));

            httpRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/chain");
            httpRequest.headers().set(HttpHeaderNames.HOST, "gateway.local");
            GatewayRequestContext gwCtx = new GatewayRequestContext(
                    inboundClientChannel.pipeline().firstContext(),
                    httpRequest,
                    "/chain");

            AtomicReference<Thread> afterPluginAThread = new AtomicReference<>();
            AtomicReference<Thread> afterPluginBThread = new AtomicReference<>();
            RoutePlugin finalPluginA = pluginA;
            RoutePlugin finalPluginB = pluginB;
            CompletableFuture<Void> chainedDone = new CompletableFuture<>();

            inboundLoop.execute(() -> finalPluginA.execute(gwCtx, ctxAfterA -> {
                afterPluginAThread.set(Thread.currentThread());
                return finalPluginB.execute(ctxAfterA, ctxAfterB -> {
                    afterPluginBThread.set(Thread.currentThread());
                    return CompletableFuture.completedFuture(null);
                });
            }).whenComplete((ignored, err) -> {
                if (err != null) {
                    chainedDone.completeExceptionally(err);
                } else {
                    chainedDone.complete(null);
                }
            }));

            chainedDone.get(3, TimeUnit.SECONDS);
            assertSame(inboundThread, afterPluginAThread.get(), "插件 A 回调必须直接发生在入站 EventLoop");
            assertSame(inboundThread, afterPluginBThread.get(), "插件 B 回调必须直接发生在入站 EventLoop");
            assertEquals("plugin-b", gwCtx.requestHeader("X-Echo-Plugin"));
            assertEquals(List.of("plugin-a", "plugin-b"), httpRequest.headers().getAll("X-Chain-Hop"));
        } finally {
            if (pluginA != null) {
                pluginA.close();
            }
            if (pluginB != null) {
                pluginB.close();
            }
            if (httpRequest != null) {
                httpRequest.release();
            }
            if (inboundClientChannel != null) {
                inboundClientChannel.close().syncUninterruptibly();
            }
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            runnerServer.close();
            runnerThread.join(2_000);
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void nativeNettyUdsRunsZeroHopOnInboundEventLoopAndNioFallbackAlsoWorksEndToEnd() throws Exception {
        Path pythonScript = resolveExtRunnersDir().resolve("python-runner/example_plugins.py");
        assertTrue(Files.isRegularFile(pythonScript), "缺少 Python runner 脚本: " + pythonScript);

        Path sockFile = shortUnixSocketPath("netty-uds");
        String socketUri = "unix://" + sockFile;
        IoTransport currentTransport = IoTransport.current();
        EventLoopGroup group = currentTransport.newGroup(1);
        EventLoop inboundLoop = group.next();
        Thread inboundThread = inboundLoop.submit(Thread::currentThread).get(2, TimeUnit.SECONDS);

        try (RunnerProcess ignored = startRunner(List.of("python3", pythonScript.toString(), "--socket", socketUri))) {
            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse(socketUri);

            // 1. 原生 Epoll/KQueue UDS 路径验证（在 macOS KQueue / Linux Epoll 下必须启用原生 DomainSocketChannel 且 0 hop）
            try (ExtPluginClient nativeClient = new ExtPluginClient(endpoint, 2_000, 4, currentTransport)) {
                boolean expectNative = currentTransport == IoTransport.EPOLL || currentTransport == IoTransport.KQUEUE;
                assertEquals(expectNative, nativeClient.transportPool().isUsingNativeUds());
                assertTrue(nativeClient.pingAsync(inboundLoop).get(2, TimeUnit.SECONDS));

                AtomicReference<Thread> udsCallbackThread = new AtomicReference<>();
                CompletableFuture<ExtPluginResponse> rpc = new CompletableFuture<>();
                inboundLoop.execute(() -> {
                    ExtPluginRequest req = new ExtPluginRequest(
                            List.of(new ExtPluginConf("py-tag", Map.of("tag", "native-uds"))),
                            "GET",
                            "/uds-zero-hop",
                            "/uds-zero-hop",
                            "127.0.0.1",
                            Map.of());
                    nativeClient.callAsync(req, inboundLoop).whenComplete((resp, err) -> {
                        udsCallbackThread.set(Thread.currentThread());
                        if (err != null) {
                            rpc.completeExceptionally(err);
                        } else {
                            rpc.complete(resp);
                        }
                    });
                });
                ExtPluginResponse resp = rpc.get(3, TimeUnit.SECONDS);
                assertFalse(resp.isStop());
                assertEquals("native-uds", resp.setHeaders().get("X-Py-Tag"));
                if (expectNative) {
                    assertSame(inboundThread, udsCallbackThread.get(), "原生 Netty UDS 回调必须发生在入站 EventLoop（0 hop）");
                }
                assertEquals(1, nativeClient.transportPool().totalCreatedConnections(), "同 EventLoop UDS 应复用单条连接");
            }

            // 2. 模拟无 native transport 的纯 NIO 环境 -> 平滑回退 JDK 17 UnixDomainSocketAddress 路径
            try (ExtPluginClient fallbackClient = new ExtPluginClient(endpoint, 2_000, 2, IoTransport.NIO)) {
                assertFalse(fallbackClient.transportPool().isUsingNativeUds());
                assertTrue(fallbackClient.pingAsync().get(2, TimeUnit.SECONDS));
                ExtPluginResponse resp = fallbackClient.call(new ExtPluginRequest(
                        List.of(new ExtPluginConf("py-tag", Map.of("tag", "jdk-fallback"))),
                        "GET",
                        "/uds-fallback",
                        "/uds-fallback",
                        "127.0.0.1",
                        Map.of()));
                assertFalse(resp.isStop());
                assertEquals("jdk-fallback", resp.setHeaders().get("X-Py-Tag"));
                assertEquals(1, fallbackClient.transportPool().totalCreatedConnections());
            }
        } finally {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            Files.deleteIfExists(sockFile);
        }
    }

    @Test
    void largeFrameOver64KiBReassemblesCleanlyAndReusesConnection() throws Exception {
        String largeValue = "L".repeat(80 * 1024);
        byte[] largeRespJson = ("{\"action\":\"continue\",\"setHeaders\":{\"X-Large-80K\":\"" + largeValue + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] smallRespJson = "{\"action\":\"continue\",\"setHeaders\":{\"X-After-Large\":\"ok\"}}"
                .getBytes(StandardCharsets.UTF_8);

        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try (Socket conn = server.accept()) {
                    InputStream in = conn.getInputStream();
                    OutputStream out = conn.getOutputStream();
                    for (byte[] replyPayload : List.of(largeRespJson, smallRespJson)) {
                        byte[] hdr = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
                        if (hdr.length < ExtPluginProtocol.HEADER_BYTES) {
                            break;
                        }
                        int reqLen = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN).getInt(6);
                        byte[] reqBody = in.readNBytes(reqLen);
                        assertTrue(reqBody.length == reqLen);
                        ByteBuffer frame = ExtPluginProtocol.encodeFrame(
                                ExtPluginProtocol.TYPE_RESP_CALL,
                                replyPayload);
                        out.write(frame.array(), frame.arrayOffset(), frame.remaining());
                        out.flush();
                    }
                } catch (Exception ignored) {
                    // 测试结束
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse("tcp://127.0.0.1:" + server.getLocalPort());
            try (ExtPluginClient client = new ExtPluginClient(endpoint, 3_000, 1)) {
                ExtPluginRequest bigReq = new ExtPluginRequest(
                        List.of(new ExtPluginConf("big", Map.of("blob", "R".repeat(70 * 1024)))),
                        "POST",
                        "/big-frame",
                        "/big-frame",
                        "127.0.0.1",
                        Map.of("X-Big-Req", "yes"));
                ExtPluginResponse r1 = client.call(bigReq);
                assertEquals(largeValue, r1.setHeaders().get("X-Large-80K"));

                ExtPluginResponse r2 = client.call(new ExtPluginRequest(
                        List.of(new ExtPluginConf("small", Map.of())),
                        "GET",
                        "/small",
                        "/small",
                        "127.0.0.1",
                        Map.of()));
                assertEquals("ok", r2.setHeaders().get("X-After-Large"));
                assertEquals(1, client.transportPool().totalCreatedConnections());
            }
            serverThread.join(2_000);
        }
    }

    @Test
    void brokenConnectionAutoEvictsAndRebuildsWithZeroByteBufLeaksUnderParanoidDetector() throws Exception {
        ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        AtomicInteger acceptedCount = new AtomicInteger();
        CountDownLatch firstClosed = new CountDownLatch(1);

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket conn = server.accept();
                        int connSeq = acceptedCount.incrementAndGet();
                        Thread worker = new Thread(() -> {
                            try (conn) {
                                InputStream in = conn.getInputStream();
                                OutputStream out = conn.getOutputStream();
                                // 连接 1：正常返回 1 帧后立即服务端主动断开，模拟对端重启/空闲断链
                                if (connSeq == 1) {
                                    readSingleRequest(in);
                                    writeContinueResponse(out, "conn-1");
                                    conn.close();
                                    firstClosed.countDown();
                                    return;
                                }
                                // 连接 2：验证断链后透明自动重建并成功响应，随后再次断开进入超时测试
                                if (connSeq == 2) {
                                    readSingleRequest(in);
                                    writeContinueResponse(out, "conn-2");
                                    conn.close();
                                    return;
                                }
                                // 连接 3：故意挂起触发客户端超时，验证脏连接被驱逐不还池
                                if (connSeq == 3) {
                                    readSingleRequest(in);
                                    Thread.sleep(600);
                                    writeContinueResponse(out, "late-dirty-response");
                                    return;
                                }
                                // 连接 4+：持续正常响应
                                while (readSingleRequest(in)) {
                                    writeContinueResponse(out, "conn-" + connSeq);
                                }
                            } catch (Exception ignored) {
                                // 连接关闭
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException ex) {
                        break;
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse("tcp://127.0.0.1:" + server.getLocalPort());
            ExtPluginRequest req = new ExtPluginRequest(
                    List.of(new ExtPluginConf("resilience", Map.of())),
                    "GET",
                    "/resilience",
                    "/resilience",
                    "127.0.0.1",
                    Map.of());

            try (ExtPluginClient client = new ExtPluginClient(endpoint, 180, 1)) {
                // 1. 首次调用走连接 1，正常返回
                ExtPluginResponse r1 = client.call(req);
                assertEquals("conn-1", r1.setHeaders().get("X-Conn"));
                assertEquals(1, client.transportPool().totalCreatedConnections());

                // 等待服务端关闭连接 1
                assertTrue(firstClosed.await(2, TimeUnit.SECONDS));

                // 2. 第二次调用自动剔除坏连接并透明重建连接 2 且无感成功
                ExtPluginResponse r2 = client.call(req);
                assertEquals("conn-2", r2.setHeaders().get("X-Conn"));
                assertEquals(2, client.transportPool().totalCreatedConnections());

                // 3. 第三次调用重建连接 3 并触发超时 -> 抛出 SocketTimeoutException 且驱逐脏连接
                assertThrows(SocketTimeoutException.class, () -> client.call(req));
                assertEquals(0, client.transportPool().idleCount(), "超时脏连接绝不可还回空闲池");
                assertEquals(0, client.transportPool().liveConnectionCount(), "超时脏连接必须被关闭驱逐");

                // 4. 第四次调用使用全新的连接 4，收到干净响应（无连接 3 的迟到脏数据串包）
                ByteBuf preEncoded = ExtPluginProtocol.encodeRequestFrameBuf(PooledByteBufAllocator.DEFAULT, req);
                ExtPluginResponse r4 = client.callAsyncFrame(preEncoded, null).get(2, TimeUnit.SECONDS);
                assertEquals("conn-4", r4.setHeaders().get("X-Conn"));
                assertEquals(0, preEncoded.refCnt(), "发送后的池化请求 ByteBuf 必须被彻底释放（refCnt == 0）");

                // 5. 第五次复用连接 4，验证连接数不再增长
                ExtPluginResponse r5 = client.call(req);
                assertEquals("conn-4", r5.setHeaders().get("X-Conn"));
                assertEquals(4, client.transportPool().totalCreatedConnections());
                assertEquals(1, client.transportPool().idleCount());

                // 6. 关闭客户端后传入池化 ByteBuf 也必须立即释放不泄漏
                client.close();
                ByteBuf afterCloseBuf = ExtPluginProtocol.encodeRequestFrameBuf(PooledByteBufAllocator.DEFAULT, req);
                CompletableFuture<ExtPluginResponse> failed = client.callAsyncFrame(afterCloseBuf, null);
                assertTrue(failed.isCompletedExceptionally());
                assertEquals(0, afterCloseBuf.refCnt(), "客户端关闭路径也必须立即释放调用方移交的 ByteBuf");
                assertEquals(0, client.transportPool().liveConnectionCount());
                assertEquals(0, client.transportPool().idleCount());
            }
        } finally {
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void directPooledByteBufProtocolCodecAndIdleEvictionWorkWithoutLeaks() throws Exception {
        ByteBuf directResp = PooledByteBufAllocator.DEFAULT.directBuffer(128);
        try {
            directResp.writeCharSequence(
                    "{\"action\":\"continue\",\"setHeaders\":{\"X-Direct\":\"ok\"}}",
                    StandardCharsets.UTF_8);
            ExtPluginResponse decoded = ExtPluginProtocol.decodeResponse(directResp);
            assertFalse(decoded.isStop());
            assertEquals("ok", decoded.setHeaders().get("X-Direct"));
        } finally {
            directResp.release();
        }
        assertEquals(0, directResp.refCnt());

        ByteBuf directErr = PooledByteBufAllocator.DEFAULT.directBuffer(64);
        try {
            directErr.writeCharSequence("{\"message\":\"direct-err\"}", StandardCharsets.UTF_8);
            assertEquals("direct-err", ExtPluginProtocol.decodeErrorMessage(directErr));
        } finally {
            directErr.release();
        }
        assertEquals(0, directErr.refCnt());

        // 空闲超时（1s）自动关闭并清理空闲连接
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread serverThread = startEchoRvrpServer(server);
            ExtPluginEndpoint endpoint = ExtPluginEndpoint.parse("tcp://127.0.0.1:" + server.getLocalPort());
            try (ExtPluginTransportPool shortIdlePool =
                         new ExtPluginTransportPool(endpoint, 2, IoTransport.current(), 1)) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                ExtPluginProtocol.Frame reply = shortIdlePool.exchange(
                        ExtPluginProtocol.TYPE_REQ_CALL,
                        "{\"conf\":[{\"name\":\"idle-check\"}],\"method\":\"GET\",\"path\":\"/\",\"uri\":\"/\",\"clientIp\":\"127.0.0.1\",\"headers\":{}}"
                                .getBytes(StandardCharsets.UTF_8),
                        deadline);
                assertEquals(ExtPluginProtocol.TYPE_RESP_CALL, reply.type());
                assertEquals(1, shortIdlePool.idleCount());

                long waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < waitEnd && shortIdlePool.liveConnectionCount() > 0) {
                    Thread.sleep(50);
                }
                assertEquals(0, shortIdlePool.liveConnectionCount(), "超过空闲超时后连接应自动回收关闭");
                assertEquals(0, shortIdlePool.idleCount(), "空闲连接回收后空闲计数应归零");
            } finally {
                server.close();
                serverThread.join(2_000);
            }
        }
    }

    @Test
    void nativeNettyUdsEndToEndWithCompiledRustRunner() throws Exception {
        Assumptions.assumeTrue(isCargoAvailable(), "cargo 不可用，跳过 Rust runner 原生 UDS 测试");
        Path rustDir = resolveExtRunnersDir().resolve("rust-runner");
        Path releaseBinary = rustDir.resolve("target/release/rover-rust-runner");
        if (!Files.isExecutable(releaseBinary)) {
            Process build = new ProcessBuilder("cargo", "build", "--release", "--offline")
                    .directory(rustDir.toFile())
                    .redirectErrorStream(true)
                    .start();
            String output = new String(build.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(build.waitFor(60, TimeUnit.SECONDS), "cargo build --release 超时");
            assertEquals(0, build.exitValue(), "cargo build --release 失败:\n" + output);
        }
        assertTrue(Files.isExecutable(releaseBinary), "缺少 release 二进制: " + releaseBinary);

        Path sockFile = shortUnixSocketPath("rs-rel-uds");
        String unixUri = "unix://" + sockFile;
        IoTransport transport = IoTransport.current();
        EventLoopGroup group = transport.newGroup(1);
        EventLoop inboundLoop = group.next();
        Thread inboundThread = inboundLoop.submit(Thread::currentThread).get(2, TimeUnit.SECONDS);

        try (RunnerProcess ignored = startRunner(List.of(releaseBinary.toString(), "--socket", unixUri));
             ExtPluginClient client = new ExtPluginClient(ExtPluginEndpoint.parse(unixUri), 2_000, 4, transport)) {
            boolean expectNative = transport == IoTransport.EPOLL || transport == IoTransport.KQUEUE;
            assertEquals(expectNative, client.transportPool().isUsingNativeUds());
            assertTrue(client.pingAsync(inboundLoop).get(2, TimeUnit.SECONDS));

            for (int i = 0; i < 16; i++) {
                final int idx = i;
                AtomicReference<Thread> cbThread = new AtomicReference<>();
                CompletableFuture<ExtPluginResponse> future = new CompletableFuture<>();
                inboundLoop.execute(() -> client.callAsync(
                        new ExtPluginRequest(
                                List.of(new ExtPluginConf("rust-tag", Map.of("tag", "rel-" + idx))),
                                "GET",
                                "/rel/" + idx,
                                "/rel/" + idx,
                                "127.0.0.1",
                                Map.of()),
                        inboundLoop).whenComplete((resp, err) -> {
                            cbThread.set(Thread.currentThread());
                            if (err != null) {
                                future.completeExceptionally(err);
                            } else {
                                future.complete(resp);
                            }
                        }));
                ExtPluginResponse resp = future.get(3, TimeUnit.SECONDS);
                assertNotNull(resp);
                assertEquals("rel-" + idx, resp.setHeaders().get("X-Rust-Tag"));
                if (expectNative) {
                    assertSame(inboundThread, cbThread.get(), "Rust Runner 原生 UDS 回调必须 0 hop 在入站 EventLoop 完成");
                }
            }
            assertEquals(1, client.transportPool().totalCreatedConnections());
        } finally {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            Files.deleteIfExists(sockFile);
        }
    }

    private static Thread startEchoRvrpServer(ServerSocket server) {
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket conn = server.accept();
                    Thread worker = new Thread(() -> {
                        try (conn) {
                            InputStream in = conn.getInputStream();
                            OutputStream out = conn.getOutputStream();
                            while (true) {
                                byte[] header = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
                                if (header.length < ExtPluginProtocol.HEADER_BYTES) {
                                    break;
                                }
                                int len = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).getInt(6);
                                byte[] payload = in.readNBytes(len);
                                String json = new String(payload, StandardCharsets.UTF_8);
                                String pluginName = extractFirstPluginName(json);
                                String replyJson = "{\"action\":\"continue\",\"setHeaders\":{\"X-Echo-Plugin\":\""
                                        + pluginName
                                        + "\"},\"addHeaders\":{\"X-Chain-Hop\":\""
                                        + pluginName
                                        + "\"}}";
                                ByteBuffer frame = ExtPluginProtocol.encodeFrame(
                                        ExtPluginProtocol.TYPE_RESP_CALL,
                                        replyJson.getBytes(StandardCharsets.UTF_8));
                                out.write(frame.array(), frame.arrayOffset(), frame.remaining());
                                out.flush();
                            }
                        } catch (Exception ignored) {
                            // 连接关闭
                        }
                    });
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ex) {
                    break;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String extractFirstPluginName(String json) {
        int keyIdx = json.indexOf("\"name\":\"");
        if (keyIdx < 0) {
            return "unknown";
        }
        int start = keyIdx + "\"name\":\"".length();
        int end = json.indexOf('"', start);
        return end > start ? json.substring(start, end) : "unknown";
    }

    private static boolean readSingleRequest(InputStream in) throws IOException {
        byte[] header = in.readNBytes(ExtPluginProtocol.HEADER_BYTES);
        if (header.length < ExtPluginProtocol.HEADER_BYTES) {
            return false;
        }
        int len = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).getInt(6);
        byte[] body = in.readNBytes(len);
        return body.length == len;
    }

    private static void writeContinueResponse(OutputStream out, String connLabel) throws IOException {
        byte[] payload = ("{\"action\":\"continue\",\"setHeaders\":{\"X-Conn\":\"" + connLabel + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        ByteBuffer frame = ExtPluginProtocol.encodeFrame(ExtPluginProtocol.TYPE_RESP_CALL, payload);
        out.write(frame.array(), frame.arrayOffset(), frame.remaining());
        out.flush();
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
        throw new IllegalStateException("未找到 ext-runners 目录");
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
        String readyUri = readyLineFuture.get(10, TimeUnit.SECONDS);
        if (readyUri == null || readyUri.isBlank()) {
            process.destroyForcibly();
            throw new IllegalStateException("外部 Runner 启动失败: " + command);
        }
        return new RunnerProcess(process, readyUri);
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
}
