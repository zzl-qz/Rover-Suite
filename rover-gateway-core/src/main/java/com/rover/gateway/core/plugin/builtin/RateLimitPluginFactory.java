package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.redis.SharedRedisClientRegistry;
import com.rover.gateway.core.route.RouteConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

/**
 * 内置路由级限流插件（{@code rate-limit}）：支持本地无锁 GCRA/滑动窗口（{@code policy="local"}）
 * 与 Redis 分布式集群原子 Lua 限流（{@code policy="redis"}，故障自动无感降级本地限流）。
 *
 * <p>编译期预实例化限流器与键提取策略（{@code route}/{@code ip}/{@code path}/{@code header:<Name>}），
 * 本地热路径零字符串拆分；Redis 模式纯异步非阻塞，并在完成回调切回客户端 {@link EventLoop} 安全推进链路。
 */
public final class RateLimitPluginFactory implements RoutePluginFactory {

    public static final String NAME = "rate-limit";
    public static final int DEFAULT_PRIORITY = 300;

    public static final String POLICY_LOCAL = "local";
    public static final String POLICY_REDIS = "redis";
    public static final String DEFAULT_REDIS_KEY_PREFIX = "rover:rl:";

    private static final String ALG_TOKEN_BUCKET = "token_bucket";
    private static final String ALG_SLIDING_WINDOW = "sliding_window";
    private static final String DEFAULT_KEY = "route";
    private static final String HEADER_KEY_PREFIX = "header:";
    private static final double DEFAULT_PERMITS_PER_SECOND = 100.0d;
    private static final int DEFAULT_BURST = 200;
    private static final int DEFAULT_LIMIT = 100;
    private static final int DEFAULT_WINDOW_SECONDS = 1;
    private static final int DEFAULT_STATUS = 429;
    private static final String DEFAULT_MESSAGE = "Too Many Requests";
    private static final String TEXT_PLAIN_UTF8 = "text/plain; charset=UTF-8";
    private static final String RETRY_AFTER_HEADER = "Retry-After";
    private static final long MILLIS_PER_SECOND = 1_000L;

