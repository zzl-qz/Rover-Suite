package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * 内置路由级精细熔断器插件（{@code circuit-breaker}）：
 * 基于无锁原子状态机（{@code CLOSED} → {@code OPEN} → {@code HALF_OPEN}）与秒级无锁滑动时间窗，
 * 同时监控 5xx 错误率与慢调用占比；熔断开启时直接短路返回降级响应并注入 {@code X-Circuit-Breaker: OPEN}，
 * 冷却超时后自动进入半开放行探测，探测全部成功即闭合恢复、任一失败则重新打开。
 */
public final class CircuitBreakerPluginFactory implements RoutePluginFactory {

    public static final String NAME = "circuit-breaker";
    public static final int DEFAULT_PRIORITY = 170;

    public static final int DEFAULT_WINDOW_SECONDS = 10;
    public static final int DEFAULT_MIN_REQUESTS = 20;
    public static final double DEFAULT_ERROR_RATE_THRESHOLD = 0.5d;
    public static final long DEFAULT_SLOW_CALL_MS = 2_000L;
    public static final double DEFAULT_SLOW_CALL_RATE_THRESHOLD = 0.8d;
    public static final int DEFAULT_OPEN_DURATION_SECONDS = 15;
    public static final int DEFAULT_HALF_OPEN_MAX_CALLS = 3;
    public static final int DEFAULT_FALLBACK_STATUS = 503;
    public static final String DEFAULT_FALLBACK_BODY = "{\"error\":\"circuit_open\"}";
    public static final String DEFAULT_FALLBACK_CONTENT_TYPE = "application/json; charset=UTF-8";
    public static final String HEADER_CIRCUIT_BREAKER = "X-Circuit-Breaker";
    public static final String ATTR_RESPONSE_STATUS = "rover.plugin.circuit_breaker.status";

