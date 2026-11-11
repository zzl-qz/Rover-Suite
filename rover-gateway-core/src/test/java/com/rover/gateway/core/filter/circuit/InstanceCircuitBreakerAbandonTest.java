package com.rover.gateway.core.filter.circuit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.model.ServiceInstance;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 半开探测被网关自己的准入拒绝时，探测名额必须还回去。 */
class InstanceCircuitBreakerAbandonTest {

    private static ServiceInstance instance() {
        ServiceInstance instance = new ServiceInstance();
        instance.setHost("10.0.0.1");
        instance.setPort(8080);
        return instance;
    }

    @Test
    void abandonedProbeReturnsTheSlotInsteadOfStickingInHalfOpen() {
        CircuitBreakerSettings settings = new CircuitBreakerSettings();
        settings.setEnabled(true);
        settings.setFailureThreshold(1);
        settings.setOpenSeconds(1);
        settings.setRecovery(CircuitBreakerSettings.HALF);
        AtomicLong clock = new AtomicLong(1_000);
        InstanceCircuitBreaker breaker = new InstanceCircuitBreaker(settings, clock::get);
        ServiceInstance instance = instance();

        breaker.onResult(instance, false);
        assertEquals(1, breaker.openCount());
        assertTrue(breaker.filterAvailable(List.of(instance)).isEmpty(), "打开期间不放行");

        clock.addAndGet(1_500);
        assertEquals(1, breaker.filterAvailable(List.of(instance)).size(), "到期放行一个探测");
        assertTrue(breaker.filterAvailable(List.of(instance)).isEmpty(), "探测在途时不放第二个");

        breaker.onAbandoned(instance); // 探测被限流拒了，没碰到上游
        assertEquals(1, breaker.filterAvailable(List.of(instance)).size(), "名额归还后，下一个请求可以接着探测");
        assertEquals(1, breaker.openCount(), "没有健康证据，不能擅自闭合");

        breaker.onResult(instance, true);
        assertEquals(0, breaker.openCount());
    }

    @Test
    void abandonOnHealthyOrUnknownInstanceIsHarmless() {
        InstanceCircuitBreaker breaker = new InstanceCircuitBreaker(new CircuitBreakerSettings());
        breaker.onAbandoned(instance());
        breaker.onAbandoned(null);
        assertEquals(0, breaker.openCount());
    }
}
