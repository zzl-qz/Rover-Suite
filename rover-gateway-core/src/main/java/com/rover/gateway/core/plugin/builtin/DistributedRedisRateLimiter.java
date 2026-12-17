package com.rover.gateway.core.plugin.builtin;

import com.rover.common.util.Checks;
import com.rover.gateway.core.redis.AsyncRedisClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;

/**
 * 基于 Redis 原子 Lua 脚本的分布式集群限流器：
 * <ul>
 *   <li>支持令牌桶（{@link Mode#TOKEN_BUCKET}）与加权滑动窗口（{@link Mode#SLIDING_WINDOW}）；</li>
 *   <li>全部在 Redis 服务端通过 {@code TIME} 计算时间推进与 {@code PEXPIRE}，彻底规避多网关节点时钟漂移；</li>
 *   <li>通过 {@link AsyncRedisClient#evalShaOrLoad} 自动走 {@code EVALSHA} 并在 {@code NOSCRIPT} 时无缝重载；</li>
 *   <li>当 Redis 不可达、超时或返回异常时，按配置自动无感降级到本地无锁 {@link RouteRateLimiter}（或 fail-open / fail-closed），
 *       Redis 恢复后自动切回集群限流，绝不抛出未受控异常导致 500。</li>
 * </ul>
 */
@Slf4j
public final class DistributedRedisRateLimiter implements AutoCloseable {

    /** 分布式限流算法模式。 */
    public enum Mode {
        TOKEN_BUCKET,
        SLIDING_WINDOW
    }

    /**
     * 原子令牌桶 Lua 脚本（基于 Redis 服务端 {@code TIME}）。
     * KEYS[1]: 限流键；ARGV[1]: permitsPerSecond；ARGV[2]: burst；ARGV[3]: requested。
     * 返回：{allowed(0/1), remaining, retryAfterMillis}。
     */
    public static final String TOKEN_BUCKET_LUA = ""
            + "local time = redis.call('TIME')\n"
            + "local now_ms = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)\n"
            + "local rate = tonumber(ARGV[1])\n"
            + "local capacity = tonumber(ARGV[2])\n"
            + "local requested = tonumber(ARGV[3])\n"
            + "local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')\n"
            + "local tokens = tonumber(data[1])\n"
            + "local last_ms = tonumber(data[2])\n"
            + "if tokens == nil or last_ms == nil then\n"
            + "  tokens = capacity\n"
            + "  last_ms = now_ms\n"
            + "end\n"
            + "local delta_ms = math.max(0, now_ms - last_ms)\n"
            + "local filled = math.min(capacity, tokens + (delta_ms * rate / 1000.0))\n"
            + "local allowed = 0\n"
            + "local new_tokens = filled\n"
            + "local retry_after_ms = 0\n"
            + "if filled >= requested then\n"
            + "  allowed = 1\n"
            + "  new_tokens = filled - requested\n"
            + "else\n"
            + "  allowed = 0\n"
            + "  retry_after_ms = math.ceil(((requested - filled) / rate) * 1000.0)\n"
            + "end\n"
            + "local ttl_ms = math.max(1000, math.ceil((capacity / rate) * 1000.0 * 2))\n"
            + "redis.call('HMSET', KEYS[1], 'tokens', tostring(new_tokens), 'ts', tostring(now_ms))\n"
            + "redis.call('PEXPIRE', KEYS[1], ttl_ms)\n"
            + "return {allowed, math.floor(new_tokens), retry_after_ms}";

