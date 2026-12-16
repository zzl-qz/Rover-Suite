package com.rover.gateway.core.plugin.builtin;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;

/**
 * 内置流量镜像插件（{@code traffic-mirror}）：将命中路由的流量按比例异步镜像到影子集群。
 *
 * <p>严格遵循主链路零影响原则：
 * <ul>
 *   <li>主请求不等待影子响应，立即继续执行 {@code chain.doFilter(context)}；</li>
 *   <li>通过 {@link Semaphore} 严格限制在途并发（{@code maxInflight}），超限时立即丢弃并计数，绝不无界排队；</li>
 *   <li>异步使用 JDK {@link HttpClient#sendAsync} + {@link HttpResponse.BodyHandlers#discarding()} 零缓冲丢弃影子响应体，
 *       并在 {@code whenComplete} 中无条件归还在途许可。</li>
 * </ul>
 */
@Slf4j
public final class TrafficMirrorPluginFactory implements RoutePluginFactory {

    public static final String NAME = "traffic-mirror";
    public static final int DEFAULT_PRIORITY = 480;

    static final String DEFAULT_MIRROR_HEADER_NAME = "X-Rover-Mirror";
    static final String DEFAULT_MIRROR_HEADER_VALUE = "true";

    private static final double DEFAULT_SAMPLE_RATIO = 1.0d;
    private static final double MIN_SAMPLE_RATIO = 0.0d;
    private static final double MAX_SAMPLE_RATIO = 1.0d;
    private static final int DEFAULT_TIMEOUT_MILLIS = 1_000;
    private static final int MIN_TIMEOUT_MILLIS = 50;
    private static final int MAX_TIMEOUT_MILLIS = 10_000;
    private static final int DEFAULT_MAX_INFLIGHT = 64;
    private static final int MIN_MAX_INFLIGHT = 1;
    private static final int MAX_MAX_INFLIGHT = 1_024;
    private static final int MAX_PORT = 65_535;
    private static final int MAX_WORKER_THREADS = 8;
    private static final long WORKER_KEEP_ALIVE_SECONDS = 30L;

