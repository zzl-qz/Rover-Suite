package com.rover.gateway.core.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 长连接建连准入：每 IP 并发、建连速率、可信代理取 IP、Retry-After 抖动。 */
class StreamAdmissionTest {

    private static StreamAdmission admission(int perIp, int rate, int burst, String trusted, AtomicLong clock) {
        return new StreamAdmission(perIp, rate, burst, 5, StreamAdmission.parseCidrs(trusted), clock::get);
    }

    @Test
    void perIpLimitIsIndependentPerClientAndSlotsComeBack() {
        StreamAdmission admission = admission(2, 0, 0, null, new AtomicLong());
        var a1 = admission.admit("10.0.0.1");
        var a2 = admission.admit("10.0.0.1");
        assertTrue(a1.admitted() && a2.admitted());
        assertEquals(StreamAdmission.Verdict.IP_LIMIT, admission.admit("10.0.0.1").verdict());
        assertTrue(admission.admit("10.0.0.2").admitted(), "别的客户端不受影响");

        a1.permit().release();
        a1.permit().release(); // 重复释放不能多还
        assertEquals(1, admission.countOf("10.0.0.1"));
        assertTrue(admission.admit("10.0.0.1").admitted());
        assertEquals(StreamAdmission.Verdict.IP_LIMIT, admission.admit("10.0.0.1").verdict());
        assertEquals(2, admission.rejectedIpLimit.sum(), "累计拒绝两次");
    }

    @Test
    void trackedIpsShrinkBackWhenAllSlotsAreReleased() {
        StreamAdmission admission = admission(5, 0, 0, null, new AtomicLong());
        var first = admission.admit("1.1.1.1");
        var second = admission.admit("2.2.2.2");
        assertEquals(2, admission.trackedIps());
        first.permit().release();
        second.permit().release();
        assertEquals(0, admission.trackedIps(), "归零就删，内存不随历史 IP 增长");
    }

    @Test
    void rateLimitUsesTokenBucketAndRejectedAttemptsHoldNoSlot() {
        AtomicLong clock = new AtomicLong();
        StreamAdmission admission = admission(100, 2, 2, null, clock); // 2/s，突发 2
        assertTrue(admission.admit("1.1.1.1").admitted());
        assertTrue(admission.admit("1.1.1.2").admitted());
        var rejected = admission.admit("1.1.1.3");
        assertEquals(StreamAdmission.Verdict.RATE_LIMIT, rejected.verdict());
        assertEquals(0, admission.countOf("1.1.1.3"), "被限速拒绝的请求不能占着 IP 名额");

        clock.addAndGet(600_000_000L); // 0.6s -> 1.2 个令牌
        assertTrue(admission.admit("1.1.1.3").admitted());
        assertFalse(admission.admit("1.1.1.4").admitted());
        assertEquals(2, admission.rejectedRate.sum());
    }

    @Test
    void rateZeroMeansUnlimited() {
        StreamAdmission admission = admission(100_000, 0, 0, null, new AtomicLong());
        for (int i = 0; i < 5000; i++) {
            assertTrue(admission.admit("9.9.9." + (i % 200)).admitted());
        }
    }

    @Test
    void forwardedForIsIgnoredUnlessPeerIsATrustedProxy() {
        StreamAdmission untrusted = admission(1, 0, 0, null, new AtomicLong());
        assertEquals("203.0.113.9", untrusted.resolve("203.0.113.9", "1.2.3.4"), "没配可信代理，XFF 一律不信");

        StreamAdmission admission = admission(1, 0, 0, "10.0.0.0/8, 192.168.1.5", new AtomicLong());
        assertEquals("203.0.113.9", admission.resolve("203.0.113.9", "1.2.3.4"), "对端不是代理，伪造的 XFF 无效");
        assertEquals("1.2.3.4", admission.resolve("10.1.2.3", "1.2.3.4"));
        // 客户端自己塞了个假的最左值，真实客户端是右边第一个非自己人
        assertEquals("1.2.3.4", admission.resolve("10.1.2.3", "6.6.6.6, 1.2.3.4, 10.9.9.9"));
        assertEquals("10.1.2.3", admission.resolve("10.1.2.3", "10.5.5.5, 192.168.1.5"), "全是自己人就退回直连地址");
        assertEquals("10.1.2.3", admission.resolve("10.1.2.3", "not-an-ip"), "不合法的头整条不信");
        assertEquals("10.1.2.3", admission.resolve("10.1.2.3", null));
    }

    @Test
    void ipv6AndCidrBoundaries() {
        StreamAdmission admission = admission(1, 0, 0, "fd00::/8, 172.16.0.0/12", new AtomicLong());
        assertEquals("2001:db8::1", admission.resolve("fd00::5", "2001:db8::1"));
        assertEquals("172.31.255.254", admission.resolve("172.31.255.254", "172.31.255.255, 172.16.0.1"),
                "12 位前缀内全是自己人，退回直连地址");
        assertEquals("172.32.0.1", admission.resolve("172.16.0.1", "172.32.0.1"), "超出网段就是外部客户端");
    }

    @Test
    void forwardedForUsesTheFullChainAndNormalizesIpv6() {
        StreamAdmission admission = admission(1, 0, 0, "10.0.0.0/8", new AtomicLong());
        var headers = new DefaultHttpHeaders()
                .add("X-Forwarded-For", "10.0.0.8")
                .add("X-Forwarded-For", "2001:0db8:0:0:0:0:0:1, 10.0.0.9");
        assertEquals("2001:db8::1", admission.clientIp(new InetSocketAddress("10.0.0.10", 8080), headers));
    }

    @Test
    void invalidTrustedProxyEntriesAreRejectedAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> StreamAdmission.parseCidrs("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> StreamAdmission.parseCidrs("10.0.0.0/-1"));
        assertThrows(IllegalArgumentException.class, () -> StreamAdmission.parseCidrs("example.com"));
        assertThrows(IllegalArgumentException.class, () -> StreamAdmission.parseCidrs("10.0.0.0/abc"));
        assertEquals(List.of(), StreamAdmission.parseCidrs(" , "));
    }

    @Test
    void retryAfterIsJitteredWithinOneToTwoTimesTheBase() {
        StreamAdmission admission = admission(1, 0, 0, null, new AtomicLong());
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < 500; i++) {
            long value = admission.retryAfterSeconds();
            assertTrue(value >= 5 && value <= 10, "实际 " + value);
            seen.add(value);
        }
        assertTrue(seen.size() > 1, "必须有随机性，否则被拒的客户端会同步重试");
    }

    @Test
    void retryAfterDoesNotOverflowForLargeConfiguredBase() {
        var admission = new StreamAdmission(1, 0, 0, Integer.MAX_VALUE, List.of(), new AtomicLong()::get);
        long value = admission.retryAfterSeconds();
        assertTrue(value >= Integer.MAX_VALUE && value <= 2L * Integer.MAX_VALUE);
    }
}
