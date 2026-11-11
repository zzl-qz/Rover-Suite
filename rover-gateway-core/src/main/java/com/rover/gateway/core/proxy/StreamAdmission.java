package com.rover.gateway.core.proxy;

import com.rover.gateway.core.config.GatewayDefaults;
import com.rover.gateway.core.config.GatewaySystemProperties;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.NetUtil;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * SSE / WebSocket 建连准入：每客户端 IP 的并发上限（Nginx limit_conn $binary_remote_addr）
 * 和全局建连速率（令牌桶，防重连风暴）。
 *
 * 这两道闸门和 maxSseConnections / maxWebSocketConnections 是互补的：全局总量只能防「资源被占满」，
 * 挡不住一个异常客户端（或重连死循环）独占全部名额，也挡不住同一秒几千个握手打到后端。
 *
 * 拒绝时统一给出带随机抖动的 Retry-After，被拒的客户端会错开重试，不会再同步撞上来。
 */
final class StreamAdmission {

    enum Verdict { ADMITTED, IP_LIMIT, RATE_LIMIT }

    /** 准入结果；通过时带 {@link Permit}，调用方必须在连接结束时释放。 */
    record Decision(Verdict verdict, Permit permit) {
        boolean admitted() {
            return verdict == Verdict.ADMITTED;
        }
    }

