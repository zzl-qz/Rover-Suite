package com.rover.admin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LoginRateLimiterTest {

    @Test
    void locksAfterThresholdAndExpiresAfterWindow() {
        AtomicLong nowMillis = new AtomicLong(1_700_000_000_000L);
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(nowMillis.get());
            }
        };

        LoginRateLimiter limiter = new LoginRateLimiter(3, Duration.ofSeconds(60), clock);
        String key = LoginRateLimiter.keyOf("127.0.0.1", "Admin");
        assertEquals("127.0.0.1|admin", key);
        assertFalse(limiter.isLocked(key));

        assertFalse(limiter.recordFailure(key));
        assertFalse(limiter.recordFailure(key));
        assertTrue(limiter.recordFailure(key));
        assertTrue(limiter.isLocked(key));

        // 另一账号或来源 IP 不受影响
        assertFalse(limiter.isLocked(LoginRateLimiter.keyOf("10.0.0.5", "admin")));

        // 超过时间窗后自动解锁
        nowMillis.addAndGet(61_000L);
        assertFalse(limiter.isLocked(key));

        // 成功后清空计数
        limiter.recordFailure(key);
        limiter.recordFailure(key);
        limiter.recordSuccess(key);
        assertFalse(limiter.recordFailure(key));
    }
}