    private static final String KEY_HOST = "host";
    private static final String KEY_SAMPLE_RATIO = "sampleRatio";
    private static final String KEY_TIMEOUT_MILLIS = "timeoutMillis";
    private static final String KEY_MAX_INFLIGHT = "maxInflight";
    private static final String KEY_PATH_PREFIX = "pathPrefix";
    private static final String KEY_MIRROR_HEADER = "mirrorHeader";
    private static final String KEY_NAME = "name";
    private static final String KEY_VALUE = "value";

    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "host",
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
            "expect");

    private static final List<String> FALLBACK_FORWARD_HEADERS = List.of(
            HttpConstants.REQUEST_ID_HEADER,
            HttpConstants.TRACE_ID_HEADER,
            HttpConstants.CONTENT_TYPE_HEADER,
            "Accept",
            "User-Agent");

    private static final AtomicInteger WORKER_THREAD_SEQ = new AtomicInteger();

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "异步影子流量镜像插件，按采样比例无阻塞复制请求至影子目标并严格限制在途并发",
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
        Map<String, Object> safeConfig = config == null ? Map.of() : config;
        String targetOrigin = parseHostOrigin(PluginConfigReader.requiredString(safeConfig, KEY_HOST));
        double sampleRatio = validateSampleRatio(
                PluginConfigReader.doubleValue(safeConfig, KEY_SAMPLE_RATIO, DEFAULT_SAMPLE_RATIO));
        int timeoutMillis = Checks.inRange(
                PluginConfigReader.intValue(safeConfig, KEY_TIMEOUT_MILLIS, DEFAULT_TIMEOUT_MILLIS),
                MIN_TIMEOUT_MILLIS,
                MAX_TIMEOUT_MILLIS,
                () -> new IllegalArgumentException(
                        "配置项 'timeoutMillis' 必须在 " + MIN_TIMEOUT_MILLIS + ".." + MAX_TIMEOUT_MILLIS + " 范围内"));
        int maxInflight = Checks.inRange(
                PluginConfigReader.intValue(safeConfig, KEY_MAX_INFLIGHT, DEFAULT_MAX_INFLIGHT),
                MIN_MAX_INFLIGHT,
                MAX_MAX_INFLIGHT,
                () -> new IllegalArgumentException(
                        "配置项 'maxInflight' 必须在 " + MIN_MAX_INFLIGHT + ".." + MAX_MAX_INFLIGHT + " 范围内"));
        String pathPrefix = parsePathPrefix(PluginConfigReader.string(safeConfig, KEY_PATH_PREFIX, null));
        Map<String, String> mirrorHeaders = parseMirrorHeaders(safeConfig.get(KEY_MIRROR_HEADER));

        return new TrafficMirrorPlugin(
                targetOrigin,
                sampleRatio,
                Duration.ofMillis(timeoutMillis),
                maxInflight,
                pathPrefix,
                mirrorHeaders);
    }

    private static String parseHostOrigin(String rawHost) {
        URI uri;
        try {
            uri = URI.create(rawHost);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("配置项 'host' 不是合法的 HTTP/HTTPS URI: " + rawHost, ex);
        }
        String scheme = uri.getScheme();
        Checks.isTrue(
                scheme != null && (HttpConstants.SCHEME_HTTP.equalsIgnoreCase(scheme)
                        || HttpConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme)),
                () -> new IllegalArgumentException("配置项 'host' 必须使用 http 或 https 协议: " + rawHost));
        String host = uri.getHost();
        Checks.isTrue(
                host != null && !host.isBlank(),
                () -> new IllegalArgumentException("配置项 'host' 缺少合法主机名: " + rawHost));
        int port = uri.getPort();
        Checks.isTrue(
                port == -1 || (port >= 1 && port <= MAX_PORT),
                () -> new IllegalArgumentException("配置项 'host' 端口号超出 1..65535 范围: " + rawHost));
        Checks.isTrue(
                uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null,
                () -> new IllegalArgumentException("配置项 'host' 不能包含用户信息、查询参数或片段: " + rawHost));
        String rawPath = uri.getRawPath();
        Checks.isTrue(
                rawPath == null || rawPath.isEmpty() || "/".equals(rawPath),
                () -> new IllegalArgumentException("配置项 'host' 仅允许 scheme://host[:port]，路径前缀请配置在 'pathPrefix': " + rawHost));
        return scheme.toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority();
    }

    private static double validateSampleRatio(double sampleRatio) {
        Checks.isTrue(
                Double.isFinite(sampleRatio) && sampleRatio >= MIN_SAMPLE_RATIO && sampleRatio <= MAX_SAMPLE_RATIO,
                () -> new IllegalArgumentException("配置项 'sampleRatio' 必须在 0.0..1.0 范围内: " + sampleRatio));
        return sampleRatio;
    }

    private static String parsePathPrefix(String rawPrefix) {
        if (rawPrefix == null) {
            return null;
        }
        String trimmed = rawPrefix.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        Checks.isTrue(
                trimmed.startsWith("/"),
                () -> new IllegalArgumentException("配置项 'pathPrefix' 必须以 '/' 开头: " + trimmed));
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F || ch == '?' || ch == '#') {
                throw new IllegalArgumentException("配置项 'pathPrefix' 包含非法字符: " + trimmed);
            }
        }
        int end = trimmed.length();
        while (end > 1 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        String normalized = trimmed.substring(0, end);
        return "/".equals(normalized) ? null : normalized;
    }

    private static Map<String, String> parseMirrorHeaders(Object raw) {
        if (raw == null) {
            return Map.of(DEFAULT_MIRROR_HEADER_NAME, DEFAULT_MIRROR_HEADER_VALUE);
        }
        if (raw instanceof String text) {
            String trimmed = Checks.isNotBlank(
                    text,
                    () -> new IllegalArgumentException("配置项 'mirrorHeader' 不能为空白字符串"));
            int colon = trimmed.indexOf(':');
            if (colon >= 0) {
                String name = validateMirrorHeaderName(trimmed.substring(0, colon));
                String value = BuiltinPluginSupport.validateHeaderValue(
                        trimmed.substring(colon + 1).strip(),
                        KEY_MIRROR_HEADER);
                return Map.of(name, value);
            }
            String name = validateMirrorHeaderName(trimmed);
            return Map.of(name, DEFAULT_MIRROR_HEADER_VALUE);
        }
        if (raw instanceof Map<?, ?> map) {
            Checks.isTrue(!map.isEmpty(), () -> new IllegalArgumentException("配置项 'mirrorHeader' 不能为空映射"));
            if (map.size() == 2 && map.containsKey(KEY_NAME) && map.containsKey(KEY_VALUE)) {
                Object rawName = map.get(KEY_NAME);
                Object rawValue = map.get(KEY_VALUE);
                Checks.isTrue(
                        rawName instanceof String && rawValue instanceof String,
                        () -> new IllegalArgumentException("配置项 'mirrorHeader' 的 name 与 value 必须为字符串"));
                String name = validateMirrorHeaderName((String) rawName);
                String value = BuiltinPluginSupport.validateHeaderValue((String) rawValue, KEY_MIRROR_HEADER);
                return Map.of(name, value);
            }
            Map<String, String> compiled = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Checks.isTrue(
                        entry.getKey() instanceof String && entry.getValue() instanceof String,
                        () -> new IllegalArgumentException("配置项 'mirrorHeader' 的键值必须全部为字符串"));
                String name = validateMirrorHeaderName((String) entry.getKey());
                String value = BuiltinPluginSupport.validateHeaderValue((String) entry.getValue(), KEY_MIRROR_HEADER);
                compiled.put(name, value);
            }
            return Collections.unmodifiableMap(compiled);
        }
        throw new IllegalArgumentException("配置项 'mirrorHeader' 必须为字符串或键值映射");
    }

    private static String validateMirrorHeaderName(String rawName) {
        String name = BuiltinPluginSupport.validateHeaderName(rawName, KEY_MIRROR_HEADER);
        Checks.isTrue(
                !HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT)),
                () -> new IllegalArgumentException("配置项 'mirrorHeader' 不能使用受限或 hop-by-hop 请求头: " + name));
        return name;
    }

    static final class TrafficMirrorPlugin implements RoutePlugin {

        private final String targetOrigin;
        private final double sampleRatio;
        private final Duration timeout;
        private final String pathPrefix;
        private final Map<String, String> mirrorHeaders;
        private final Set<String> mirrorHeaderLowerNames;
        private final Semaphore inflightPermits;
        private final ExecutorService executor;
        private final HttpClient httpClient;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final LongAdder mirroredCount = new LongAdder();
        private final LongAdder droppedCount = new LongAdder();
        private final LongAdder failedCount = new LongAdder();

        private TrafficMirrorPlugin(
                String targetOrigin,
                double sampleRatio,
                Duration timeout,
                int maxInflight,
                String pathPrefix,
                Map<String, String> mirrorHeaders) {
            this.targetOrigin = targetOrigin;
            this.sampleRatio = sampleRatio;
            this.timeout = timeout;
            this.pathPrefix = pathPrefix;
            this.mirrorHeaders = mirrorHeaders;
            Set<String> lowerNames = new HashSet<>(mirrorHeaders.size());
            for (String key : mirrorHeaders.keySet()) {
                lowerNames.add(key.toLowerCase(Locale.ROOT));
            }
            this.mirrorHeaderLowerNames = Set.copyOf(lowerNames);
            this.inflightPermits = new Semaphore(maxInflight);
            this.executor = createWorkerExecutor(maxInflight);
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(timeout)
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .executor(executor)
                    .build();
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            dispatchMirrorIfEligible(context);
            return chain.doFilter(context);
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            executor.shutdownNow();
        }

        long mirroredCount() {
            return mirroredCount.sum();
        }

        long droppedCount() {
            return droppedCount.sum();
        }

        long failedCount() {
            return failedCount.sum();
        }

        int availablePermits() {
            return inflightPermits.availablePermits();
        }

        private void dispatchMirrorIfEligible(RequestContext context) {
            if (closed.get() || !shouldSample()) {
                return;
            }
            if (!inflightPermits.tryAcquire()) {
                droppedCount.increment();
                return;
            }
            boolean asyncDispatched = false;
            try {
                HttpRequest mirrorRequest = buildMirrorRequest(context);
                if (mirrorRequest != null) {
                    CompletableFuture<HttpResponse<Void>> future =
                            httpClient.sendAsync(mirrorRequest, HttpResponse.BodyHandlers.discarding());
                    asyncDispatched = true;
                    mirroredCount.increment();
                    future.whenComplete((ignored, err) -> {
                        inflightPermits.release();
                        if (err != null) {
                            failedCount.increment();
                            log.debug("影子流量镜像失败: target={}", targetOrigin, err);
                        }
                    });
                }
            } catch (RuntimeException err) {
                failedCount.increment();
                log.debug("构造或派发影子流量镜像失败: target={}", targetOrigin, err);
            } finally {
                if (!asyncDispatched) {
                    inflightPermits.release();
                }
            }
        }

        private boolean shouldSample() {
            if (sampleRatio <= MIN_SAMPLE_RATIO) {
                return false;
            }
            if (sampleRatio >= MAX_SAMPLE_RATIO) {
                return true;
            }
            return ThreadLocalRandom.current().nextDouble() < sampleRatio;
        }

        private HttpRequest buildMirrorRequest(RequestContext context) {
            URI targetUri = resolveTargetUri(context.requestUri());
            String method = resolveMethod(context.requestMethod());
            HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                    .timeout(timeout)
                    .version(HttpClient.Version.HTTP_1_1)
                    .method(method, HttpRequest.BodyPublishers.noBody());

            copySafeHeaders(context, builder);
            for (Map.Entry<String, String> entry : mirrorHeaders.entrySet()) {
                builder.setHeader(entry.getKey(), entry.getValue());
            }
            return builder.build();
        }

        private URI resolveTargetUri(String rawRequestUri) {
            String pathAndQuery = normalizePathAndQuery(rawRequestUri);
            if (pathPrefix != null) {
                pathAndQuery = pathPrefix + pathAndQuery;
            }
            return URI.create(targetOrigin + pathAndQuery);
        }

        private static String normalizePathAndQuery(String rawRequestUri) {
            if (rawRequestUri == null || rawRequestUri.isBlank()) {
                return "/";
            }
            String candidate = rawRequestUri;
            if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
                URI parsed = URI.create(candidate);
                String rawPath = parsed.getRawPath();
                String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
                return parsed.getRawQuery() == null ? path : path + "?" + parsed.getRawQuery();
            }
            return candidate.startsWith("/") ? candidate : "/" + candidate;
        }

        private static String resolveMethod(String rawMethod) {
            if (rawMethod == null || rawMethod.isBlank()) {
                return HttpConstants.METHOD_GET;
            }
            return rawMethod.strip().toUpperCase(Locale.ROOT);
        }

        private void copySafeHeaders(RequestContext context, HttpRequest.Builder builder) {
            if (context instanceof GatewayRequestContext gatewayContext && gatewayContext.getRequest() != null) {
                HttpHeaders inboundHeaders = gatewayContext.getRequest().headers();
                Set<String> connectionNominated = parseConnectionNominatedHeaders(inboundHeaders);
                for (Map.Entry<String, String> entry : inboundHeaders) {
                    String name = entry.getKey();
                    String value = entry.getValue();
                    if (!isForwardableHeader(name, value, connectionNominated)) {
                        continue;
                    }
                    try {
                        builder.header(name, value);
                    } catch (IllegalArgumentException ignored) {
                        // 忽略 JDK HttpClient 拒绝的畸形客户端头，避免影响影子请求与主链路。
                    }
                }
                return;
            }
            for (int i = 0; i < FALLBACK_FORWARD_HEADERS.size(); i++) {
                String name = FALLBACK_FORWARD_HEADERS.get(i);
                String value = context.requestHeader(name);
                if (isForwardableHeader(name, value, Set.of())) {
                    builder.header(name, value);
                }
            }
        }

        private boolean isForwardableHeader(String name, String value, Set<String> connectionNominated) {
            if (name == null || name.isBlank() || value == null) {
                return false;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP_HEADERS.contains(lower)
                    || connectionNominated.contains(lower)
                    || mirrorHeaderLowerNames.contains(lower)) {
                return false;
            }
            return !BuiltinPluginSupport.containsLineBreakOrNull(value);
        }

        private static Set<String> parseConnectionNominatedHeaders(HttpHeaders headers) {
            List<String> connectionValues = headers.getAll(HttpHeaderNames.CONNECTION);
            if (connectionValues == null || connectionValues.isEmpty()) {
                return Set.of();
            }
            Set<String> nominated = new HashSet<>();
            for (String headerVal : connectionValues) {
                if (headerVal == null || headerVal.isBlank()) {
                    continue;
                }
                for (String token : headerVal.split(",")) {
                    String trimmed = token.strip().toLowerCase(Locale.ROOT);
                    if (!trimmed.isEmpty()) {
                        nominated.add(trimmed);
                    }
                }
            }
            return nominated;
        }

        private static ExecutorService createWorkerExecutor(int maxInflight) {
            int poolSize = Math.min(Math.max(2, maxInflight), MAX_WORKER_THREADS);
            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                    poolSize,
                    poolSize,
                    WORKER_KEEP_ALIVE_SECONDS,
                    TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(),
                    runnable -> {
                        Thread thread = new Thread(
                                runnable,
                                "rover-traffic-mirror-" + WORKER_THREAD_SEQ.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    });
            pool.allowCoreThreadTimeOut(true);
            return pool;
        }
    }
}
