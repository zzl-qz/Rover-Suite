package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置路由级本地限流插件（{@code rate-limit}）：支持令牌桶与滑动窗口算法，
 * 编译期预实例化限流器与键提取策略（{@code route}/{@code ip}/{@code path}/{@code header:<Name>}），热路径零字符串拆分。
 */
public final class RateLimitPluginFactory implements RoutePluginFactory {

    public static final String NAME = "rate-limit";
    public static final int DEFAULT_PRIORITY = 300;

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

    private static final String ROUTE_KEY = "__route__";
    private static final String UNKNOWN_IP_KEY = "__unknown_ip__";
    private static final String MISSING_HEADER_KEY = "__missing_header__";

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "支持令牌桶与滑动窗口的路由级本地限流，按路由/IP/路径/请求头隔离配额",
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

        RouteRateLimiter limiter = switch (algorithm) {
            case ALG_TOKEN_BUCKET -> new RouteRateLimiter.TokenBucket(permitsPerSecond, burst);
            case ALG_SLIDING_WINDOW -> new RouteRateLimiter.SlidingWindow(limit, windowSeconds);
            default -> throw new IllegalArgumentException(
                    "不支持的限流算法: " + algorithm + "，仅允许 token_bucket/sliding_window");
        };

        String keyExpr = Checks.isNotBlank(
                PluginConfigReader.string(config, "key", DEFAULT_KEY),
                () -> new IllegalArgumentException("配置项 'key' 不能为空"));
        KeyExtractor keyExtractor = parseKeyExtractor(keyExpr);
        return new RateLimitPlugin(limiter, keyExtractor.strategy, keyExtractor.headerName, status, message);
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

    private enum KeyStrategy {
        ROUTE,
        IP,
        PATH,
        HEADER
    }

    private record KeyExtractor(KeyStrategy strategy, String headerName) {
    }

    private static final class RateLimitPlugin implements RoutePlugin {

        private final RouteRateLimiter limiter;
        private final KeyStrategy keyStrategy;
        private final String headerName;
        private final int status;
        private final String message;

        private RateLimitPlugin(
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
            if (!limiter.tryAcquire(resolveKey(context))) {
                context.reject(status, message);
                return CompletableFuture.completedFuture(null);
            }
            return chain.doFilter(context);
        }

        private String resolveKey(RequestContext context) {
            return switch (keyStrategy) {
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
    }
}