    /**
     * 原子加权双槽滑动窗口 Lua 脚本（基于 Redis 服务端 {@code TIME}）。
     * KEYS[1]: 限流键；ARGV[1]: limit；ARGV[2]: windowMillis；ARGV[3]: requested。
     * 返回：{allowed(0/1), remaining, retryAfterMillis}。
     */
    public static final String SLIDING_WINDOW_LUA = ""
            + "local time = redis.call('TIME')\n"
            + "local now_ms = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)\n"
            + "local limit = tonumber(ARGV[1])\n"
            + "local window_ms = tonumber(ARGV[2])\n"
            + "local requested = tonumber(ARGV[3])\n"
            + "local cur_win = math.floor(now_ms / window_ms)\n"
            + "local offset_ms = now_ms - (cur_win * window_ms)\n"
            + "local prev_weight = (window_ms - offset_ms) / window_ms\n"
            + "local data = redis.call('HMGET', KEYS[1], 'win', 'cur', 'prev')\n"
            + "local saved_win = tonumber(data[1])\n"
            + "local cur_count = tonumber(data[2]) or 0\n"
            + "local prev_count = tonumber(data[3]) or 0\n"
            + "if saved_win == nil then\n"
            + "  cur_count = 0\n"
            + "  prev_count = 0\n"
            + "elseif saved_win == cur_win - 1 then\n"
            + "  prev_count = cur_count\n"
            + "  cur_count = 0\n"
            + "elseif saved_win ~= cur_win then\n"
            + "  prev_count = 0\n"
            + "  cur_count = 0\n"
            + "end\n"
            + "local weighted = prev_count * prev_weight + cur_count\n"
            + "local allowed = 0\n"
            + "local remaining = 0\n"
            + "local retry_after_ms = 0\n"
            + "if weighted + requested <= limit then\n"
            + "  allowed = 1\n"
            + "  cur_count = cur_count + requested\n"
            + "  remaining = math.max(0, math.floor(limit - (prev_count * prev_weight + cur_count)))\n"
            + "else\n"
            + "  allowed = 0\n"
            + "  remaining = 0\n"
            + "  retry_after_ms = math.max(1, window_ms - offset_ms)\n"
            + "end\n"
            + "local ttl_ms = math.max(1000, window_ms * 2)\n"
            + "redis.call('HMSET', KEYS[1], 'win', tostring(cur_win), 'cur', tostring(cur_count),"
            + " 'prev', tostring(prev_count))\n"
            + "redis.call('PEXPIRE', KEYS[1], ttl_ms)\n"
            + "return {allowed, remaining, retry_after_ms}";

    public static final String TOKEN_BUCKET_SHA1 = AsyncRedisClient.sha1Hex(TOKEN_BUCKET_LUA);
    public static final String SLIDING_WINDOW_SHA1 = AsyncRedisClient.sha1Hex(SLIDING_WINDOW_LUA);

    private static final String REQUESTED_ONE = "1";
    private static final int EXPECTED_RESULT_SIZE = 3;
    private static final long WARN_LOG_INTERVAL_NANOS = 5_000_000_000L;

    /** 单次限流裁决结果。 */
    public record Decision(boolean allowed, long remaining, long retryAfterMillis, boolean degraded) {
    }

    private final AsyncRedisClient redisClient;
    private final boolean ownsClient;
    private final Mode mode;
    private final String script;
    private final String scriptSha1;
    private final List<String> scriptArgs;
    private final String keyPrefix;
    private final RouteRateLimiter localFallback;
    private final boolean fallbackToLocal;
    private final boolean failOpen;

    private final AtomicLong redisSuccessCount = new AtomicLong();
    private final AtomicLong fallbackCount = new AtomicLong();
    private final AtomicLong lastWarnNanos = new AtomicLong();

    private DistributedRedisRateLimiter(
            AsyncRedisClient redisClient,
            boolean ownsClient,
            Mode mode,
            String script,
            String scriptSha1,
            List<String> scriptArgs,
            String keyPrefix,
            RouteRateLimiter localFallback,
            boolean fallbackToLocal,
            boolean failOpen) {
        this.redisClient = Checks.isNotNull(redisClient, () -> new IllegalArgumentException("redisClient 不能为空"));
        this.ownsClient = ownsClient;
        this.mode = mode;
        this.script = script;
        this.scriptSha1 = scriptSha1;
        this.scriptArgs = scriptArgs;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        this.localFallback = localFallback;
        this.fallbackToLocal = fallbackToLocal;
        this.failOpen = failOpen;
    }

    /** 构造分布式令牌桶限流器。 */
    public static DistributedRedisRateLimiter tokenBucket(
            AsyncRedisClient redisClient,
            boolean ownsClient,
            double permitsPerSecond,
            int burst,
            String keyPrefix,
            RouteRateLimiter localFallback,
            boolean fallbackToLocal,
            boolean failOpen) {
        Checks.isTrue(permitsPerSecond > 0.0d, () -> new IllegalArgumentException("permitsPerSecond 必须大于 0"));
        Checks.isPositive(burst, () -> new IllegalArgumentException("burst 必须大于 0"));
        List<String> args = List.of(
                Double.toString(permitsPerSecond),
                Integer.toString(burst),
                REQUESTED_ONE);
        return new DistributedRedisRateLimiter(
                redisClient,
                ownsClient,
                Mode.TOKEN_BUCKET,
                TOKEN_BUCKET_LUA,
                TOKEN_BUCKET_SHA1,
                args,
                keyPrefix,
                localFallback,
                fallbackToLocal,
                failOpen);
    }

