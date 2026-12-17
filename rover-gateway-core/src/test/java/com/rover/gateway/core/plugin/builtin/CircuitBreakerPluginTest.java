package com.rover.gateway.core.plugin.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.CircuitBreakerPluginFactory.CircuitBreakerPlugin;
import com.rover.gateway.core.plugin.builtin.CircuitBreakerPluginFactory.State;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link CircuitBreakerPluginFactory} 单元测试：
 * 验证配置校验、5xx 错误率与慢调用率双触发、OPEN 短路降级响应头与正文、
 * HALF_OPEN 探测限额、探测失败重开、探测成功闭合清窗及并发无锁原子性。
 */
class CircuitBreakerPluginTest {

    private final CircuitBreakerPluginFactory factory = new CircuitBreakerPluginFactory();

    @Test
    void validatesFactoryMetadataAndConfigRanges() {
        assertEquals("circuit-breaker", factory.name());
        assertEquals(170, factory.defaultPriority());

        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("windowSeconds", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("minRequests", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("errorRateThreshold", 0.0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("errorRateThreshold", 1.5)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("slowCallMs", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("slowCallRateThreshold", 0.0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("openDurationSeconds", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("halfOpenMaxCalls", 0)));
        assertThrows(IllegalArgumentException.class, () -> factory.create(Map.of("fallbackStatus", 99)));
    }

    @Test
    void transitionsClosedToOpenToHalfOpenAndRecoversOrReopens() {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        CircuitBreakerPlugin breaker = CircuitBreakerPluginFactory.createWithClock(
                Map.of(
                        "windowSeconds", 10,
                        "minRequests", 4,
                        "errorRateThreshold", 0.5,
                        "slowCallMs", 500,
                        "slowCallRateThreshold", 0.8,
                        "openDurationSeconds", 15,
                        "halfOpenMaxCalls", 2,
                        "fallbackStatus", 503,
                        "fallbackBody", "{\"error\":\"circuit_open\"}"),
                clock::get);

        assertEquals(State.CLOSED, breaker.currentState());

        // 3 次 500 低于 minRequests=4，仍保持 CLOSED
        for (int i = 0; i < 3; i++) {
            CallOutcome out = invoke(breaker, 500, 10, clock);
            assertTrue(out.forwarded);
        }
        assertEquals(State.CLOSED, breaker.currentState());

        // 第 4 次 200 -> 总 4 次中 3 次 500 (75% >= 50%) -> 触发 OPEN
        assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        assertEquals(State.OPEN, breaker.currentState());

        // OPEN 期间直接短路返回 503 + X-Circuit-Breaker: OPEN，不触发上游
        CallOutcome shortCircuited = invoke(breaker, 200, 10, clock);
        assertFalse(shortCircuited.forwarded);
        assertEquals(503, shortCircuited.fallbackStatus);
        assertEquals("OPEN", shortCircuited.breakerHeader);
        assertEquals("{\"error\":\"circuit_open\"}", shortCircuited.fallbackBody);

        // 推进 14 秒仍处于 OPEN
        clock.addAndGet(TimeUnit.SECONDS.toNanos(14));
        assertEquals(State.OPEN, breaker.currentState());
        assertFalse(invoke(breaker, 200, 10, clock).forwarded);

        // 推进至 15 秒进入 HALF_OPEN：第 1 次探测失败 -> 立即重新打开 OPEN
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertEquals(State.HALF_OPEN, breaker.currentState());
        CallOutcome failedProbe = invoke(breaker, 502, 10, clock);
        assertTrue(failedProbe.forwarded);
        assertEquals(State.OPEN, breaker.currentState());
        assertFalse(invoke(breaker, 200, 10, clock).forwarded);

        // 再等 15 秒进入 HALF_OPEN：连续 2 次探测成功 -> 闭合恢复 CLOSED
        clock.addAndGet(TimeUnit.SECONDS.toNanos(15));
        assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        assertEquals(State.HALF_OPEN, breaker.currentState());
        assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        assertEquals(State.CLOSED, breaker.currentState());

        // 闭合后窗口已清空，单次 500 不会立即复开
        assertTrue(invoke(breaker, 500, 10, clock).forwarded);
        assertEquals(State.CLOSED, breaker.currentState());
    }

    @Test
    void tripsOnSlowCallRateAndRespectsSlidingWindowExpiry() {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(200));
        CircuitBreakerPlugin breaker = CircuitBreakerPluginFactory.createWithClock(
                Map.of(
                        "windowSeconds", 5,
                        "minRequests", 5,
                        "errorRateThreshold", 0.9,
                        "slowCallMs", 200,
                        "slowCallRateThreshold", 0.6),
                clock::get);

        // 3 次慢调用后滑出 5 秒窗口，不应累计触发熔断
        for (int i = 0; i < 3; i++) {
            assertTrue(invoke(breaker, 200, 300, clock).forwarded);
        }
        clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
        for (int i = 0; i < 4; i++) {
            assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        }
        assertEquals(State.CLOSED, breaker.currentState());

        // 窗口内再发 3 次慢调用 (3/5 = 60% >= 60%) 触发慢调用熔断
        clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
        assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        assertTrue(invoke(breaker, 200, 10, clock).forwarded);
        assertTrue(invoke(breaker, 200, 250, clock).forwarded);
        assertTrue(invoke(breaker, 200, 250, clock).forwarded);
        assertTrue(invoke(breaker, 200, 250, clock).forwarded);
        assertEquals(State.OPEN, breaker.currentState());
    }

    @Test
    void halfOpenLimitsConcurrentProbesStrictlyToHalfOpenMaxCalls() throws Exception {
        AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(500));
        CircuitBreakerPlugin breaker = CircuitBreakerPluginFactory.createWithClock(
                Map.of(
                        "windowSeconds", 10,
                        "minRequests", 2,
                        "errorRateThreshold", 0.5,
                        "openDurationSeconds", 5,
                        "halfOpenMaxCalls", 3),
                clock::get);

        invoke(breaker, 500, 5, clock);
        invoke(breaker, 500, 5, clock);
        assertEquals(State.OPEN, breaker.currentState());

        clock.addAndGet(TimeUnit.SECONDS.toNanos(6));

        int totalThreads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(totalThreads);
        AtomicInteger admitted = new AtomicInteger();
        List<CompletableFuture<Void>> pendingProbes = new ArrayList<>();

        try {
            for (int i = 0; i < totalThreads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
                        DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                                HttpVersion.HTTP_1_1, HttpMethod.GET, "/probe");
                        GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), req, "/probe");
                        CompletableFuture<Void> hold = new CompletableFuture<>();
                        breaker.execute(gw, c -> {
                            admitted.incrementAndGet();
                            gw.setStatusCode(200);
                            synchronized (pendingProbes) {
                                pendingProbes.add(hold);
                            }
                            return hold;
                        });
                        req.release();
                        ch.finishAndReleaseAll();
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(3, admitted.get(), "HALF_OPEN 并发放行探测数必须严格等于 halfOpenMaxCalls=3");

            synchronized (pendingProbes) {
                for (CompletableFuture<Void> f : pendingProbes) {
                    f.complete(null);
                }
            }
            assertEquals(State.CLOSED, breaker.currentState());
        } finally {
            pool.shutdownNow();
        }
    }

    private record CallOutcome(boolean forwarded, int fallbackStatus, String breakerHeader, String fallbackBody) {
    }

    private static CallOutcome invoke(
            CircuitBreakerPlugin breaker, int upstreamStatus, long latencyMs, AtomicLong clock) {
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/orders");
            GatewayRequestContext gw = new GatewayRequestContext(ch.pipeline().lastContext(), req, "/api/orders");
            AtomicBoolean forwarded = new AtomicBoolean();
            breaker.execute(gw, c -> {
                forwarded.set(true);
                clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(latencyMs));
                gw.setStatusCode(upstreamStatus);
                return CompletableFuture.completedFuture(null);
            }).join();
            ch.runPendingTasks();
            req.release();
            if (forwarded.get()) {
                return new CallOutcome(true, upstreamStatus, null, "");
            }
            FullHttpResponse resp = ch.readOutbound();
            assertNotNull(resp);
            try {
                return new CallOutcome(
                        false,
                        resp.status().code(),
                        resp.headers().get(CircuitBreakerPluginFactory.HEADER_CIRCUIT_BREAKER),
                        resp.content().toString(StandardCharsets.UTF_8));
            } finally {
                resp.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
