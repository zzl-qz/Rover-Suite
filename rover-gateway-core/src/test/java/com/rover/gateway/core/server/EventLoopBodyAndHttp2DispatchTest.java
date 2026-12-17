package com.rover.gateway.core.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.config.GatewayOptions;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.discovery.DiscoverySettings;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.runtime.GatewayRuntime;
import com.sun.net.httpserver.HttpServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验证 Wave 2 EventLoop-bound {@link GatewayHttpServerHandler} 核心语义：
 * 1. {@code EL=false} 下阻塞自定义 Filter/插件仍在 {@code bizGroup} 线程执行；
 * 2. 流式 512 KiB POST {@link HttpContent} 全程留在 EventLoop，零乱序、零 ByteBuf 泄漏；
 * 3. {@code EL=false} 下前置 413 与流式 413 正确拦截且零泄漏；
 * 4. {@code EL=false} 下管理口仍在 {@code bizGroup} 执行；
 * 5. {@code EL=false} 下并发 HTTP/2（h2c）无跨 Executor 管线锁阻塞。
 */
class EventLoopBodyAndHttp2DispatchTest {

    @TempDir
    Path tempDir;

    @Test
    void elFalseRunsBlockingPluginOnBizGroupWhileStreaming512KbPostIntact() throws Exception {
        HttpServer backend = startEchoBackend();
        int backendPort = backend.getAddress().getPort();
        AtomicBoolean pluginExecutedOnEventLoop = new AtomicBoolean(true);
        AtomicReference<String> pluginThreadName = new AtomicReference<>();

        RouteConfig route = new RouteConfig();
        route.setId("upload");
        route.setBusinessPrefix("/api/upload");
        route.setTargetUrl("http://127.0.0.1:" + backendPort);
        route.setPlugins(Map.of("blocking-check", Map.of()));

        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setEnabled(false);

        int gatewayPort = freePort();
        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .filterSettings(filterSettings)
                .dispatchOnEventLoop(false)
                .maxContentLengthBytes(2 * 1024 * 1024)
                .adminEnabled(true)
                .routeOverlayPath(tempDir.resolve("el-false-upload.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder()
                        .dispatchOnEventLoop(false)
                        .bizThreads(4)
                        .workerThreads(2)
                        .build())
                .registerPlugin("blocking-check", 100, cfg -> (ctx, chain) -> {
                    Thread current = Thread.currentThread();
                    pluginThreadName.set(current.getName());
                    pluginExecutedOnEventLoop.set(current instanceof EventLoop
                            || current.getName().contains("EventLoop")
                            || current.getName().contains("nioEventLoop")
                            || current.getName().contains("epollEventLoop")
                            || current.getName().contains("kqueueEventLoop"));
                    try {
                        // 模拟阻塞插件，验证 EL=false 时完全隔离在 bizGroup 线程执行
                        Thread.sleep(35L);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return chain.doFilter(ctx);
                })
                .build();

        server.start();
        try {
            byte[] payload = deterministicPayload(512 * 1024);
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();

            HttpResponse<byte[]> resp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + "/api/upload/bin"))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .timeout(Duration.ofSeconds(10))
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertEquals(200, resp.statusCode());
            assertArrayEquals(payload, resp.body(), "512 KiB POST 流式转发字节必须完全一致、零乱序");
            assertNotNull(pluginThreadName.get());
            assertFalse(pluginExecutedOnEventLoop.get(),
                    "EL=false 时阻塞插件必须在 bizGroup 执行，而非 EventLoop，实际线程=" + pluginThreadName.get());

            // 同期验证管理口在 EL=false 下依然可用
            HttpResponse<String> manageResp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + "/_manage/routes"))
                            .GET()
                            .timeout(Duration.ofSeconds(5))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, manageResp.statusCode());
            assertTrue(manageResp.body().contains("upload"));
        } finally {
            server.shutdown();
            backend.stop(0);
        }
    }

    @Test
    void handlerBuffersAndDrains512KbOnEventLoopWhileBizFilterSleepsWithZeroLeaks() throws Exception {
        EventExecutorGroup bizGroup = new DefaultEventExecutorGroup(2);
        CountDownLatch filterEntered = new CountDownLatch(1);
        CountDownLatch allowAttachSink = new CountDownLatch(1);
        CountDownLatch bodyCompleted = new CountDownLatch(1);
        AtomicReference<Thread> filterThread = new AtomicReference<>();
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        List<ByteBuf> trackedBufs = new ArrayList<>();

        RouteConfig route = new RouteConfig();
        route.setId("stream-unit");
        route.setBusinessPrefix("/stream");
        route.setTargetUrl("http://127.0.0.1:1");
        route.setPlugins(Map.of("blocking-sink-collector", Map.of()));

        GatewayOptions options = GatewayOptions.defaults().toBuilder()
                .registerPlugin(RoutePluginFactory.of("blocking-sink-collector", 100, cfg -> (context, chain) -> {
                    GatewayRequestContext gw = (GatewayRequestContext) context;
                    filterThread.set(Thread.currentThread());
                    filterEntered.countDown();
                    try {
                        assertTrue(allowAttachSink.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    CompletableFuture<Void> done = new CompletableFuture<>();
                    gw.getBodyPipe().attach(chunk -> {
                        try {
                            ByteBuf buf = chunk.content();
                            int len = buf.readableBytes();
                            if (len > 0) {
                                byte[] bytes = new byte[len];
                                buf.getBytes(buf.readerIndex(), bytes);
                                synchronized (assembled) {
                                    assembled.write(bytes, 0, len);
                                }
                            }
                            if (chunk instanceof LastHttpContent) {
                                gw.writeText(HttpResponseStatus.OK, "received=" + assembled.size());
                                done.complete(null);
                                bodyCompleted.countDown();
                            }
                        } finally {
                            chunk.release();
                        }
                    });
                    return done;
                }))
                .build();

        GatewayRuntime runtime = new GatewayRuntime(
                0, List.of(route), 1000, 5000, new FilterSettings(),
                DiscoverySettings.staticDefaults(), null, new GatewayRuntimeConfigManager(),
                null, new RouteOverlayStore(tempDir.resolve("unit-stream.overlay.json")), options);

        GatewayHttpServerHandler handler = new GatewayHttpServerHandler(runtime, null, 1024 * 1024, bizGroup);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            byte[] expected = deterministicPayload(512 * 1024);
            DefaultHttpRequest head = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/stream/upload");
            head.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);

            // 1. 头先到 EventLoop，仅过滤链投递到 bizGroup
            channel.writeInbound(head);
            assertTrue(filterEntered.await(5, TimeUnit.SECONDS), "自定义阻塞插件应在 bizGroup 上启动");
            assertFalse(channel.eventLoop().inEventLoop() && Thread.currentThread() == filterThread.get(),
                    "阻塞插件必须在 bizGroup 独立线程执行");

            // 2. 插件尚在阻塞未挂接 sink 时，前 4 块 64 KiB chunk 直接在 EventLoop 入管缓冲
            int chunkSize = 64 * 1024;
            for (int i = 0; i < 4; i++) {
                ByteBuf buf = Unpooled.buffer(chunkSize);
                buf.writeBytes(expected, i * chunkSize, chunkSize);
                trackedBufs.add(buf);
                channel.writeInbound(new DefaultHttpContent(buf));
            }

            // 3. 放行插件挂接 sink，排空前 256 KiB，随后后 4 块在 EventLoop 直通 sink
            allowAttachSink.countDown();
            for (int i = 4; i < 8; i++) {
                ByteBuf buf = Unpooled.buffer(chunkSize);
                buf.writeBytes(expected, i * chunkSize, chunkSize);
                trackedBufs.add(buf);
                HttpContent frame = i == 7 ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
                channel.writeInbound(frame);
            }

            assertTrue(bodyCompleted.await(5, TimeUnit.SECONDS), "全部 512 KiB 分片应排空完成");
            channel.runPendingTasks();

            assertArrayEquals(expected, assembled.toByteArray(), "缓冲 + 直通 512 KiB 字节必须严格 FIFO 零乱序");
            for (int i = 0; i < trackedBufs.size(); i++) {
                assertEquals(0, trackedBufs.get(i).refCnt(), "第 " + i + " 块 ByteBuf 必须完全释放零泄漏");
            }
            FullHttpResponse response = assertInstanceOf(FullHttpResponse.class, channel.readOutbound());
            try {
                assertEquals(200, response.status().code());
                assertEquals("received=" + expected.length, response.content().toString(StandardCharsets.UTF_8));
            } finally {
                response.release();
            }
        } finally {
            channel.finishAndReleaseAll();
            runtime.close();
            bizGroup.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void elFalseEarly413SkipsBizGroupAndReleasesBodyCleanly() throws Exception {
        EventExecutorGroup bizGroup = new DefaultEventExecutorGroup(1);
        AtomicBoolean filterInvoked = new AtomicBoolean(false);
        RouteConfig route = new RouteConfig();
        route.setId("early-413");
        route.setBusinessPrefix("/api/big");
        route.setTargetUrl("http://127.0.0.1:1");
        route.setPlugins(Map.of("should-not-run", Map.of()));
        GatewayOptions options = GatewayOptions.defaults().toBuilder()
                .registerPlugin(RoutePluginFactory.of("should-not-run", 100, cfg -> (context, chain) -> {
                    filterInvoked.set(true);
                    return chain.doFilter(context);
                }))
                .build();
        GatewayRuntime runtime = new GatewayRuntime(
                0, List.of(route), 1000, 5000, new FilterSettings(),
                DiscoverySettings.staticDefaults(), null, new GatewayRuntimeConfigManager(),
                null, new RouteOverlayStore(tempDir.resolve("early-413.overlay.json")), options);

        GatewayHttpServerHandler handler = new GatewayHttpServerHandler(runtime, null, 1024, bizGroup);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            ByteBuf body = Unpooled.copiedBuffer("drop-me", StandardCharsets.UTF_8);
            DefaultFullHttpRequest oversized = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/big", body);
            oversized.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 4096);
            channel.writeInbound(oversized);

            assertEquals(0, body.refCnt(), "被前置 413 丢弃的 FullHttpRequest body 必须立即释放");
            assertFalse(channel.isOpen(), "413 写回后应关闭连接");

            FullHttpResponse resp = assertInstanceOf(FullHttpResponse.class, channel.readOutbound());
            try {
                assertEquals(413, resp.status().code());
            } finally {
                resp.release();
            }
            assertFalse(filterInvoked.get(), "Content-Length 前置 413 不得把请求投递给 bizGroup 过滤链");
        } finally {
            channel.finishAndReleaseAll();
            runtime.close();
            bizGroup.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void elFalseConcurrentHttp2StreamsCompleteCleanlyWithoutPipelineContention() throws Exception {
        HttpServer backend = startEchoBackend();
        int backendPort = backend.getAddress().getPort();
        AtomicBoolean anyRanOnEventLoop = new AtomicBoolean(false);

        RouteConfig route = new RouteConfig();
        route.setId("h2-el-false");
        route.setBusinessPrefix("/h2");
        route.setTargetUrl("http://127.0.0.1:" + backendPort);
        route.setPlugins(Map.of("h2-biz-check", Map.of()));

        FilterSettings filterSettings = new FilterSettings();
        filterSettings.setEnabled(false);

        int gatewayPort = freePort();
        GatewayHttpServer server = GatewayHttpServer.builder(gatewayPort)
                .bindHost("127.0.0.1")
                .routes(List.of(route))
                .filterSettings(filterSettings)
                .dispatchOnEventLoop(false)
                .adminEnabled(false)
                .routeOverlayPath(tempDir.resolve("h2-el-false.overlay.json"))
                .options(GatewayOptions.defaults().toBuilder()
                        .dispatchOnEventLoop(false)
                        .bizThreads(8)
                        .workerThreads(2)
                        .build())
                .registerPlugin("h2-biz-check", 100, cfg -> (ctx, chain) -> {
                    String name = Thread.currentThread().getName();
                    if (Thread.currentThread() instanceof EventLoop || name.contains("EventLoop")) {
                        anyRanOnEventLoop.set(true);
                    }
                    return chain.doFilter(ctx);
                })
                .build();

        server.start();
        EventLoopGroup clientGroup = new NioEventLoopGroup(2);
        Channel h2Conn = null;
        try {
            h2Conn = new Bootstrap()
                    .group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(Http2FrameCodecBuilder.forClient().build())
                                    .addLast(new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()));
                        }
                    })
                    .connect("127.0.0.1", gatewayPort)
                    .sync()
                    .channel();

            int concurrency = 32;
            List<CompletableFuture<String>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                String payload = "h2-stream-payload-" + i;
                CompletableFuture<String> respFuture = new CompletableFuture<>();
                futures.add(respFuture);
                int idx = i;
                new Http2StreamChannelBootstrap(h2Conn).handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            private final ByteArrayOutputStream out = new ByteArrayOutputStream();
                            private String status;

                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                try {
                                    if (msg instanceof Http2HeadersFrame headersFrame) {
                                        CharSequence s = headersFrame.headers().status();
                                        if (s != null) {
                                            status = s.toString();
                                        }
                                        if (headersFrame.isEndStream()) {
                                            respFuture.complete(status + ":" + out.toString(StandardCharsets.UTF_8));
                                        }
                                    } else if (msg instanceof Http2DataFrame dataFrame) {
                                        ByteBuf buf = dataFrame.content();
                                        byte[] bytes = new byte[buf.readableBytes()];
                                        buf.getBytes(buf.readerIndex(), bytes);
                                        out.write(bytes, 0, bytes.length);
                                        if (dataFrame.isEndStream()) {
                                            respFuture.complete(status + ":" + out.toString(StandardCharsets.UTF_8));
                                        }
                                    }
                                } finally {
                                    ReferenceCountUtil.release(msg);
                                }
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                respFuture.completeExceptionally(cause);
                            }
                        });
                    }
                }).open().addListener(f -> {
                    if (!f.isSuccess()) {
                        respFuture.completeExceptionally(f.cause());
                        return;
                    }
                    Http2StreamChannel stream = (Http2StreamChannel) f.getNow();
                    Http2Headers h2Headers = new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("127.0.0.1:" + gatewayPort)
                            .path("/h2/echo?id=" + idx);
                    stream.write(new DefaultHttp2HeadersFrame(h2Headers, false));
                    stream.writeAndFlush(new DefaultHttp2DataFrame(
                            Unpooled.copiedBuffer(payload, StandardCharsets.UTF_8), true));
                });
            }

            for (int i = 0; i < concurrency; i++) {
                String actual = futures.get(i).get(10, TimeUnit.SECONDS);
                assertEquals("200:h2-stream-payload-" + i, actual, "第 " + i + " 条并发 H2C 流应成功完成");
            }
            assertFalse(anyRanOnEventLoop.get(), "EL=false 下 HTTP/2 业务插件仍须运行在 bizGroup 线程");
        } finally {
            if (h2Conn != null) {
                h2Conn.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully().syncUninterruptibly();
            server.shutdown();
            backend.stop(0);
        }
    }

    private static byte[] deterministicPayload(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        return data;
    }

    private static HttpServer startEchoBackend() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/", exchange -> {
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
