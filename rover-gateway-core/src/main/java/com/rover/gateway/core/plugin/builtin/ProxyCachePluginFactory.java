package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.ResponseHeaderOp;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.CachedResponse;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.MemoryStore;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.RedisStore;
import com.rover.gateway.core.plugin.builtin.ProxyCacheStore.Store;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.redis.SharedRedisClientRegistry;
import com.rover.gateway.core.route.RouteConfig;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 内置热点响应代理缓存插件（{@code proxy-cache}）：
 * 支持 {@code GET}/{@code HEAD} 响应缓存与 {@code memory}（有界 LRU+TTL）/ {@code redis}（复用 {@link AsyncRedisClient}）双存储，
 * 严格遵循 HTTP {@code Cache-Control} 语义，命中时亚毫秒短路返回，未命中时通过一次性轻量管线捕获器有界写入缓存，
 * Redis 异常时优雅旁路 {@code BYPASS} 绝不影响主链路。
 */
@Slf4j
public final class ProxyCachePluginFactory implements RoutePluginFactory {

    public static final String NAME = "proxy-cache";
    public static final int DEFAULT_PRIORITY = 80;

    public static final String STORE_MEMORY = "memory";
    public static final String STORE_REDIS = "redis";
    public static final int DEFAULT_MAX_ENTRIES = 1024;
    public static final int DEFAULT_MAX_BODY_BYTES = 262_144;
    public static final int DEFAULT_TTL_SECONDS = 30;
    public static final String DEFAULT_REDIS_KEY_PREFIX = "rover:cache:";
    public static final List<Integer> DEFAULT_CACHE_STATUSES = List.of(200, 301, 302, 404);

    public static final String CACHE_STATUS_HEADER = "X-Cache-Status";
    public static final String STATUS_HIT = "HIT";
    public static final String STATUS_MISS = "MISS";
    public static final String STATUS_BYPASS = "BYPASS";
    public static final String CAPTURE_HANDLER_NAME = "rover-proxy-cache";