    /** 一个客户端 IP 的并发名额；重复释放无副作用。 */
    final class Permit {
        private final String ip;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(String ip) {
            this.ip = ip;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                perIp.computeIfPresent(ip, (key, count) -> count <= 1 ? null : count - 1);
            }
        }
    }

    private final int maxPerIp;
    private final double ratePerSecond;
    private final double burst;
    private final int retryAfterBaseSeconds;
    private final List<Cidr> trustedProxies;
    private final LongSupplier nanoClock;
    /** IP -> 当前并发数，归零就删，内存随活跃 IP 而不是历史 IP 增长。 */
    private final ConcurrentHashMap<String, Integer> perIp = new ConcurrentHashMap<>();

    private double tokens;
    private long lastRefillNanos;

    final LongAdder rejectedIpLimit = new LongAdder();
    final LongAdder rejectedRate = new LongAdder();

    /** 按系统属性构造（生产路径）。 */
    StreamAdmission() {
        this(
                GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.MAX_STREAMS_PER_IP, GatewayDefaults.MAX_STREAMS_PER_IP),
                Integer.getInteger(GatewaySystemProperties.STREAM_CONNECT_RATE_PER_SECOND, 0),
                Integer.getInteger(GatewaySystemProperties.STREAM_CONNECT_BURST, 0),
                GatewayDefaults.intPropertyOrDefault(
                        GatewaySystemProperties.STREAM_RETRY_AFTER_SECONDS, GatewayDefaults.STREAM_RETRY_AFTER_SECONDS),
                parseCidrs(System.getProperty(GatewaySystemProperties.TRUSTED_PROXIES)),
                System::nanoTime);
    }

    StreamAdmission(int maxPerIp, int ratePerSecond, int burst, int retryAfterBaseSeconds,
                    List<Cidr> trustedProxies, LongSupplier nanoClock) {
        this.maxPerIp = maxPerIp;
        this.ratePerSecond = Math.max(0, ratePerSecond);
        // 不配 burst 时给 2 倍速率的突发余量，正常的小抖动不会被误杀
        this.burst = burst > 0 ? burst : Math.max(1, this.ratePerSecond * 2);
        this.retryAfterBaseSeconds = Math.max(1, retryAfterBaseSeconds);
        this.trustedProxies = trustedProxies == null ? List.of() : trustedProxies;
        this.nanoClock = nanoClock;
        this.tokens = this.burst;
        this.lastRefillNanos = nanoClock.getAsLong();
    }

    /**
     * 尝试准入。先占 IP 名额，再扣令牌：令牌不够时把名额还回去，被拒的请求不占任何资源。
     */
    Decision admit(String ip) {
        String key = ip == null || ip.isBlank() ? "unknown" : ip;
        boolean[] granted = new boolean[1];
        perIp.compute(key, (k, count) -> {
            int current = count == null ? 0 : count;
            if (current >= maxPerIp) {
                return count;
            }
            granted[0] = true;
            return current + 1;
        });
        if (!granted[0]) {
            rejectedIpLimit.increment();
            return new Decision(Verdict.IP_LIMIT, null);
        }
        Permit permit = new Permit(key);
        if (!tryTakeToken()) {
            permit.release();
            rejectedRate.increment();
            return new Decision(Verdict.RATE_LIMIT, null);
        }
        return new Decision(Verdict.ADMITTED, permit);
    }

    private synchronized boolean tryTakeToken() {
        if (ratePerSecond <= 0) {
            return true;
        }
        long now = nanoClock.getAsLong();
        double elapsedSeconds = Math.max(0, now - lastRefillNanos) / 1_000_000_000.0;
        lastRefillNanos = now;
        tokens = Math.min(burst, tokens + elapsedSeconds * ratePerSecond);
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }

    /** 带随机抖动的重试间隔：[base, 2×base] 秒。 */
    long retryAfterSeconds() {
        return ThreadLocalRandom.current().nextLong(retryAfterBaseSeconds, 2L * retryAfterBaseSeconds + 1);
    }

    /** 当前有并发名额的客户端 IP 数。 */
    int trackedIps() {
        return perIp.size();
    }

    int countOf(String ip) {
        return perIp.getOrDefault(ip, 0);
    }

    /** 以请求为准解析客户端 IP：只有直连对端是可信代理时才采信 X-Forwarded-For。 */
    String clientIp(SocketAddress remote, HttpHeaders headers) {
        String peer = literalOf(remote);
        return resolve(peer, headers == null ? null : String.join(",", headers.getAll("X-Forwarded-For")));
    }

    /**
     * @param peer 直连对端 IP
     * @param forwardedFor X-Forwarded-For 原值（可为 null）
     */
    String resolve(String peer, String forwardedFor) {
        if (peer == null || trustedProxies.isEmpty() || !isTrusted(peer)
                || forwardedFor == null || forwardedFor.isBlank()) {
            return peer;
        }
        // 从右往左跳过自己人（代理链），第一个不可信的就是真实客户端；
        // 最左边的值客户端可以随便写，所以不能直接取。
        String[] parts = forwardedFor.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty()) {
                continue;
            }
            byte[] address = NetUtil.createByteArrayFromIpAddressString(candidate);
            if (address == null) {
                return peer; // 不是合法 IP 字面量，整条头不可信
            }
            if (!isTrusted(address)) {
                return NetUtil.bytesToIpAddress(address);
            }
        }
        return peer;
    }

    private boolean isTrusted(String ip) {
        byte[] address = NetUtil.createByteArrayFromIpAddressString(ip);
        return address != null && isTrusted(address);
    }

    private boolean isTrusted(byte[] address) {
        for (Cidr cidr : trustedProxies) {
            if (cidr.contains(address)) {
                return true;
            }
        }
        return false;
    }

    private static String literalOf(SocketAddress remote) {
        if (remote instanceof InetSocketAddress inet) {
            InetAddress address = inet.getAddress();
            return address == null ? inet.getHostString() : NetUtil.toAddressString(address);
        }
        return remote == null ? null : remote.toString();
    }

    // ------------------------------------------------------------------ CIDR

    /** 解析逗号分隔的 IP / CIDR 列表；格式错误抛 IllegalArgumentException，供启动校验使用。 */
    static List<Cidr> parseCidrs(String raw) {
        List<Cidr> result = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (!value.isEmpty()) {
                result.add(Cidr.parse(value));
            }
        }
        return result;
    }

    /** 一个 IP 或网段。 */
    record Cidr(byte[] network, int prefixBits) {

        static Cidr parse(String text) {
            String address = text;
            int prefix = -1;
            int slash = text.indexOf('/');
            if (slash >= 0) {
                address = text.substring(0, slash).trim();
                try {
                    prefix = Integer.parseInt(text.substring(slash + 1).trim());
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("可信代理网段前缀无效: " + text);
                }
            }
            byte[] bytes = NetUtil.createByteArrayFromIpAddressString(address);
            if (bytes == null) {
                throw new IllegalArgumentException("可信代理不是合法的 IP 或网段: " + text);
            }
            int max = bytes.length * 8;
            if (slash < 0) {
                prefix = max;
            }
            if (prefix < 0 || prefix > max) {
                throw new IllegalArgumentException("可信代理网段前缀超出范围: " + text);
            }
            return new Cidr(bytes, prefix);
        }

        boolean contains(byte[] candidate) {
            if (candidate.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            int remainder = prefixBits % 8;
            if (remainder == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainder);
            return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
