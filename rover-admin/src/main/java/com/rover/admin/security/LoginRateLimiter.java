package com.rover.admin.security;

import com.rover.common.util.Checks;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 控制台登录防爆破限流器：按「来源 IP + 账号」维护滑动时间窗内的失败次数。
 *
 * <p>采用有界容量并在写入时清理过期桶，防止攻击者用随机用户名/伪造头耗尽内存。
 */
public final class LoginRateLimiter {

    public static final int DEFAULT_MAX_FAILURES = 10;
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(5);
    private static final int MAX_BUCKETS = 4096;
    private static final int MAX_USERNAME_KEY_LENGTH = 64;

    private final int maxFailures;
    private final long windowMillis;
    private final Clock clock;
    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public LoginRateLimiter() {
        this(DEFAULT_MAX_FAILURES, DEFAULT_WINDOW, Clock.systemUTC());
    }

    LoginRateLimiter(int maxFailures, Duration window, Clock clock) {
        this.maxFailures = Checks.isPositive(maxFailures, () -> new IllegalArgumentException("maxFailures 必须为正数"));
        Objects.requireNonNull(window, "window");
        Checks.isTrue(!window.isNegative() && !window.isZero(),
                () -> new IllegalArgumentException("window 必须为正数"));
        this.windowMillis = window.toMillis();
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 构造限流键：IP + 规范化后的用户名。 */
    public static String keyOf(String remoteAddr, String username) {
        String ip = remoteAddr == null || remoteAddr.isBlank() ? "unknown" : remoteAddr.trim();
        String user = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (user.length() > MAX_USERNAME_KEY_LENGTH) {
            user = user.substring(0, MAX_USERNAME_KEY_LENGTH);
        }
        return ip + "|" + user;
    }

    /** 判断当前键是否已触发锁定。 */
    public boolean isLocked(String key) {
        Deque<Long> timestamps = buckets.get(key);
        if (timestamps == null) {
            return false;
        }
        long now = clock.millis();
        synchronized (timestamps) {
            prune(timestamps, now);
            if (timestamps.isEmpty()) {
                buckets.remove(key, timestamps);
                return false;
            }
            return timestamps.size() >= maxFailures;
        }
    }

    /** 记录一次登录失败，返回记录后是否达到锁定阈值。 */
    public boolean recordFailure(String key) {
        long now = clock.millis();
        if (buckets.size() >= MAX_BUCKETS && !buckets.containsKey(key)) {
            evictExpired(now);
        }
        Deque<Long> timestamps = buckets.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            prune(timestamps, now);
            timestamps.addLast(now);
            return timestamps.size() >= maxFailures;
        }
    }

    /** 登录成功后清空该键的失败记录。 */
    public void recordSuccess(String key) {
        buckets.remove(key);
    }

    private void prune(Deque<Long> timestamps, long now) {
        long cutoff = now - windowMillis;
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.pollFirst();
        }
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, Deque<Long>>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<Long>> entry = it.next();
            Deque<Long> deque = entry.getValue();
            synchronized (deque) {
                prune(deque, now);
                if (deque.isEmpty()) {
                    it.remove();
                }
            }
        }
        if (buckets.size() >= MAX_BUCKETS) {
            buckets.clear();
        }
    }
}