    /** 构造分布式滑动窗口限流器。 */
    public static DistributedRedisRateLimiter slidingWindow(
            AsyncRedisClient redisClient,
            boolean ownsClient,
            int limit,
            int windowSeconds,
            String keyPrefix,
            RouteRateLimiter localFallback,
            boolean fallbackToLocal,
            boolean failOpen) {
        Checks.isPositive(limit, () -> new IllegalArgumentException("limit 必须大于 0"));
        Checks.isPositive(windowSeconds, () -> new IllegalArgumentException("windowSeconds 必须大于 0"));
        long windowMillis = windowSeconds * 1000L;
        List<String> args = List.of(
                Integer.toString(limit),
                Long.toString(windowMillis),
                REQUESTED_ONE);
        return new DistributedRedisRateLimiter(
                redisClient,
                ownsClient,
                Mode.SLIDING_WINDOW,
                SLIDING_WINDOW_LUA,
                SLIDING_WINDOW_SHA1,
                args,
                keyPrefix,
                localFallback,
                fallbackToLocal,
                failOpen);
    }

    /** 使用统一逻辑键异步执行分布式限流裁决。 */
    public CompletableFuture<Decision> tryAcquireAsync(String key) {
        return tryAcquireAsync(key, key);
    }

    /**
     * 异步执行分布式限流裁决；当 Redis 故障/超时时透明降级（绝不向上抛出异常）。
     *
     * @param redisDimensionKey 拼接 {@code keyPrefix} 后的 Redis 键维度
     * @param localKey          降级本地 {@link RouteRateLimiter} 时使用的键
     */
    public CompletableFuture<Decision> tryAcquireAsync(String redisDimensionKey, String localKey) {
        String fullKey = keyPrefix + redisDimensionKey;
        return redisClient.evalShaOrLoad(scriptSha1, script, List.of(fullKey), scriptArgs)
                .handle((resp, error) -> {
                    if (error != null) {
                        return applyFallback(localKey, unwrap(error));
                    }
                    try {
                        Decision decision = parseDecision(resp);
                        redisSuccessCount.incrementAndGet();
                        return decision;
                    } catch (RuntimeException parseErr) {
                        return applyFallback(localKey, parseErr);
                    }
                });
    }

    public Mode mode() {
        return mode;
    }

    public String scriptSha1() {
        return scriptSha1;
    }

    public long redisSuccessCount() {
        return redisSuccessCount.get();
    }

    public long fallbackCount() {
        return fallbackCount.get();
    }

    public AsyncRedisClient redisClient() {
        return redisClient;
    }

    @Override
    public void close() {
        if (ownsClient) {
            redisClient.close();
        }
    }

    private Decision parseDecision(List<Object> elements) {
        if (elements == null || elements.size() < EXPECTED_RESULT_SIZE) {
            throw new IllegalStateException("Redis 限流脚本返回元素数量不足: " + elements);
        }
        boolean allowed = toLong(elements.get(0)) == 1L;
        long remaining = Math.max(0L, toLong(elements.get(1)));
        long retryAfterMillis = Math.max(0L, toLong(elements.get(2)));
        return new Decision(allowed, remaining, retryAfterMillis, false);
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        if (value != null) {
            return Long.parseLong(value.toString());
        }
        throw new IllegalStateException("Redis 限流脚本返回空数值元素");
    }

    private Decision applyFallback(String localKey, Throwable cause) {
        fallbackCount.incrementAndGet();
        logDegraded(cause);
        if (fallbackToLocal && localFallback != null) {
            boolean allowed = localFallback.tryAcquire(localKey);
            return new Decision(allowed, -1L, 0L, true);
        }
        return new Decision(failOpen, failOpen ? -1L : 0L, 0L, true);
    }

    private void logDegraded(Throwable cause) {
        long now = System.nanoTime();
        long prev = lastWarnNanos.get();
        if ((prev == 0L || now - prev >= WARN_LOG_INTERVAL_NANOS) && lastWarnNanos.compareAndSet(prev, now)) {
            log.warn(
                    "Redis 分布式限流调用失败，已按 fallbackToLocal={}, failOpen={} 自动降级 ({}:{}): {}",
                    fallbackToLocal,
                    failOpen,
                    redisClient.options().host(),
                    redisClient.options().port(),
                    cause == null ? "unknown" : cause.getMessage());
        } else {
            log.debug("Redis 分布式限流降级执行: {}", cause == null ? "unknown" : cause.getMessage());
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
