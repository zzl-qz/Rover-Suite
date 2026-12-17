package com.rover.gateway.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.trace.W3cTraceContext;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link GatewayRequestContext} 与 {@link DefaultFilterChain} 的跨线程可见性、
 * 无锁 {@code traceContext()} CAS 与懒计算 {@code startMillis} 契约。
 */
class RequestContextConcurrencyVisibilityTest {

    @Test
    void crossThreadFieldsAreDeclaredVolatile() throws Exception {
        List<String> expectedVolatile = List.of(
                "route", "routeUid", "routeGeneration", "chosenUpstream",
                "routeTarget", "targetUrl", "statusCode", "upstreamHostPort",
                "rewrittenRequestUri", "traceContext", "startMillis");
        for (String name : expectedVolatile) {
            Field field = GatewayRequestContext.class.getDeclaredField(name);
            assertTrue(Modifier.isVolatile(field.getModifiers()),
                    "GatewayRequestContext." + name + " 必须声明为 volatile");
        }
        Field indexField = DefaultFilterChain.class.getDeclaredField("index");
        assertTrue(Modifier.isVolatile(indexField.getModifiers()),
                "DefaultFilterChain.index 必须声明为 volatile");
    }

    @Test
    void startMillisIsComputedLazilyAndCached() throws Exception {
        long before = System.currentTimeMillis();
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/lazy");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/lazy");

        Field startMillisField = GatewayRequestContext.class.getDeclaredField("startMillis");
        startMillisField.setAccessible(true);
        assertEquals(0L, startMillisField.getLong(ctx), "构造期间不应提前调用 currentTimeMillis");

        long first = ctx.getStartMillis();
        long after = System.currentTimeMillis();
        assertTrue(first >= before - 50 && first <= after + 50, "懒计算的 startMillis 应贴近请求开始时间");
        assertEquals(first, ctx.getStartMillis(), "二次读取应命中缓存值");
    }

    @Test
    void concurrentTraceContextInitializationReturnsSingleInstance() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/trace");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/trace");

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<W3cTraceContext>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ctx.traceContext();
                }, pool));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            W3cTraceContext first = futures.get(0).get(5, TimeUnit.SECONDS);
            assertNotNull(first);
            for (CompletableFuture<W3cTraceContext> f : futures) {
                assertSame(first, f.get(5, TimeUnit.SECONDS), "并发 CAS 初始化必须收敛为同一 W3cTraceContext 实例");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void defaultFilterChainResumesAcrossThreadsWithVisibleContextState() throws Exception {
        DefaultHttpRequest req = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/async");
        GatewayRequestContext ctx = new GatewayRequestContext(null, req, "/api/async");
        RouteConfig route = new RouteConfig();
        route.setId("route-async");
        route.setResourceUid("uid-async");
        route.setGeneration(7L);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicInteger stepCount = new AtomicInteger();
        try {
            DefaultFilterChain chain = new DefaultFilterChain(List.of(
                    new com.rover.common.spi.filter.Filter() {
                        @Override
                        public String getName() {
                            return "async-setter";
                        }

                        @Override
                        public int getOrder() {
                            return 1;
                        }

                        @Override
                        public CompletableFuture<Void> doFilter(
                                com.rover.common.spi.filter.RequestContext c,
                                com.rover.common.spi.filter.FilterChain next) {
                            stepCount.incrementAndGet();
                            return CompletableFuture.runAsync(() -> {
                                GatewayRequestContext gc = (GatewayRequestContext) c;
                                gc.setRoute(route);
                                gc.setTargetUrl("http://127.0.0.1:9999/api/async");
                            }, worker).thenCompose(ignored -> next.doFilter(c));
                        }
                    },
                    new com.rover.common.spi.filter.Filter() {
                        @Override
                        public String getName() {
                            return "verifier";
                        }

                        @Override
                        public int getOrder() {
                            return 2;
                        }

                        @Override
                        public CompletableFuture<Void> doFilter(
                                com.rover.common.spi.filter.RequestContext c,
                                com.rover.common.spi.filter.FilterChain next) {
                            stepCount.incrementAndGet();
                            GatewayRequestContext gc = (GatewayRequestContext) c;
                            assertSame(route, gc.getRoute());
                            assertEquals("uid-async", gc.getRouteUid());
                            assertEquals(7L, gc.getRouteGeneration());
                            assertEquals("http://127.0.0.1:9999/api/async", gc.getTargetUrl());
                            return next.doFilter(c);
                        }
                    }));

            chain.doFilter(ctx).get(5, TimeUnit.SECONDS);
            assertEquals(2, stepCount.get());
        } finally {
            worker.shutdownNow();
        }
    }
}
