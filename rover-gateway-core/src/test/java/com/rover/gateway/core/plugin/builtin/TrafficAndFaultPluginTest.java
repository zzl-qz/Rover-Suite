package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 验证 fault-injection 与 traffic-mirror 两个内置插件的非阻塞调度、异步隔离、并发保护与配置校验。 */
class TrafficAndFaultPluginTest {

    @Test
    void metadataAndDefaultsMatchContract() {
        FaultInjectionPluginFactory faultFactory = new FaultInjectionPluginFactory();
        assertEquals("fault-injection", faultFactory.name());
        assertEquals(180, faultFactory.defaultPriority());
        assertEquals(RoutePluginConstants.SOURCE_BUILTIN, faultFactory.metadata().source());

        TrafficMirrorPluginFactory mirrorFactory = new TrafficMirrorPluginFactory();
        assertEquals("traffic-mirror", mirrorFactory.name());
        assertEquals(480, mirrorFactory.defaultPriority());
        assertEquals(RoutePluginConstants.SOURCE_BUILTIN, mirrorFactory.metadata().source());
    }

    @Test
    void faultInjectionAbortHandles100PercentZeroPercentAndCustomHeaders() {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();

        // 默认 abort：503 + text/plain
        RoutePlugin defaultAbort = factory.create(Map.of("abort", Map.of()));
        StubRequestContext defaultCtx = new StubRequestContext();
        defaultAbort.execute(defaultCtx, defaultCtx.trackingChain()).join();
        assertFalse(defaultCtx.chainInvoked());
        assertTrue(defaultCtx.isCompleted());
        assertEquals(503, defaultCtx.responseStatus());
        assertEquals(HttpConstants.MEDIA_TYPE_TEXT_UTF8, defaultCtx.responseContentType());
        assertEquals("", defaultCtx.responseBody());

        // 100% 自定义状态码、Content-Type、正文与响应头
        RoutePlugin customAbort = factory.create(Map.of(
                "abort", Map.of(
                        "status", 502,
                        "body", "{\"error\":\"chaos\"}",
                        "contentType", HttpConstants.MEDIA_TYPE_JSON_UTF8,
                        "headers", Map.of("X-Fault", "injected", "Retry-After", "5"),
                        "percentage", 100.0d)));
        StubRequestContext customCtx = new StubRequestContext();
        customAbort.execute(customCtx, customCtx.trackingChain()).join();
        assertFalse(customCtx.chainInvoked());
        assertTrue(customCtx.isCompleted());
        assertEquals(502, customCtx.responseStatus());
        assertEquals(HttpConstants.MEDIA_TYPE_JSON_UTF8, customCtx.responseContentType());
        assertEquals("{\"error\":\"chaos\"}", customCtx.responseBody());
        assertEquals("injected", customCtx.responseHeaders().get("X-Fault"));
        assertEquals("5", customCtx.responseHeaders().get("Retry-After"));

        // 0% 采样完全放行
        RoutePlugin zeroAbort = factory.create(Map.of(
                "abort", Map.of("status", 503, "percentage", 0.0d)));
        StubRequestContext passCtx = new StubRequestContext();
        zeroAbort.execute(passCtx, passCtx.trackingChain()).join();
        assertTrue(passCtx.chainInvoked());
        assertFalse(passCtx.isCompleted());
        assertNull(passCtx.responseStatus());
    }