    private static final int MAX_WINDOW_SECONDS = 3_600;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final int SERVER_ERROR_MIN_STATUS = 500;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "路由级无锁原子熔断器插件（CLOSED/OPEN/HALF_OPEN），支持 5xx 错误率与慢调用率双阈值熔断降级",
            RoutePluginConstants.SOURCE_BUILTIN);

    /** 熔断器公开状态。 */
    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        return createWithClock(config, System::nanoTime);
    }

    /** 便于单测注入自定义单调时钟，确定性验证滑动窗过期与 OPEN → HALF_OPEN 状态切换。 */
    static CircuitBreakerPlugin createWithClock(Map<String, Object> config, LongSupplier nanoClock) {
        Map<String, Object> safe = config == null ? Map.of() : config;
        int windowSeconds = Checks.inRange(
                PluginConfigReader.intValue(safe, "windowSeconds", DEFAULT_WINDOW_SECONDS),
                1,
                MAX_WINDOW_SECONDS,
                () -> new IllegalArgumentException(
                        "配置项 'windowSeconds' 必须位于 1.." + MAX_WINDOW_SECONDS + " 之间"));
        int minRequests = Checks.isPositive(
                PluginConfigReader.intValue(safe, "minRequests", DEFAULT_MIN_REQUESTS),
                () -> new IllegalArgumentException("配置项 'minRequests' 必须大于 0"));
        double errorRateThreshold = validateRate(
                PluginConfigReader.doubleValue(safe, "errorRateThreshold", DEFAULT_ERROR_RATE_THRESHOLD),
                "errorRateThreshold");
        long slowCallMs = PluginConfigReader.longValue(safe, "slowCallMs", DEFAULT_SLOW_CALL_MS);
        Checks.isTrue(slowCallMs > 0L, () -> new IllegalArgumentException("配置项 'slowCallMs' 必须大于 0"));
        double slowCallRateThreshold = validateRate(
                PluginConfigReader.doubleValue(safe, "slowCallRateThreshold", DEFAULT_SLOW_CALL_RATE_THRESHOLD),
                "slowCallRateThreshold");
        int openDurationSeconds = Checks.isPositive(
                PluginConfigReader.intValue(safe, "openDurationSeconds", DEFAULT_OPEN_DURATION_SECONDS),
                () -> new IllegalArgumentException("配置项 'openDurationSeconds' 必须大于 0"));
        int halfOpenMaxCalls = Checks.isPositive(
                PluginConfigReader.intValue(safe, "halfOpenMaxCalls", DEFAULT_HALF_OPEN_MAX_CALLS),
                () -> new IllegalArgumentException("配置项 'halfOpenMaxCalls' 必须大于 0"));
        int fallbackStatus = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(safe, "fallbackStatus", DEFAULT_FALLBACK_STATUS),
                "fallbackStatus");
        String fallbackBody = PluginConfigReader.string(safe, "fallbackBody", DEFAULT_FALLBACK_BODY);
        String fallbackContentType = BuiltinPluginSupport.validateHeaderValue(
                PluginConfigReader.string(safe, "fallbackContentType", DEFAULT_FALLBACK_CONTENT_TYPE),
                "fallbackContentType");

        return new CircuitBreakerPlugin(
                windowSeconds,
                minRequests,
                errorRateThreshold,
                slowCallMs,
                slowCallRateThreshold,
                TimeUnit.SECONDS.toNanos(openDurationSeconds),
                halfOpenMaxCalls,
                fallbackStatus,
                fallbackBody,
                fallbackContentType,
                nanoClock);
    }

    private static double validateRate(double value, String key) {
        Checks.isTrue(
                Double.isFinite(value) && value > 0.0d && value <= 1.0d,
                () -> new IllegalArgumentException("配置项 '" + key + "' 必须在 (0, 1] 范围内: " + value));
        return value;
    }

    static final class CircuitBreakerPlugin implements RoutePlugin {

        private final int windowSeconds;
        private final int minRequests;
        private final double errorRateThreshold;
        private final long slowCallMs;
        private final double slowCallRateThreshold;
        private final long openDurationNanos;
        private final int halfOpenMaxCalls;
        private final int fallbackStatus;
        private final String fallbackBody;
        private final String fallbackContentType;
        private final LongSupplier nanoClock;
        private final AtomicReference<BreakerPhase> phaseRef;

        CircuitBreakerPlugin(
                int windowSeconds,
                int minRequests,
                double errorRateThreshold,
                long slowCallMs,
                double slowCallRateThreshold,
                long openDurationNanos,
                int halfOpenMaxCalls,
                int fallbackStatus,
                String fallbackBody,
                String fallbackContentType,
                LongSupplier nanoClock) {
            this.windowSeconds = windowSeconds;
            this.minRequests = minRequests;
            this.errorRateThreshold = errorRateThreshold;
            this.slowCallMs = slowCallMs;
            this.slowCallRateThreshold = slowCallRateThreshold;
            this.openDurationNanos = openDurationNanos;
            this.halfOpenMaxCalls = halfOpenMaxCalls;
            this.fallbackStatus = fallbackStatus;
            this.fallbackBody = fallbackBody;
            this.fallbackContentType = fallbackContentType;
            this.nanoClock = Checks.isNotNull(nanoClock, () -> new IllegalArgumentException("nanoClock 不能为空"));
            this.phaseRef = new AtomicReference<>(new ClosedPhase(windowSeconds));
        }

        /** 返回当前熔断器状态（无锁读取，供测试与诊断观测）。 */
        public State currentState() {
            BreakerPhase current = phaseRef.get();
            if (current instanceof OpenPhase open && isOpenExpired(open, nanoClock.getAsLong())) {
                return State.HALF_OPEN;
            }
            return current.state();
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            long startNanos = nanoClock.getAsLong();
            Admission admission = tryAdmit(startNanos);
            if (!admission.allowed) {
                context.writeResponse(
                        fallbackStatus,
                        fallbackContentType,
                        Map.of(HEADER_CIRCUIT_BREAKER, State.OPEN.name()),
                        fallbackBody);
                return CompletableFuture.completedFuture(null);
            }

            if (admission.halfOpenPhase != null) {
                context.addResponseHeaderOp(ResponseHeaderOp.set(HEADER_CIRCUIT_BREAKER, State.HALF_OPEN.name()));
            }

            CompletableFuture<Void> downstream;
            try {
                downstream = chain.doFilter(context);
            } catch (Throwable ex) {
                recordOutcome(admission, context, startNanos, ex);
                throw ex;
            }
            if (downstream == null) {
                recordOutcome(admission, context, startNanos, null);
                return CompletableFuture.completedFuture(null);
            }
            return downstream.whenComplete((ignored, err) -> recordOutcome(admission, context, startNanos, err));
        }

        private Admission tryAdmit(long nowNanos) {
            while (true) {
                BreakerPhase current = phaseRef.get();
                if (current instanceof ClosedPhase closed) {
                    return Admission.allowClosed(closed);
                }
                if (current instanceof OpenPhase open) {
                    if (!isOpenExpired(open, nowNanos)) {
                        return Admission.REJECTED;
                    }
                    HalfOpenPhase nextHalfOpen = new HalfOpenPhase();
                    if (phaseRef.compareAndSet(open, nextHalfOpen)) {
                        if (nextHalfOpen.tryAcquireProbe(halfOpenMaxCalls)) {
                            return Admission.allowHalfOpen(nextHalfOpen);
                        }
                        return Admission.REJECTED;
                    }
                    // CAS 竞争失败说明其他线程已推进状态，重新读取。
                    continue;
                }
                if (current instanceof HalfOpenPhase halfOpen) {
                    return halfOpen.tryAcquireProbe(halfOpenMaxCalls)
                            ? Admission.allowHalfOpen(halfOpen)
                            : Admission.REJECTED;
                }
            }
        }

        private void recordOutcome(
                Admission admission, RequestContext context, long startNanos, Throwable err) {
            long endNanos = nanoClock.getAsLong();
            long latencyMs = Math.max(0L, (endNanos - startNanos) / NANOS_PER_MILLI);
            boolean error = isFailure(context, err);
            boolean slow = latencyMs >= slowCallMs;

            if (admission.halfOpenPhase != null) {
                handleHalfOpenResult(admission.halfOpenPhase, error, endNanos);
                return;
            }
            if (admission.closedPhase != null) {
                handleClosedResult(admission.closedPhase, error, slow, endNanos);
            }
        }

        private void handleHalfOpenResult(HalfOpenPhase halfOpen, boolean error, long nowNanos) {
            if (error) {
                phaseRef.compareAndSet(halfOpen, new OpenPhase(nowNanos));
                return;
            }
            int okCount = halfOpen.succeeded.incrementAndGet();
            if (okCount >= halfOpenMaxCalls) {
                phaseRef.compareAndSet(halfOpen, new ClosedPhase(windowSeconds));
            }
        }

        private void handleClosedResult(ClosedPhase closed, boolean error, boolean slow, long nowNanos) {
            if (phaseRef.get() != closed) {
                return;
            }
            long currentSec = Math.floorDiv(nowNanos, NANOS_PER_SECOND);
            WindowStats stats = closed.recordAndSummarize(currentSec, error, slow);
            if (stats.total < minRequests) {
                return;
            }
            double errorRate = (double) stats.errors / stats.total;
            double slowRate = (double) stats.slowCalls / stats.total;
            if (errorRate >= errorRateThreshold || slowRate >= slowCallRateThreshold) {
                phaseRef.compareAndSet(closed, new OpenPhase(nowNanos));
            }
        }

        private boolean isOpenExpired(OpenPhase open, long nowNanos) {
            return nowNanos - open.openedAtNanos >= openDurationNanos;
        }

        private static boolean isFailure(RequestContext context, Throwable err) {
            if (err != null) {
                return true;
            }
            if (context instanceof GatewayRequestContext gw) {
                if (gw.isUpstreamConnectFail() || gw.isUpstreamTimeout()) {
                    return true;
                }
                Integer status = gw.getStatusCode();
                return status != null && status >= SERVER_ERROR_MIN_STATUS;
            }
            Object attrStatus = context.getAttribute(ATTR_RESPONSE_STATUS);
            if (attrStatus instanceof Number num) {
                return num.intValue() >= SERVER_ERROR_MIN_STATUS;
            }
            return false;
        }
    }

    private sealed interface BreakerPhase permits ClosedPhase, OpenPhase, HalfOpenPhase {
        State state();
    }

    /** 闭合态：持有独立秒级无锁环形桶，恢复闭合时整体替换，彻底避免历史错误残留。 */
    private static final class ClosedPhase implements BreakerPhase {

        private final int windowSeconds;
        private final AtomicReferenceArray<SecondBucket> buckets;

        ClosedPhase(int windowSeconds) {
            this.windowSeconds = windowSeconds;
            this.buckets = new AtomicReferenceArray<>(windowSeconds);
        }

        @Override
        public State state() {
            return State.CLOSED;
        }

        WindowStats recordAndSummarize(long currentSec, boolean error, boolean slow) {
            int slot = Math.floorMod(currentSec, windowSeconds);
            SecondBucket bucket = acquireBucket(slot, currentSec);
            bucket.total.increment();
            if (error) {
                bucket.errors.increment();
            }
            if (slow) {
                bucket.slowCalls.increment();
            }

            long minValidSec = currentSec - windowSeconds + 1L;
            long total = 0L;
            long errors = 0L;
            long slowCalls = 0L;
            for (int i = 0; i < windowSeconds; i++) {
                SecondBucket b = buckets.get(i);
                if (b != null && b.epochSecond >= minValidSec && b.epochSecond <= currentSec) {
                    total += b.total.sum();
                    errors += b.errors.sum();
                    slowCalls += b.slowCalls.sum();
                }
            }
            return new WindowStats(total, errors, slowCalls);
        }

        private SecondBucket acquireBucket(int slot, long epochSecond) {
            while (true) {
                SecondBucket existing = buckets.get(slot);
                if (existing != null && existing.epochSecond == epochSecond) {
                    return existing;
                }
                SecondBucket fresh = new SecondBucket(epochSecond);
                if (buckets.compareAndSet(slot, existing, fresh)) {
                    return fresh;
                }
            }
        }
    }

    private static final class SecondBucket {
        final long epochSecond;
        final LongAdder total = new LongAdder();
        final LongAdder errors = new LongAdder();
        final LongAdder slowCalls = new LongAdder();

        SecondBucket(long epochSecond) {
            this.epochSecond = epochSecond;
        }
    }

    private record WindowStats(long total, long errors, long slowCalls) {
    }

    private static final class OpenPhase implements BreakerPhase {
        final long openedAtNanos;

        OpenPhase(long openedAtNanos) {
            this.openedAtNanos = openedAtNanos;
        }

        @Override
        public State state() {
            return State.OPEN;
        }
    }

    private static final class HalfOpenPhase implements BreakerPhase {
        final AtomicInteger admitted = new AtomicInteger();
        final AtomicInteger succeeded = new AtomicInteger();

        @Override
        public State state() {
            return State.HALF_OPEN;
        }

        boolean tryAcquireProbe(int maxCalls) {
            while (true) {
                int current = admitted.get();
                if (current >= maxCalls) {
                    return false;
                }
                if (admitted.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }
    }

    private static final class Admission {
        static final Admission REJECTED = new Admission(false, null, null);

        final boolean allowed;
        final ClosedPhase closedPhase;
        final HalfOpenPhase halfOpenPhase;

        private Admission(boolean allowed, ClosedPhase closedPhase, HalfOpenPhase halfOpenPhase) {
            this.allowed = allowed;
            this.closedPhase = closedPhase;
            this.halfOpenPhase = halfOpenPhase;
        }

        static Admission allowClosed(ClosedPhase closed) {
            return new Admission(true, closed, null);
        }

        static Admission allowHalfOpen(HalfOpenPhase halfOpen) {
            return new Admission(true, null, halfOpen);
        }
    }
}
