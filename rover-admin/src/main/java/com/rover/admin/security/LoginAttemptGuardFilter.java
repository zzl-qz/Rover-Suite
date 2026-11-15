package com.rover.admin.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 登录失败限流：按来源统计连续失败次数，超过阈值后临时锁定。
 *
 * <p>此前登录接口没有任何失败计数，配合默认口令就是一条无限速爆破路径。
 * 这里实现文档早已描述、但代码里缺失的那道防线：
 *
 * <ul>
 *   <li>只统计 <em>登录换 token</em> 这一步的失败，不把已登录用户的正常请求算进去；</li>
 *   <li>来源默认取 {@code request.getRemoteAddr()}，避免被伪造的 X-Forwarded-For 绕过；
 *       只有在配置里显式开启 {@code trustForwardedHeaders} 时才使用 XFF 首段；</li>
 *   <li>达到阈值后按指数退避锁定，最长锁定时间有上限，避免把自己永久锁死；</li>
 *   <li>成功登录清零，锁定期内即使口令正确也拒绝。</li>
 * </ul>
 */
public class LoginAttemptGuardFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(LoginAttemptGuardFilter.class);

    /** 连续失败多少次后开始锁定。 */
    static final int DEFAULT_MAX_ATTEMPTS = 5;
    /** 首次锁定时长；之后每次再失败翻倍。 */
    static final long DEFAULT_BASE_LOCKOUT_MILLIS = 30_000L;
    /** 锁定时间上限：避免退避无限增长把合法管理员长期锁在门外。 */
    static final long MAX_LOCKOUT_MILLIS = 15 * 60_000L;
    /** 失败记录在多长时间内没有新失败就视为已过期。 */
    static final long ATTEMPT_WINDOW_MILLIS = 15 * 60_000L;

    private final RequestMatcher loginRequest;
    private final int maxAttempts;
    private final long baseLockoutMillis;
    private final boolean trustForwardedHeaders;
    private final Map<String, Record> failures = new ConcurrentHashMap<>();

    public LoginAttemptGuardFilter(RequestMatcher loginRequest) {
        this(loginRequest, DEFAULT_MAX_ATTEMPTS, DEFAULT_BASE_LOCKOUT_MILLIS, false);
    }

    public LoginAttemptGuardFilter(RequestMatcher loginRequest, int maxAttempts,
                                   long baseLockoutMillis, boolean trustForwardedHeaders) {
        this.loginRequest = loginRequest;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.baseLockoutMillis = Math.max(1L, baseLockoutMillis);
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!loginRequest.matches(request)) {
            chain.doFilter(request, response);
            return;
        }
        String source = sourceOf(request);
        long now = System.currentTimeMillis();
        Record record = failures.get(source);

        if (record != null && record.lockedUntil(now) > now) {
            long remainingSeconds = Math.max(1, (record.lockedUntil(now) - now) / 1000);
            log.warn("登录已被临时锁定：来源={}，剩余约 {} 秒", source, remainingSeconds);
            response.setStatus(429);
            response.setHeader("Retry-After", Long.toString(remainingSeconds));
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":429,\"message\":\"登录失败次数过多，请稍后再试\"}");
            return;
        }

        // 交给 Spring Security 完成认证；用响应状态判断这一步是否失败。
        chain.doFilter(request, response);
        if (isLoginFailure(request, response)) {
            recordFailure(source, now);
        } else if (isLoginSuccess(request, response)) {
            failures.remove(source);
        }
    }

    /** 登录处理器失败时重定向到登录页并带 error=1。 */
    private static boolean isLoginFailure(HttpServletRequest request, HttpServletResponse response) {
        String target = response.getHeader("Location");
        return target != null && target.contains("error=1");
    }

    private static boolean isLoginSuccess(HttpServletRequest request, HttpServletResponse response) {
        return response.getStatus() == 302
                && response.getHeader("Location") != null
                && !response.getHeader("Location").contains("error=1");
    }

    private void recordFailure(String source, long now) {
        Record record = failures.computeIfAbsent(source, ignored -> new Record());
        int attempts = record.failed(now);
        if (attempts >= maxAttempts) {
            long lockout = lockoutFor(attempts);
            record.lock(now, lockout);
            log.warn("登录失败达到阈值：来源={}，连续失败 {} 次，锁定 {} 毫秒", source, attempts, lockout);
        }
        // 顺手清理过期记录，避免表随来源数无界增长。
        if (failures.size() > 4096) {
            failures.entrySet().removeIf(entry -> entry.getValue().expired(now));
        }
    }

    /** 第 n 次超限后的锁定时长：base、2×base、4×…，封顶到 MAX_LOCKOUT_MILLIS。 */
    long lockoutFor(int attempts) {
        int over = Math.max(0, attempts - maxAttempts);
        long lockout = baseLockoutMillis;
        for (int i = 0; i < over && lockout < MAX_LOCKOUT_MILLIS; i++) {
            lockout *= 2;
        }
        return Math.min(lockout, MAX_LOCKOUT_MILLIS);
    }

    /** 失败计数来源：默认只用 TCP 对端地址，不信任何客户端可写的头。 */
    String sourceOf(HttpServletRequest request) {
        if (trustForwardedHeaders) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                int comma = forwarded.indexOf(',');
                String first = comma >= 0 ? forwarded.substring(0, comma) : forwarded;
                if (!first.isBlank()) {
                    return first.trim();
                }
            }
        }
        return request.getRemoteAddr();
    }

    /** 当前被锁定的来源数量，供测试与诊断使用。 */
    int trackedSources() {
        return failures.size();
    }

    /** 单个来源的失败状态。 */
    static final class Record {

        private final AtomicInteger attempts = new AtomicInteger();
        private volatile long lastFailureAt;
        private volatile long lockedUntil;

        int failed(long now) {
            lastFailureAt = now;
            return attempts.incrementAndGet();
        }

        void lock(long now, long lockoutMillis) {
            lockedUntil = now + lockoutMillis;
        }

        long lockedUntil(long now) {
            // 超过观察窗口的旧失败不再延续锁定，避免长期锁死。
            return now - lastFailureAt > ATTEMPT_WINDOW_MILLIS ? 0L : lockedUntil;
        }

        boolean expired(long now) {
            return now - lastFailureAt > ATTEMPT_WINDOW_MILLIS;
        }

        int attempts() {
            return attempts.get();
        }
    }
}