    @Test
    void faultInjectionDelayIsNonBlockingOnRealNettyEventLoop() throws Exception {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();
        RoutePlugin warmupPlugin = factory.create(Map.of(
                "delay", Map.of("durationMillis", 1, "percentage", 100)));
        RoutePlugin delayPlugin = factory.create(Map.of(
                "delay", Map.of("durationMillis", 80, "percentage", 100)));

        DefaultEventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(1);
        LocalChannel channel = new LocalChannel();
        ChannelInboundHandlerAdapter marker = new ChannelInboundHandlerAdapter();
        channel.pipeline().addLast("marker", marker);
        try {
            eventLoopGroup.register(channel).syncUninterruptibly();
            ChannelHandlerContext channelCtx = channel.pipeline().context(marker);
            assertNotNull(channelCtx);

            // 预热类加载与调度器，确保随后计时仅反映热路径非阻塞返回耗时
            GatewayRequestContext warmupCtx = new GatewayRequestContext(
                    channelCtx,
                    new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/warmup"),
                    "/warmup");
            warmupPlugin.execute(warmupCtx, ctx -> CompletableFuture.completedFuture(null)).get(2, TimeUnit.SECONDS);

            GatewayRequestContext gatewayCtx = new GatewayRequestContext(
                    channelCtx,
                    new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/slow"),
                    "/api/slow");
            AtomicBoolean chainRan = new AtomicBoolean();
            AtomicBoolean ranOnEventLoop = new AtomicBoolean();

            long startNanos = System.nanoTime();
            CompletableFuture<Void> future = delayPlugin.execute(gatewayCtx, ctx -> {
                chainRan.set(true);
                ranOnEventLoop.set(channelCtx.executor().inEventLoop());
                return CompletableFuture.completedFuture(null);
            });
            long executeReturnMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertTrue(executeReturnMillis < 10, "execute() 必须立即非阻塞返回，实际耗时: " + executeReturnMillis + "ms");
            assertFalse(future.isDone(), "延迟到期前 future 不应完成");
            assertFalse(chainRan.get(), "延迟到期前不应执行后续链路");

            future.get(2, TimeUnit.SECONDS);
            long totalElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(totalElapsedMillis >= 65, "总耗时应覆盖配置的 80ms 延迟，实际: " + totalElapsedMillis + "ms");
            assertTrue(chainRan.get());
            assertTrue(ranOnEventLoop.get(), "延迟回调必须保持 Netty EventLoop 亲和性");
        } finally {
            warmupPlugin.close();
            delayPlugin.close();
            channel.close().syncUninterruptibly();
            eventLoopGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void faultInjectionDelayAndAbortCombinedOnEmbeddedChannel() {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();
        RoutePlugin combined = factory.create(Map.of(
                "delay", Map.of("durationMillis", 200, "percentage", 100),
                "abort", Map.of(
                        "status", 503,
                        "body", "delayed-abort",
                        "headers", Map.of("X-Chaos-Stage", "delay+abort"),
                        "percentage", 100)));

        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            ChannelHandlerContext channelCtx = channel.pipeline().firstContext();
            GatewayRequestContext gatewayCtx = new GatewayRequestContext(
                    channelCtx,
                    new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/combined"),
                    "/api/combined");
            AtomicBoolean chainRan = new AtomicBoolean();

            long startNanos = System.nanoTime();
            CompletableFuture<Void> future = combined.execute(gatewayCtx, ctx -> {
                chainRan.set(true);
                return CompletableFuture.completedFuture(null);
            });
            long returnMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertTrue(returnMillis < 10, "EmbeddedChannel 上 execute() 应立即返回，实际: " + returnMillis + "ms");
            assertFalse(future.isDone());
            assertFalse(gatewayCtx.isCompleted());

            channel.advanceTimeBy(150, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertFalse(future.isDone());
            assertFalse(gatewayCtx.isCompleted());

            channel.advanceTimeBy(60, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertTrue(future.isDone());
            assertFalse(chainRan.get());
            assertTrue(gatewayCtx.isCompleted());
            assertEquals(503, gatewayCtx.getStatusCode());

            FullHttpResponse response = channel.readOutbound();
            assertNotNull(response);
            try {
                assertEquals(503, response.status().code());
                assertEquals("delayed-abort", response.content().toString(StandardCharsets.UTF_8));
                assertEquals("delay+abort", response.headers().get("X-Chaos-Stage"));
            } finally {
                response.release();
            }
        } finally {
            combined.close();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void faultInjectionFallbackSchedulerWorksAndClosesCleanly() throws Exception {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();
        RoutePlugin plugin = factory.create(Map.of(
                "delay", Map.of("durationMillis", 50, "percentage", 100)));
        try {
            StubRequestContext stub = new StubRequestContext();
            long startNanos = System.nanoTime();
            CompletableFuture<Void> future = plugin.execute(stub, stub.trackingChain());
            assertFalse(future.isDone());
            future.get(2, TimeUnit.SECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMillis >= 35, "回退调度器应按延迟时间续跑，实际: " + elapsedMillis + "ms");
            assertTrue(stub.chainInvoked());
        } finally {
            plugin.close();
        }
    }

    @Test
    void faultInjectionScopesTrafficWithHeaderMatchAndVars() {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();
        RoutePlugin headerScoped = factory.create(Map.of(
                "abort", Map.of("status", 503, "body", "scoped"),
                "headerMatch", Map.of("name", "X-Chaos", "value", "true")));

        StubRequestContext normalReq = new StubRequestContext();
        headerScoped.execute(normalReq, normalReq.trackingChain()).join();
        assertTrue(normalReq.chainInvoked());
        assertFalse(normalReq.isCompleted());

        StubRequestContext mismatchReq = new StubRequestContext().header("X-Chaos", "false");
        headerScoped.execute(mismatchReq, mismatchReq.trackingChain()).join();
        assertTrue(mismatchReq.chainInvoked());

        StubRequestContext matchedReq = new StubRequestContext().header("X-Chaos", "true");
        headerScoped.execute(matchedReq, matchedReq.trackingChain()).join();
        assertFalse(matchedReq.chainInvoked());
        assertEquals(503, matchedReq.responseStatus());
        assertEquals("scoped", matchedReq.responseBody());

        RoutePlugin varsScoped = factory.create(Map.of(
                "abort", Map.of("status", 504, "body", "vars-hit"),
                "vars", List.of(
                        List.of("http_x_env", "==", "canary"),
                        List.of("arg_debug", "==", "1"),
                        List.of("request_method", "!=", "OPTIONS"))));

        StubRequestContext varsMiss = new StubRequestContext()
                .method("GET")
                .header("X-Env", "canary")
                .query("debug", "0");
        varsScoped.execute(varsMiss, varsMiss.trackingChain()).join();
        assertTrue(varsMiss.chainInvoked());

        StubRequestContext varsHit = new StubRequestContext()
                .method("POST")
                .header("X-Env", "canary")
                .query("debug", "1");
        varsScoped.execute(varsHit, varsHit.trackingChain()).join();
        assertFalse(varsHit.chainInvoked());
        assertEquals(504, varsHit.responseStatus());
        assertEquals("vars-hit", varsHit.responseBody());
    }

    @Test
    void faultInjectionRejectsInvalidConfig() {
        FaultInjectionPluginFactory factory = new FaultInjectionPluginFactory();

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("abort", Map.of("status", 99))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("abort", Map.of("status", 600))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("abort", Map.of("percentage", -0.1))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("abort", Map.of("percentage", 100.1))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("abort", Map.of("contentType", " "))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "abort", Map.of("headers", Map.of("Content-Length", "10")))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "abort", Map.of("headers", Map.of("X-Bad", "a\r\nb")))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "delay", Map.of("durationMillis", 0))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "delay", Map.of("durationMillis", 60_001))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "delay", Map.of("durationMillis", 100, "percentage", 101))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "abort", Map.of("status", 503),
                "headerMatch", Map.of("name", "X-Chaos"))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "abort", Map.of("status", 503),
                "vars", List.of(List.of("http_x_test", "~=", "1")))));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "abort", Map.of("status", 503),
                "vars", List.of(List.of("unknown_var", "==", "1")))));
    }

    @Test
    void trafficMirrorForwardsAsynchronouslyWithZeroImpactWhenShadowStalls() throws Exception {
        CountDownLatch receivedLatch = new CountDownLatch(1);
        AtomicReference<String> receivedMethod = new AtomicReference<>();
        AtomicReference<String> receivedUri = new AtomicReference<>();
        AtomicReference<Headers> receivedHeaders = new AtomicReference<>();

        ExecutorService serverPool = Executors.newCachedThreadPool();
        HttpServer shadowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        shadowServer.setExecutor(serverPool);
        shadowServer.createContext("/", exchange -> {
            receivedMethod.set(exchange.getRequestMethod());
            receivedUri.set(exchange.getRequestURI().toString());
            Headers copy = new Headers();
            copy.putAll(exchange.getRequestHeaders());
            receivedHeaders.set(copy);
            receivedLatch.countDown();
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = "shadow-ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        shadowServer.start();

        TrafficMirrorPluginFactory factory = new TrafficMirrorPluginFactory();
        int port = shadowServer.getAddress().getPort();
        TrafficMirrorPluginFactory.TrafficMirrorPlugin plugin = (TrafficMirrorPluginFactory.TrafficMirrorPlugin)
                factory.create(Map.of(
                        "host", "http://127.0.0.1:" + port,
                        "sampleRatio", 1.0d,
                        "timeoutMillis", 2_000,
                        "maxInflight", 4,
                        "pathPrefix", "/shadow"));

        try {
            DefaultFullHttpRequest inbound = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1,
                    HttpMethod.POST,
                    "/api/orders?id=42");
            inbound.headers().set(HttpHeaderNames.HOST, "primary.example.com");
            inbound.headers().set(HttpHeaderNames.CONNECTION, "keep-alive, X-Hop-Custom");
            inbound.headers().set("X-Hop-Custom", "must-not-forward");
            inbound.headers().set(HttpHeaderNames.CONTENT_LENGTH, "128");
            inbound.headers().set(HttpHeaderNames.TRANSFER_ENCODING, "chunked");
            inbound.headers().set("X-Trace-Id", "trace-99");
            inbound.headers().set("X-Custom-Client", "rover-test");
            try {
                GatewayRequestContext gatewayCtx = new GatewayRequestContext(null, inbound, "/api/orders");
                AtomicBoolean mainChainInvoked = new AtomicBoolean();

                long startNanos = System.nanoTime();
                plugin.execute(gatewayCtx, ctx -> {
                    mainChainInvoked.set(true);
                    return CompletableFuture.completedFuture(null);
                }).join();
                long mainElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertTrue(mainChainInvoked.get());
                assertTrue(mainElapsedMillis < 150,
                        "影子服务端阻塞 500ms 时主链路必须立即完成，实际耗时: " + mainElapsedMillis + "ms");

                assertTrue(receivedLatch.await(3, TimeUnit.SECONDS), "影子服务应在超时内收到镜像请求");
                assertEquals("POST", receivedMethod.get());
                assertEquals("/shadow/api/orders?id=42", receivedUri.get());

                Headers headers = receivedHeaders.get();
                assertEquals("true", headers.getFirst("X-Rover-Mirror"));
                assertEquals("trace-99", headers.getFirst("X-Trace-Id"));
                assertEquals("rover-test", headers.getFirst("X-Custom-Client"));
                assertNull(headers.getFirst("X-Hop-Custom"));
                assertNull(headers.getFirst("Transfer-Encoding"));
                assertNotEquals("primary.example.com", headers.getFirst("Host"));
                assertNotEquals("128", headers.getFirst("Content-Length"));

                awaitCondition(() -> plugin.availablePermits() == 4, 3_000);
                assertEquals(1, plugin.mirroredCount());
                assertEquals(0, plugin.droppedCount());
                assertEquals(0, plugin.failedCount());
            } finally {
                inbound.release();
            }
        } finally {
            plugin.close();
            shadowServer.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void trafficMirrorSampleZeroSkipsAndCustomMirrorHeaderWorks() throws Exception {
        AtomicInteger hitCount = new AtomicInteger();
        CountDownLatch customHeaderLatch = new CountDownLatch(1);
        AtomicReference<Headers> customHeaders = new AtomicReference<>();

        ExecutorService serverPool = Executors.newCachedThreadPool();
        HttpServer shadowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        shadowServer.setExecutor(serverPool);
        shadowServer.createContext("/", exchange -> {
            hitCount.incrementAndGet();
            Headers copy = new Headers();
            copy.putAll(exchange.getRequestHeaders());
            customHeaders.set(copy);
            customHeaderLatch.countDown();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        shadowServer.start();

        int port = shadowServer.getAddress().getPort();
        TrafficMirrorPluginFactory factory = new TrafficMirrorPluginFactory();
        TrafficMirrorPluginFactory.TrafficMirrorPlugin zeroSample = (TrafficMirrorPluginFactory.TrafficMirrorPlugin)
                factory.create(Map.of(
                        "host", "http://127.0.0.1:" + port,
                        "sampleRatio", 0.0d));
        TrafficMirrorPluginFactory.TrafficMirrorPlugin customHeaderPlugin =
                (TrafficMirrorPluginFactory.TrafficMirrorPlugin) factory.create(Map.of(
                        "host", "http://127.0.0.1:" + port,
                        "sampleRatio", 1.0d,
                        "mirrorHeader", Map.of("X-Shadow-Tag", "canary-v2")));

        try {
            for (int i = 0; i < 15; i++) {
                StubRequestContext stub = new StubRequestContext().uri("/api/items?page=" + i);
                zeroSample.execute(stub, stub.trackingChain()).join();
                assertTrue(stub.chainInvoked());
            }
            assertEquals(0, zeroSample.mirroredCount());
            assertEquals(0, hitCount.get());

            StubRequestContext stub = new StubRequestContext().uri("/api/custom");
            customHeaderPlugin.execute(stub, stub.trackingChain()).join();
            assertTrue(stub.chainInvoked());
            assertTrue(customHeaderLatch.await(3, TimeUnit.SECONDS));
            assertEquals("canary-v2", customHeaders.get().getFirst("X-Shadow-Tag"));
            assertNull(customHeaders.get().getFirst("X-Rover-Mirror"));
            awaitCondition(() -> customHeaderPlugin.availablePermits() == 64, 2_000);
        } finally {
            zeroSample.close();
            customHeaderPlugin.close();
            shadowServer.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void trafficMirrorMaxInflightDropsWhenSaturatedAndReleasesPermitOnTimeout() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        AtomicInteger shadowHits = new AtomicInteger();

        ExecutorService serverPool = Executors.newCachedThreadPool();
        HttpServer stalledServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stalledServer.setExecutor(serverPool);
        stalledServer.createContext("/", exchange -> {
            shadowHits.incrementAndGet();
            try {
                releaseServer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        stalledServer.start();

        int port = stalledServer.getAddress().getPort();
        TrafficMirrorPluginFactory factory = new TrafficMirrorPluginFactory();
        TrafficMirrorPluginFactory.TrafficMirrorPlugin plugin = (TrafficMirrorPluginFactory.TrafficMirrorPlugin)
                factory.create(Map.of(
                        "host", "http://127.0.0.1:" + port,
                        "sampleRatio", 1.0d,
                        "timeoutMillis", 250,
                        "maxInflight", 2));

        try {
            long startNanos = System.nanoTime();
            for (int i = 0; i < 10; i++) {
                StubRequestContext stub = new StubRequestContext().uri("/api/burst/" + i);
                plugin.execute(stub, stub.trackingChain()).join();
                assertTrue(stub.chainInvoked());
            }
            long loopElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertTrue(loopElapsedMillis < 150, "并发打满时必须立即丢弃且不阻塞主链路，实际耗时: " + loopElapsedMillis + "ms");
            assertEquals(2, plugin.mirroredCount());
            assertEquals(8, plugin.droppedCount());
            assertEquals(0, plugin.availablePermits());

            // 超时后所有在途许可必须无条件归还
            awaitCondition(() -> plugin.availablePermits() == 2 && plugin.failedCount() == 2, 3_000);
            assertEquals(2, plugin.availablePermits());
            assertEquals(2, plugin.failedCount());
            assertTrue(shadowHits.get() <= 2);
        } finally {
            releaseServer.countDown();
            plugin.close();
            stalledServer.stop(0);
            serverPool.shutdownNow();
        }
    }

    @Test
    void trafficMirrorRejectsInvalidConfig() {
        TrafficMirrorPluginFactory factory = new TrafficMirrorPluginFactory();

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "  ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "ftp://127.0.0.1:8080")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "127.0.0.1:8080")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://:8080")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://127.0.0.1:0")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://127.0.0.1:70000")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://user@127.0.0.1:8080")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://127.0.0.1:8080/path")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("host", "http://127.0.0.1:8080?a=1")));

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "sampleRatio", -0.01)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "sampleRatio", 1.01)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "timeoutMillis", 49)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "timeoutMillis", 10_001)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "maxInflight", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "maxInflight", 1_025)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "pathPrefix", "shadow")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "pathPrefix", "/shadow?x=1")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "mirrorHeader", "  ")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "mirrorHeader", "Host")));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "mirrorHeader", Map.of())));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of(
                "host", "http://127.0.0.1:8080", "mirrorHeader", Map.of("X-Mirror", "bad\r\nval"))));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "等待异步条件达成超时 (" + timeoutMillis + "ms)");
    }
}
