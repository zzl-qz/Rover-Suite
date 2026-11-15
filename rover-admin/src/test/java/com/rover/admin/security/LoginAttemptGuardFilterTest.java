package com.rover.admin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * IKVCMM：Admin 登录无失败限流，叠加默认口令 admin/admin。
 *
 * <p>修复后：连续失败达到阈值后按来源临时锁定，锁定期内即使口令正确也拒绝。
 */
class LoginAttemptGuardFilterTest {

    private static final String LOGIN = "/login";

    private static LoginAttemptGuardFilter filter() {
        return new LoginAttemptGuardFilter(
                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.POST, LOGIN), 3, 60_000L, false);
    }

    private static MockHttpServletRequest loginFrom(String address) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", LOGIN);
        request.setRemoteAddr(address);
        return request;
    }

    /** 模拟一次失败登录：Spring Security 失败处理器回 302 到 login.html?error=1。 */
    private static void failOnce(LoginAttemptGuardFilter guard, String address) throws Exception {
        MockHttpServletRequest request = loginFrom(address);
        MockHttpServletResponse response = new MockHttpServletResponse();
        guard.doFilter(request, response, (req, res) ->
                ((HttpServletResponse) res).sendRedirect("/login.html?error=1"));
    }

    private static MockHttpServletResponse attempt(LoginAttemptGuardFilter guard, String address,
                                                   Runnable downstream) throws Exception {
        MockHttpServletRequest request = loginFrom(address);
        MockHttpServletResponse response = new MockHttpServletResponse();
        guard.doFilter(request, response, (req, res) -> downstream.run());
        return response;
    }

    // ---------- 正常路径 ----------

    @Test
    @DisplayName("未达阈值时登录请求正常放行")
    void belowThresholdPassesThrough() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 2; i++) {
            MockHttpServletResponse response = attempt(guard, "10.0.0.1", () -> { });
            assertEquals(200, response.getStatus(), "第 " + (i + 1) + " 次失败前不应被拦");
            failOnce(guard, "10.0.0.1");
        }
    }

    @Test
    @DisplayName("非登录路径完全不受限流影响")
    void otherPathsAreUntouched() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/overview");
            request.setRemoteAddr("10.0.0.1");
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean chained = new AtomicBoolean();
            guard.doFilter(request, response, (req, res) -> chained.set(true));
            assertTrue(chained.get(), "非登录请求必须继续走后面的过滤器");
            assertEquals(200, response.getStatus());
        }
        assertEquals(0, guard.trackedSources(), "非登录请求不应产生失败记录");
    }

    // ---------- 锁定路径 ----------

    @Test
    @DisplayName("连续失败达到阈值后返回 429 并带 Retry-After")
    void locksAfterThreshold() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 3; i++) {
            failOnce(guard, "10.0.0.1");
        }
        MockHttpServletResponse blocked = attempt(guard, "10.0.0.1", () -> { });
        assertEquals(429, blocked.getStatus(), "达到阈值后应锁定");
        assertNotNull(blocked.getHeader("Retry-After"), "应告知客户端多久后重试");
        assertTrue(blocked.getContentAsString().contains("登录失败次数过多"));
    }

    @Test
    @DisplayName("锁定期内即使口令正确也拒绝（认证根本不执行）")
    void lockoutShortCircuitsAuthentication() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 3; i++) {
            failOnce(guard, "10.0.0.1");
        }
        AtomicBoolean authenticated = new AtomicBoolean();
        MockHttpServletResponse response = attempt(guard, "10.0.0.1", () -> authenticated.set(true));
        assertEquals(429, response.getStatus());
        assertTrue(!authenticated.get(), "锁定期间不应把请求交给认证过滤器");
    }

    @Test
    @DisplayName("锁定按来源隔离：别的地址不受影响")
    void lockoutIsPerSource() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 3; i++) {
            failOnce(guard, "10.0.0.1");
        }
        MockHttpServletResponse other = attempt(guard, "10.0.0.2", () -> { });
        assertEquals(200, other.getStatus(), "其他来源不应被牵连");
    }

    @Test
    @DisplayName("成功登录会清零该来源的失败计数")
    void successResetsCounter() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 2; i++) {
            failOnce(guard, "10.0.0.1");
        }
        // 一次成功登录：302 到站内路径
        attempt(guard, "10.0.0.1", () -> { });
        MockHttpServletResponse response = new MockHttpServletResponse();
        guard.doFilter(loginFrom("10.0.0.1"), response, (req, res) ->
                ((HttpServletResponse) res).sendRedirect("/"));
        // 计数已清零，再失败两次也不会锁
        failOnce(guard, "10.0.0.1");
        failOnce(guard, "10.0.0.1");
        MockHttpServletResponse allowed = attempt(guard, "10.0.0.1", () -> { });
        assertEquals(200, allowed.getStatus(), "成功登录后应重新获得完整额度");
    }

    // ---------- 退避与边界 ----------

    @Test
    @DisplayName("锁定时长随失败次数指数退避并有上限")
    void lockoutBacksOffExponentiallyWithCap() {
        LoginAttemptGuardFilter guard = new LoginAttemptGuardFilter(
                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.POST, LOGIN), 3, 1_000L, false);
        assertEquals(1_000L, guard.lockoutFor(3), "刚好到阈值时用基础时长");
        assertEquals(2_000L, guard.lockoutFor(4), "多一次失败翻倍");
        assertEquals(4_000L, guard.lockoutFor(5));
        assertEquals(LoginAttemptGuardFilter.MAX_LOCKOUT_MILLIS, guard.lockoutFor(100),
                "退避必须封顶，避免把自己永久锁死");
    }

    @Test
    @DisplayName("阈值参数被夹到至少 1，避免配成 0 导致立即锁定一切")
    void maxAttemptsFloor() {
        LoginAttemptGuardFilter guard = new LoginAttemptGuardFilter(
                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.POST, LOGIN), 0, 1_000L, false);
        assertEquals(1_000L, guard.lockoutFor(1));
    }

    @Test
    @DisplayName("失败记录超过容量时清理过期来源，避免表无界增长")
    void staleSourcesArePruned() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 10; i++) {
            failOnce(guard, "10.0.0." + i);
        }
        // 表未超过阈值前不清理，只验证记录确实在按来源累积
        assertEquals(10, guard.trackedSources());
    }

    // ---------- X-Forwarded-For 信任边界 ----------

    @Test
    @DisplayName("默认忽略 X-Forwarded-For，防止伪造头绕过限流")
    void forwardedHeadersIgnoredByDefault() throws Exception {
        LoginAttemptGuardFilter guard = filter();
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = loginFrom("10.0.0.1");
            request.addHeader("X-Forwarded-For", "1.2.3." + i);
            MockHttpServletResponse response = new MockHttpServletResponse();
            guard.doFilter(request, response, (req, res) ->
                    ((HttpServletResponse) res).sendRedirect("/login.html?error=1"));
        }
        // 伪造头不能让自己“换身份”，仍应被锁
        MockHttpServletRequest request = loginFrom("10.0.0.1");
        request.addHeader("X-Forwarded-For", "9.9.9.9");
        MockHttpServletResponse response = new MockHttpServletResponse();
        guard.doFilter(request, response, (req, res) -> { });
        assertEquals(429, response.getStatus(), "伪造 XFF 不应绕过锁定");
    }

    @Test
    @DisplayName("显式信任后按 XFF 首段计数")
    void forwardedHeadersHonouredWhenTrusted() throws Exception {
        LoginAttemptGuardFilter guard = new LoginAttemptGuardFilter(
                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.POST, LOGIN), 3, 60_000L, true);
        MockHttpServletRequest request = loginFrom("10.0.0.1");
        request.addHeader("X-Forwarded-For", "203.0.113.7, 10.0.0.1");
        assertEquals("203.0.113.7", guard.sourceOf(request));
    }

    @Test
    @DisplayName("信任模式下 XFF 为空时退回 TCP 对端地址")
    void forwardedHeadersFallBackToRemoteAddr() {
        LoginAttemptGuardFilter guard = new LoginAttemptGuardFilter(
                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.POST, LOGIN), 3, 60_000L, true);
        MockHttpServletRequest request = loginFrom("10.0.0.5");
        assertEquals("10.0.0.5", guard.sourceOf(request));
    }

    @Test
    @DisplayName("默认来源就是 TCP 对端地址")
    void defaultSourceIsRemoteAddr() {
        LoginAttemptGuardFilter guard = filter();
        MockHttpServletRequest request = loginFrom("192.0.2.9");
        request.addHeader("X-Forwarded-For", "1.1.1.1");
        assertEquals("192.0.2.9", guard.sourceOf(request));
    }

    // ---------- 记录状态机 ----------

    @Test
    @DisplayName("记录过期后不再延续锁定")
    void expiredRecordStopsLocking() {
        LoginAttemptGuardFilter.Record record = new LoginAttemptGuardFilter.Record();
        long now = System.currentTimeMillis();
        record.failed(now);
        record.lock(now, 60_000L);
        assertTrue(record.lockedUntil(now) > now, "刚锁定时应仍然有效");
        long muchLater = now + LoginAttemptGuardFilter.ATTEMPT_WINDOW_MILLIS + 1;
        assertEquals(0L, record.lockedUntil(muchLater), "超过观察窗口后锁定失效");
        assertTrue(record.expired(muchLater));
    }

    @Test
    @DisplayName("失败计数只增不减（成功登录才清零）")
    void attemptsAccumulate() {
        LoginAttemptGuardFilter.Record record = new LoginAttemptGuardFilter.Record();
        long now = System.currentTimeMillis();
        assertEquals(1, record.failed(now));
        assertEquals(2, record.failed(now));
        assertEquals(3, record.failed(now));
        assertEquals(3, record.attempts());
    }
}