    private static final String ROUTE_KEY = "__route__";
    private static final String UNKNOWN_IP_KEY = "__unknown_ip__";
    private static final String MISSING_HEADER_KEY = "__missing_header__";

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "支持令牌桶与滑动窗口的路由级限流（本地无锁 GCRA + Redis 集群原子限流与故障自动降级）",
            RoutePluginConstants.SOURCE_BUILTIN);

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
        String policy = Checks.isNotBlank(
                PluginConfigReader.string(config, "policy", POLICY_LOCAL),
                () -> new IllegalArgumentException("配置项 'policy' 不能为空"))
                .toLowerCase(Locale.ROOT);
        if (!POLICY_LOCAL.equals(policy) && !POLICY_REDIS.equals(policy)) {
            throw new IllegalArgumentException("不支持的限流策略 policy: " + policy + "，仅允许 local/redis");
        }

        String algorithm = Checks.isNotBlank(
                PluginConfigReader.string(config, "algorithm", ALG_TOKEN_BUCKET),
                () -> new IllegalArgumentException("配置项 'algorithm' 不能为空"))
                .toLowerCase(Locale.ROOT);
        double permitsPerSecond = PluginConfigReader.doubleValue(config, "permitsPerSecond", DEFAULT_PERMITS_PER_SECOND);
        Checks.isTrue(permitsPerSecond > 0.0d, () -> new IllegalArgumentException("配置项 'permitsPerSecond' 必须大于 0"));
        int burst = Checks.isPositive(
                PluginConfigReader.intValue(config, "burst", DEFAULT_BURST),
                () -> new IllegalArgumentException("配置项 'burst' 必须大于 0"));
        int limit = Checks.isPositive(
                PluginConfigReader.intValue(config, "limit", DEFAULT_LIMIT),
                () -> new IllegalArgumentException("配置项 'limit' 必须大于 0"));
        int windowSeconds = Checks.isPositive(
                PluginConfigReader.intValue(config, "windowSeconds", DEFAULT_WINDOW_SECONDS),
                () -> new IllegalArgumentException("配置项 'windowSeconds' 必须大于 0"));
        int status = BuiltinPluginSupport.validateStatus(
                PluginConfigReader.intValue(config, "status", DEFAULT_STATUS),
                "status");
        String message = PluginConfigReader.string(config, "message", DEFAULT_MESSAGE);

        String keyExpr = Checks.isNotBlank(
                PluginConfigReader.string(config, "key", DEFAULT_KEY),
                () -> new IllegalArgumentException("配置项 'key' 不能为空"));
        KeyExtractor keyExtractor = parseKeyExtractor(keyExpr);

        RouteRateLimiter localLimiter = createLocalLimiter(algorithm, permitsPerSecond, burst, limit, windowSeconds);
        if (POLICY_LOCAL.equals(policy)) {
            return new LocalRateLimitPlugin(
                    localLimiter, keyExtractor.strategy, keyExtractor.headerName, status, message);
        }

        return createDistributedPlugin(
                config,
                algorithm,
                permitsPerSecond,
                burst,
                limit,
                windowSeconds,
                localLimiter,
                keyExtractor,
                status,
                message);
    }

    private RoutePlugin createDistributedPlugin(
            Map<String, Object> config,
            String algorithm,
            double permitsPerSecond,
            int burst,
            int limit,
            int windowSeconds,
            RouteRateLimiter localFallback,
            KeyExtractor keyExtractor,
            int status,
            String message) {
        String redisUri = PluginConfigReader.string(config, "redisUri", null);
        String redisHost = Checks.isNotBlank(
                PluginConfigReader.string(config, "redisHost", RedisClientOptions.DEFAULT_HOST),
                () -> new IllegalArgumentException("配置项 'redisHost' 不能为空"));
        int redisPort = PluginConfigReader.intValue(config, "redisPort", RedisClientOptions.DEFAULT_PORT);
        String redisPassword = PluginConfigReader.string(config, "redisPassword", null);
        String redisUsername = PluginConfigReader.string(config, "redisUsername", null);
        int redisDatabase = PluginConfigReader.intValue(config, "redisDatabase", RedisClientOptions.DEFAULT_DATABASE);
        boolean redisTls = PluginConfigReader.boolValue(config, "redisTls", false);
        String redisSentinelMasterId = PluginConfigReader.string(config, "redisSentinelMasterId", null);
        List<String> redisClusterNodes = BuiltinPluginSupport.stringOrList(config, "redisClusterNodes");
        int redisTimeoutMs = PluginConfigReader.intValue(
                config, "redisTimeoutMs", RedisClientOptions.DEFAULT_COMMAND_TIMEOUT_MILLIS);
        int redisPoolSize = PluginConfigReader.intValue(
                config, "redisPoolSize", RedisClientOptions.DEFAULT_MAX_CONNECTIONS);
        String redisKeyPrefix = Checks.isNotBlank(
                PluginConfigReader.string(config, "redisKeyPrefix", DEFAULT_REDIS_KEY_PREFIX),
                () -> new IllegalArgumentException("配置项 'redisKeyPrefix' 不能为空"));
        boolean fallbackToLocal = PluginConfigReader.boolValue(config, "fallbackToLocal", true);
        boolean failOpen = PluginConfigReader.boolValue(config, "failOpen", false);

        RedisClientOptions options = RedisClientOptions.builder()
                .uri(redisUri)
                .host(redisHost)
                .port(redisPort)
                .username(redisUsername)
                .password(redisPassword)
                .database(redisDatabase)
                .tls(redisTls)
                .sentinelMasterId(redisSentinelMasterId)
                .clusterNodes(redisClusterNodes)
                .commandTimeoutMillis(redisTimeoutMs)
                .connectTimeoutMillis(Math.max(redisTimeoutMs, RedisClientOptions.DEFAULT_COMMAND_TIMEOUT_MILLIS))
                .maxConnections(redisPoolSize)
                .build();

        SharedRedisClientRegistry.Lease redisLease = SharedRedisClientRegistry.acquire(options);
        RouteRateLimiter effectiveFallback = fallbackToLocal ? localFallback : null;
        DistributedRedisRateLimiter distributedLimiter;
        try {
            distributedLimiter = switch (algorithm) {
                case ALG_TOKEN_BUCKET -> DistributedRedisRateLimiter.tokenBucket(
                        redisLease.client(),
                        false,
                        permitsPerSecond,
                        burst,
                        redisKeyPrefix,
                        effectiveFallback,
                        fallbackToLocal,
                        failOpen);
                case ALG_SLIDING_WINDOW -> DistributedRedisRateLimiter.slidingWindow(
                        redisLease.client(),
                        false,
                        limit,
                        windowSeconds,
                        redisKeyPrefix,
                        effectiveFallback,
                        fallbackToLocal,
                        failOpen);
                default -> throw new IllegalArgumentException(
                        "不支持的限流算法: " + algorithm + "，仅允许 token_bucket/sliding_window");
            };
        } catch (RuntimeException ex) {
            redisLease.close();
            throw ex;
        }

        return new DistributedRateLimitPlugin(
                distributedLimiter, redisLease, keyExtractor.strategy, keyExtractor.headerName, status, message);
    }

    private static RouteRateLimiter createLocalLimiter(
            String algorithm,
            double permitsPerSecond,
            int burst,
            int limit,
            int windowSeconds) {
        return switch (algorithm) {
            case ALG_TOKEN_BUCKET -> new RouteRateLimiter.TokenBucket(permitsPerSecond, burst);
            case ALG_SLIDING_WINDOW -> new RouteRateLimiter.SlidingWindow(limit, windowSeconds);
            default -> throw new IllegalArgumentException(
                    "不支持的限流算法: " + algorithm + "，仅允许 token_bucket/sliding_window");
        };
    }

    private static KeyExtractor parseKeyExtractor(String keyExpr) {
        String lower = keyExpr.toLowerCase(Locale.ROOT);
        if ("route".equals(lower)) {
            return new KeyExtractor(KeyStrategy.ROUTE, null);
        }
        if ("ip".equals(lower)) {
            return new KeyExtractor(KeyStrategy.IP, null);
        }
        if ("path".equals(lower)) {
            return new KeyExtractor(KeyStrategy.PATH, null);
        }
        if (lower.startsWith(HEADER_KEY_PREFIX)) {
            String headerName = BuiltinPluginSupport.validateHeaderName(
                    keyExpr.substring(HEADER_KEY_PREFIX.length()),
                    "key");
            return new KeyExtractor(KeyStrategy.HEADER, headerName);
        }
        throw new IllegalArgumentException(
                "不支持的限流维度 key: " + keyExpr + "，仅允许 route/ip/path/header:<HeaderName>");
    }

    private static String resolveLocalKey(KeyStrategy strategy, String headerName, RequestContext context) {
        return switch (strategy) {
            case ROUTE -> ROUTE_KEY;
            case IP -> {
                String ip = context.clientIp();
                yield (ip == null || ip.isEmpty()) ? UNKNOWN_IP_KEY : ip;
            }
            case PATH -> {
                String path = context.requestPath();
                yield (path == null || path.isEmpty()) ? "/" : path;
            }
            case HEADER -> {
                String value = context.requestHeader(headerName);
                yield (value == null || value.isEmpty()) ? MISSING_HEADER_KEY : value;
            }
        };
    }

    private static String resolveRedisKey(KeyStrategy strategy, String headerName, RequestContext context) {
        if (strategy == KeyStrategy.ROUTE) {
            if (context instanceof GatewayRequestContext gatewayContext) {
                RouteConfig route = gatewayContext.getRoute();
                if (route != null && route.getId() != null && !route.getId().isBlank()) {
                    return route.getId();
                }
            }
            return ROUTE_KEY;
        }
        return resolveLocalKey(strategy, headerName, context);
    }

    private static EventLoop resolveEventLoop(RequestContext context) {
        if (context instanceof GatewayRequestContext gatewayContext) {
            ChannelHandlerContext chc = gatewayContext.getChannelContext();
            if (chc != null && chc.channel() != null) {
                return chc.channel().eventLoop();
            }
        }
        return null;
    }

    private enum KeyStrategy {
        ROUTE,
        IP,
        PATH,
        HEADER
    }

    private record KeyExtractor(KeyStrategy strategy, String headerName) {
    }

    /** 本地无锁限流热路径插件（零额外分配，保持 100% 向后兼容）。 */
    private static final class LocalRateLimitPlugin implements RoutePlugin {

        private final RouteRateLimiter limiter;
        private final KeyStrategy keyStrategy;
        private final String headerName;
        private final int status;
        private final String message;

        private LocalRateLimitPlugin(
                RouteRateLimiter limiter,
                KeyStrategy keyStrategy,
                String headerName,
                int status,
                String message) {
            this.limiter = limiter;
            this.keyStrategy = keyStrategy;
            this.headerName = headerName;
            this.status = status;
            this.message = message;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (!limiter.tryAcquire(resolveLocalKey(keyStrategy, headerName, context))) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(context);
        }
    }

    /** 异步非阻塞 Redis 集群限流插件：在完成回调切回客户端 EventLoop 安全写响应或继续推进链条。 */
    static final class DistributedRateLimitPlugin implements RoutePlugin {

        private final DistributedRedisRateLimiter limiter;
        private final SharedRedisClientRegistry.Lease redisLease;
        private final KeyStrategy keyStrategy;
        private final String headerName;
        private final int status;
        private final String message;

        private DistributedRateLimitPlugin(
                DistributedRedisRateLimiter limiter,
                SharedRedisClientRegistry.Lease redisLease,
                KeyStrategy keyStrategy,
                String headerName,
                int status,
                String message) {
            this.limiter = limiter;
            this.redisLease = redisLease;
            this.keyStrategy = keyStrategy;
            this.headerName = headerName;
            this.status = status;
            this.message = message;
        }

        AsyncRedisClient redisClient() {
            return redisLease.client();
        }

        DistributedRedisRateLimiter limiter() {
            return limiter;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            String localKey = resolveLocalKey(keyStrategy, headerName, context);
            String redisKey = resolveRedisKey(keyStrategy, headerName, context);
            EventLoop eventLoop = resolveEventLoop(context);

            CompletableFuture<Void> result = new CompletableFuture<>();
            limiter.tryAcquireAsync(redisKey, localKey).whenComplete((decision, error) -> {
                if (eventLoop != null && !eventLoop.inEventLoop()) {
                    try {
                        eventLoop.execute(() -> completeOnTargetThread(context, chain, decision, error, result));
                    } catch (RejectedExecutionException rejected) {
                        result.completeExceptionally(rejected);
                    }
                } else {
                    completeOnTargetThread(context, chain, decision, error, result);
                }
            });
            return result;
        }

        @Override
        public void close() {
            try {
                limiter.close();
            } finally {
                redisLease.close();
            }
        }

        private void completeOnTargetThread(
                RequestContext context,
                FilterChain chain,
                DistributedRedisRateLimiter.Decision decision,
                Throwable error,
                CompletableFuture<Void> result) {
            if (context.isCompleted()) {
                result.complete(null);
                return;
            }
            try {
                if (error != null || decision == null || !decision.allowed()) {
                    writeRateLimitedResponse(context, decision);
                    result.complete(null);
                    return;
                }
                CompletableFuture<Void> next = chain.doFilter(context);
                if (next == null || (next.isDone() && !next.isCompletedExceptionally())) {
                    result.complete(null);
                    return;
                }
                next.whenComplete((ignored, nextError) -> {
                    if (nextError != null) {
                        result.completeExceptionally(nextError);
                    } else {
                        result.complete(null);
                    }
                });
            } catch (Throwable ex) {
                result.completeExceptionally(ex);
            }
        }

        private void writeRateLimitedResponse(
                RequestContext context,
                DistributedRedisRateLimiter.Decision decision) {
            long retryAfterMillis = decision == null ? 0L : decision.retryAfterMillis();
            if (retryAfterMillis > 0L) {
                long retryAfterSeconds = Math.max(1L, (retryAfterMillis + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND);
                context.writeResponse(
                        status,
                        TEXT_PLAIN_UTF8,
                        Map.of(RETRY_AFTER_HEADER, Long.toString(retryAfterSeconds)),
                        message);
                return;
            }
            context.reject(status, message);
        }
    }
}