    private static final String METHOD_GET = HttpMethod.GET.name();
    private static final String METHOD_HEAD = HttpMethod.HEAD.name();
    private static final int MAX_ALLOWED_BODY_BYTES = 16 * 1024 * 1024;
    private static final int INITIAL_CAPTURE_CAPACITY = 1024;
    private static final Set<String> SKIPPED_RESPONSE_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
            "content-type",
            "x-cache-status");

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "GET/HEAD 热点响应代理缓存插件，支持内存 LRU+TTL 与 Redis 分布式存储及 HTTP 缓存语义",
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
        Map<String, Object> safe = config == null ? Map.of() : config;
        CacheSettings settings = parseSettings(safe);
        Store store = createStore(safe, settings);
        return new ProxyCachePlugin(settings, store);
    }

    /** 便于单测注入自定义时钟构造内存缓存插件。 */
    static ProxyCachePlugin createMemoryWithClock(Map<String, Object> config, LongSupplier nanoClock) {
        Map<String, Object> safe = config == null ? Map.of() : config;
        CacheSettings settings = parseSettings(safe);
        return new ProxyCachePlugin(settings, new MemoryStore(settings.maxEntries, nanoClock));
    }

    /** 便于单测注入自定义 {@link Store}（如指向 Mock Redis 的客户端）。 */
    static ProxyCachePlugin createWithStore(Map<String, Object> config, Store store) {
        Map<String, Object> safe = config == null ? Map.of() : config;
        CacheSettings settings = parseSettings(safe);
        return new ProxyCachePlugin(settings, store);
    }

    private static CacheSettings parseSettings(Map<String, Object> config) {
        String storeType = Checks.isNotBlank(
                PluginConfigReader.string(config, "store", STORE_MEMORY),
                () -> new IllegalArgumentException("配置项 'store' 不能为空"))
                .toLowerCase(Locale.ROOT);
        if (!STORE_MEMORY.equals(storeType) && !STORE_REDIS.equals(storeType)) {
            throw new IllegalArgumentException("配置项 'store' 仅支持 memory 或 redis: " + storeType);
        }
        int maxEntries = Checks.isPositive(
                PluginConfigReader.intValue(config, "maxEntries", DEFAULT_MAX_ENTRIES),
                () -> new IllegalArgumentException("配置项 'maxEntries' 必须大于 0"));
        int maxBodyBytes = Checks.inRange(
                PluginConfigReader.intValue(config, "maxBodyBytes", DEFAULT_MAX_BODY_BYTES),
                1,
                MAX_ALLOWED_BODY_BYTES,
                () -> new IllegalArgumentException(
                        "配置项 'maxBodyBytes' 必须位于 1.." + MAX_ALLOWED_BODY_BYTES + " 之间"));
        int ttlSeconds = Checks.isPositive(
                PluginConfigReader.intValue(config, "ttlSeconds", DEFAULT_TTL_SECONDS),
                () -> new IllegalArgumentException("配置项 'ttlSeconds' 必须大于 0"));
        Set<Integer> cacheStatuses = parseCacheStatuses(config);
        List<String> varyHeaders = parseVaryHeaders(config);
        return new CacheSettings(storeType, maxEntries, maxBodyBytes, ttlSeconds, cacheStatuses, varyHeaders);
    }

    private static Store createStore(Map<String, Object> config, CacheSettings settings) {
        if (STORE_MEMORY.equals(settings.storeType)) {
            return new MemoryStore(settings.maxEntries);
        }
        String redisUri = PluginConfigReader.string(config, "redisUri", null);
        String redisHost = Checks.isNotBlank(
                PluginConfigReader.string(config, "redisHost", RedisClientOptions.DEFAULT_HOST),
                () -> new IllegalArgumentException("配置项 'redisHost' 不能为空"));
        int redisPort = PluginConfigReader.intValue(config, "redisPort", RedisClientOptions.DEFAULT_PORT);
        String redisUsername = PluginConfigReader.string(config, "redisUsername", null);
        String redisPassword = PluginConfigReader.string(config, "redisPassword", null);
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
        try {
            return new RedisStore(redisLease, redisKeyPrefix);
        } catch (RuntimeException ex) {
            redisLease.close();
            throw ex;
        }
    }

    private static Set<Integer> parseCacheStatuses(Map<String, Object> config) {
        if (!config.containsKey("cacheStatuses") || config.get("cacheStatuses") == null) {
            return Set.copyOf(DEFAULT_CACHE_STATUSES);
        }
        Object raw = config.get("cacheStatuses");
        if (!(raw instanceof Collection<?> items) || items.isEmpty()) {
            throw new IllegalArgumentException("配置项 'cacheStatuses' 必须为非空 HTTP 状态码列表");
        }
        Set<Integer> result = new HashSet<>(items.size());
        for (Object item : items) {
            int status;
            if (item instanceof Number number) {
                double val = number.doubleValue();
                if (!Double.isFinite(val) || val != Math.rint(val)) {
                    throw new IllegalArgumentException("配置项 'cacheStatuses' 包含非整数状态码: " + item);
                }
                status = number.intValue();
            } else if (item instanceof String text) {
                try {
                    status = Integer.parseInt(text.strip());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("配置项 'cacheStatuses' 包含非法状态码: " + text, ex);
                }
            } else {
                throw new IllegalArgumentException("配置项 'cacheStatuses' 元素必须为整数");
            }
            result.add(BuiltinPluginSupport.validateStatus(status, "cacheStatuses"));
        }
        return Set.copyOf(result);
    }

    private static List<String> parseVaryHeaders(Map<String, Object> config) {
        List<String> raw = BuiltinPluginSupport.stringOrList(config, "varyHeaders");
        if (raw.isEmpty()) {
            return List.of();
        }
        for (String name : raw) {
            BuiltinPluginSupport.validateHeaderName(name, "varyHeaders");
        }
        return raw;
    }

    /** 检查请求或响应的 {@code Cache-Control} 是否包含指定指令（大小写不敏感）。 */
    static boolean hasCacheControlDirective(String headerValue, String directiveA, String directiveB) {
        if (headerValue == null || headerValue.isBlank()) {
            return false;
        }
        for (String token : headerValue.split(",")) {
            String trimmed = token.strip();
            int eq = trimmed.indexOf('=');
            String name = eq >= 0 ? trimmed.substring(0, eq).strip() : trimmed;
            if (directiveA.equalsIgnoreCase(name) || (directiveB != null && directiveB.equalsIgnoreCase(name))) {
                return true;
            }
        }
        return false;
    }

    static boolean hasResponseUncacheableDirective(HttpHeaders headers) {
        List<String> values = headers.getAll(HttpHeaderNames.CACHE_CONTROL);
        if (values == null || values.isEmpty()) {
            return false;
        }
        for (int i = 0; i < values.size(); i++) {
            if (hasCacheControlDirective(values.get(i), "no-store", "private")) {
                return true;
            }
        }
        return false;
    }

    private record CacheSettings(
            String storeType,
            int maxEntries,
            int maxBodyBytes,
            int ttlSeconds,
            Set<Integer> cacheStatuses,
            List<String> varyHeaders) {
    }

    static final class ProxyCachePlugin implements RoutePlugin {

        private final CacheSettings settings;
        private final Store store;

        ProxyCachePlugin(CacheSettings settings, Store store) {
            this.settings = settings;
            this.store = store;
        }

        Store store() {
            return store;
        }

        AsyncRedisClient redisClient() {
            return store instanceof RedisStore redisStore ? redisStore.redisClient() : null;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            String method = context.requestMethod();
            boolean cacheableMethod = METHOD_GET.equalsIgnoreCase(method) || METHOD_HEAD.equalsIgnoreCase(method);
            if (!cacheableMethod) {
                context.addResponseHeaderOp(ResponseHeaderOp.set(CACHE_STATUS_HEADER, STATUS_BYPASS));
                return chain.doFilter(context);
            }
            String reqCacheControl = context.requestHeader(HttpHeaderNames.CACHE_CONTROL.toString());
            if (hasCacheControlDirective(reqCacheControl, "no-cache", "no-store")) {
                context.addResponseHeaderOp(ResponseHeaderOp.set(CACHE_STATUS_HEADER, STATUS_BYPASS));
                return chain.doFilter(context);
            }

            String cacheKey = buildCacheKey(context, method);
            if (!store.isAsync()) {
                CachedResponse hit = store.getSync(cacheKey);
                if (hit != null) {
                    writeCachedHit(context, hit, METHOD_HEAD.equalsIgnoreCase(method));
                    return CompletableFuture.completedFuture(null);
                }
                installResponseCaptureOrTagMiss(context, cacheKey);
                return chain.doFilter(context);
            }

            EventLoop eventLoop = resolveEventLoop(context);
            CompletableFuture<Void> result = new CompletableFuture<>();
            store.getAsync(cacheKey).whenComplete((hit, error) -> {
                if (eventLoop != null && !eventLoop.inEventLoop()) {
                    try {
                        eventLoop.execute(() -> completeAsyncLookup(context, chain, method, cacheKey, hit, error, result));
                    } catch (RejectedExecutionException rejected) {
                        result.completeExceptionally(rejected);
                    }
                } else {
                    completeAsyncLookup(context, chain, method, cacheKey, hit, error, result);
                }
            });
            return result;
        }

        @Override
        public void close() {
            try {
                store.close();
            } catch (Exception ex) {
                log.debug("关闭 proxy-cache 存储异常: {}", ex.getMessage());
            }
        }

        private void completeAsyncLookup(
                RequestContext context,
                FilterChain chain,
                String method,
                String cacheKey,
                CachedResponse hit,
                Throwable error,
                CompletableFuture<Void> result) {
            if (context.isCompleted()) {
                result.complete(null);
                return;
            }
            try {
                if (error != null) {
                    if (store instanceof RedisStore redisStore) {
                        redisStore.logRedisFailure("读取", error);
                    }
                    context.addResponseHeaderOp(ResponseHeaderOp.set(CACHE_STATUS_HEADER, STATUS_BYPASS));
                    forwardChain(context, chain, result);
                    return;
                }
                if (hit != null) {
                    writeCachedHit(context, hit, METHOD_HEAD.equalsIgnoreCase(method));
                    result.complete(null);
                    return;
                }
                installResponseCaptureOrTagMiss(context, cacheKey);
                forwardChain(context, chain, result);
            } catch (Throwable ex) {
                result.completeExceptionally(ex);
            }
        }

        private static void forwardChain(
                RequestContext context, FilterChain chain, CompletableFuture<Void> result) {
            CompletableFuture<Void> next = chain.doFilter(context);
            if (next == null || (next.isDone() && !next.isCompletedExceptionally())) {
                result.complete(null);
                return;
            }
            next.whenComplete((ignored, nextErr) -> {
                if (nextErr != null) {
                    result.completeExceptionally(nextErr);
                } else {
                    result.complete(null);
                }
            });
        }

        private void writeCachedHit(RequestContext context, CachedResponse hit, boolean isHead) {
            Map<String, String> headers = new LinkedHashMap<>(hit.headers().size() + 1);
            headers.putAll(hit.headers());
            headers.put(CACHE_STATUS_HEADER, STATUS_HIT);
            String body = isHead ? "" : new String(hit.bodyBytes(), StandardCharsets.UTF_8);
            context.writeResponse(hit.status(), hit.contentType(), headers, body);
        }

        private void installResponseCaptureOrTagMiss(RequestContext context, String cacheKey) {
            if (context instanceof GatewayRequestContext gatewayContext) {
                ChannelHandlerContext channelCtx = gatewayContext.getChannelContext();
                if (channelCtx != null && !channelCtx.isRemoved()
                        && channelCtx.channel() != null && channelCtx.channel().isActive()) {
                    ChannelPipeline pipeline = channelCtx.pipeline();
                    ResponseCaptureHandler handler = new ResponseCaptureHandler(cacheKey, settings, store);
                    try {
                        if (pipeline.get(CAPTURE_HANDLER_NAME) != null) {
                            pipeline.remove(CAPTURE_HANDLER_NAME);
                        }
                        pipeline.addBefore(channelCtx.name(), CAPTURE_HANDLER_NAME, handler);
                        return;
                    } catch (NoSuchElementException ignored) {
                        // 通道并发关闭时回退头标记
                    }
                }
            }
            context.addResponseHeaderOp(ResponseHeaderOp.set(CACHE_STATUS_HEADER, STATUS_MISS));
        }

        String buildCacheKey(RequestContext context, String method) {
            String routeId = "";
            if (context instanceof GatewayRequestContext gw) {
                RouteConfig route = gw.getRoute();
                if (route != null && route.getId() != null) {
                    routeId = route.getId();
                }
            }
            String uri = context.requestUri();
            StringBuilder sb = new StringBuilder(routeId.length() + uri.length() + 32);
            sb.append(routeId)
                    .append('|')
                    .append(method.toUpperCase(Locale.ROOT))
                    .append('|')
                    .append(uri);
            for (int i = 0; i < settings.varyHeaders.size(); i++) {
                String headerName = settings.varyHeaders.get(i);
                String val = context.requestHeader(headerName);
                sb.append('|')
                        .append(headerName.toLowerCase(Locale.ROOT))
                        .append('=')
                        .append(val == null ? "" : val);
            }
            return sb.toString();
        }

        private static EventLoop resolveEventLoop(RequestContext context) {
            if (context instanceof GatewayRequestContext gw) {
                ChannelHandlerContext chc = gw.getChannelContext();
                if (chc != null && chc.channel() != null) {
                    return chc.channel().eventLoop();
                }
            }
            return null;
        }
    }

    /**
     * 一次性轻量响应捕获处理器：拦截上游写回客户端的响应，超 {@code maxBodyBytes} 立即丢弃缓冲放弃缓存，
     * {@link LastHttpContent} 完成后写入缓存并立即自摘除，杜绝堆爆与 Keep-Alive 串包。
     */
    static final class ResponseCaptureHandler extends ChannelOutboundHandlerAdapter {

        private enum State {
            WAITING_HEADERS,
            CAPTURING,
            OVERFLOWED,
            FINISHED
        }

        private final String cacheKey;
        private final CacheSettings settings;
        private final Store store;

        private State state = State.WAITING_HEADERS;
        private boolean removed;
        private int capturedStatus;
        private String capturedContentType;
        private Map<String, String> capturedHeaders;
        private ByteArrayOutputStream bodyBuffer;

        ResponseCaptureHandler(String cacheKey, CacheSettings settings, Store store) {
            this.cacheKey = cacheKey;
            this.settings = settings;
            this.store = store;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (state == State.FINISHED) {
                ctx.write(msg, promise);
                return;
            }
            if (msg instanceof FullHttpResponse fullResponse) {
                handleFullResponse(ctx, fullResponse, promise);
                return;
            }
            if (msg instanceof HttpResponse response) {
                handleStreamingHeaders(ctx, response, promise);
                return;
            }
            if (msg instanceof HttpContent content) {
                handleStreamingContent(ctx, content, promise);
                return;
            }
            ctx.write(msg, promise);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            removed = true;
            bodyBuffer = null;
            capturedHeaders = null;
        }

        private void handleFullResponse(
                ChannelHandlerContext ctx, FullHttpResponse response, ChannelPromise promise) {
            int code = response.status().code();
            if (code >= 100 && code < 200) {
                ctx.write(response, promise);
                return;
            }
            int bodyBytes = response.content().readableBytes();
            boolean cacheable = isResponseCacheable(response, bodyBytes);
            response.headers().set(CACHE_STATUS_HEADER, cacheable ? STATUS_MISS : STATUS_BYPASS);
            if (cacheable) {
                byte[] copy = copyReadableBytes(response.content());
                CachedResponse entry = new CachedResponse(
                        code,
                        response.headers().get(HttpHeaderNames.CONTENT_TYPE),
                        extractCacheableHeaders(response.headers()),
                        copy);
                store.putAsync(cacheKey, entry, settings.ttlSeconds);
            }
            state = State.FINISHED;
            ctx.write(response, promise);
            removeSelf(ctx);
        }

        private void handleStreamingHeaders(
                ChannelHandlerContext ctx, HttpResponse response, ChannelPromise promise) {
            int code = response.status().code();
            if (code >= 100 && code < 200) {
                ctx.write(response, promise);
                return;
            }
            long knownLength = HttpUtil.getContentLength(response, -1L);
            if (!isResponseCacheable(response, knownLength)) {
                response.headers().set(CACHE_STATUS_HEADER, STATUS_BYPASS);
                state = State.FINISHED;
                ctx.write(response, promise);
                removeSelf(ctx);
                return;
            }
            response.headers().set(CACHE_STATUS_HEADER, STATUS_MISS);
            this.capturedStatus = code;
            this.capturedContentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
            this.capturedHeaders = extractCacheableHeaders(response.headers());
            int initCap = knownLength > 0L
                    ? (int) Math.min(knownLength, settings.maxBodyBytes)
                    : Math.min(INITIAL_CAPTURE_CAPACITY, settings.maxBodyBytes);
            this.bodyBuffer = new ByteArrayOutputStream(Math.max(16, initCap));
            this.state = State.CAPTURING;
            ctx.write(response, promise);
        }

        private void handleStreamingContent(
                ChannelHandlerContext ctx, HttpContent content, ChannelPromise promise) {
            if (state == State.CAPTURING) {
                ByteBuf data = content.content();
                int readable = data.readableBytes();
                if (bodyBuffer.size() + readable > settings.maxBodyBytes) {
                    // 超出 maxBodyBytes 立即丢弃缓冲放弃缓存，绝不堆爆
                    bodyBuffer = null;
                    capturedHeaders = null;
                    state = State.OVERFLOWED;
                } else if (readable > 0) {
                    appendReadableBytes(data, bodyBuffer);
                }
            }
            if (content instanceof LastHttpContent) {
                if (state == State.CAPTURING && bodyBuffer != null) {
                    CachedResponse entry = new CachedResponse(
                            capturedStatus,
                            capturedContentType,
                            capturedHeaders,
                            bodyBuffer.toByteArray());
                    store.putAsync(cacheKey, entry, settings.ttlSeconds);
                }
                bodyBuffer = null;
                capturedHeaders = null;
                state = State.FINISHED;
                ctx.write(content, promise);
                removeSelf(ctx);
                return;
            }
            ctx.write(content, promise);
        }

        private boolean isResponseCacheable(HttpResponse response, long knownLength) {
            int code = response.status().code();
            if (!settings.cacheStatuses.contains(code)) {
                return false;
            }
            if (knownLength > settings.maxBodyBytes) {
                return false;
            }
            return !hasResponseUncacheableDirective(response.headers());
        }

        private static Map<String, String> extractCacheableHeaders(HttpHeaders headers) {
            Map<String, String> result = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : headers) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (name == null || value == null) {
                    continue;
                }
                if (SKIPPED_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                result.put(name, value);
            }
            return result;
        }

        private static byte[] copyReadableBytes(ByteBuf buf) {
            int len = buf.readableBytes();
            if (len == 0) {
                return new byte[0];
            }
            byte[] out = new byte[len];
            buf.getBytes(buf.readerIndex(), out, 0, len);
            return out;
        }

        private static void appendReadableBytes(ByteBuf buf, ByteArrayOutputStream out) {
            int len = buf.readableBytes();
            if (buf.hasArray()) {
                out.write(buf.array(), buf.arrayOffset() + buf.readerIndex(), len);
                return;
            }
            byte[] chunk = new byte[len];
            buf.getBytes(buf.readerIndex(), chunk, 0, len);
            out.write(chunk, 0, len);
        }

        private void removeSelf(ChannelHandlerContext ctx) {
            if (removed) {
                return;
            }
            removed = true;
            try {
                if (ctx.pipeline().context(this) != null) {
                    ctx.pipeline().remove(this);
                }
            } catch (NoSuchElementException ignored) {
                // 通道关闭或并发摘除时忽略
            }
        }
    }
}
