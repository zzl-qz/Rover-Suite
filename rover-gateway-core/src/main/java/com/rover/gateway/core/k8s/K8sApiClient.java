package com.rover.gateway.core.k8s;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.util.Checks;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 零重型依赖的 Kubernetes REST & NDJSON Watch 客户端（纯 JDK 17 {@link HttpClient} + Jackson）。
 *
 * <p>支持：
 * <ul>
 *   <li>In-Cluster ServiceAccount Token 自动读取（按请求读取，天然兼容 Projected Token 轮转）与 CA 证书信任；</li>
 *   <li>自定义 {@code apiServerUrl} / {@code bearerToken}；</li>
 *   <li>{@code Ingress (networking.k8s.io/v1)} 与 {@code HTTPRoute (gateway.networking.k8s.io/v1)}
 *       全量 List 与 {@code resourceVersion} 增量 NDJSON Watch 流；</li>
 *   <li>HTTP 410 / Watch ERROR 410 Gone 识别与主动流关闭。</li>
 * </ul>
 */
public class K8sApiClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(K8sApiClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final int HTTP_NOT_FOUND = 404;
    public static final int HTTP_GONE = 410;

    private final K8sSyncSettings settings;
    private final String baseUrl;
    private final HttpClient httpClient;
    private final Set<Closeable> activeStreams = ConcurrentHashMap.newKeySet();

    public K8sApiClient(K8sSyncSettings settings) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("settings 不能为空"));
        this.baseUrl = settings.resolveApiServerUrl();
        this.httpClient = buildHttpClient(settings);
    }

    /** 供单测注入自定义 {@link HttpClient} 的包级构造器。 */
    K8sApiClient(K8sSyncSettings settings, HttpClient httpClient) {
        this.settings = Checks.isNotNull(settings, () -> new IllegalArgumentException("settings 不能为空"));
        this.baseUrl = settings.resolveApiServerUrl();
        this.httpClient = Checks.isNotNull(httpClient, () -> new IllegalArgumentException("httpClient 不能为空"));
    }

    /** 执行全量 List 查询，返回列表 {@code resourceVersion} 与资源项集合。 */
    public ListResult list(ResourceKind kind) throws IOException, InterruptedException {
        Checks.isNotNull(kind, () -> new IllegalArgumentException("kind 不能为空"));
        URI uri = URI.create(buildCollectionUrl(kind));
        HttpRequest request = newRequestBuilder(uri)
                .timeout(Duration.ofMillis(settings.requestTimeoutMillis()))
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new K8sApiException(status, "K8s List " + kind.plural() + " 失败 (HTTP " + status + "): "
                    + abbreviate(response.body()));
        }
        JsonNode root = MAPPER.readTree(response.body());
        String resourceVersion = root.path("metadata").path("resourceVersion").asText("");
        List<JsonNode> items = new ArrayList<>();
        JsonNode itemsNode = root.path("items");
        if (itemsNode.isArray()) {
            for (JsonNode item : itemsNode) {
                items.add(item);
            }
        }
        return new ListResult(resourceVersion, List.copyOf(items));
    }

    /**
     * 基于 {@code resourceVersion} 建立 NDJSON Watch 长连接流，逐条回调增量事件。
     *
     * <p>遇到 HTTP 410 或 Watch ERROR(410) 时抛出 {@link K8sApiException}（{@code isGone() == true}），
     * 由上层适配器立刻执行全量 List 重同步。
     *
     * @return 本次 Watch 会话观测到的最新 {@code resourceVersion}
     */
    public String watch(
            ResourceKind kind,
            String resourceVersion,
            Consumer<WatchEvent> onEvent,
            BooleanSupplier running) throws IOException, InterruptedException {
        Checks.isNotNull(kind, () -> new IllegalArgumentException("kind 不能为空"));
        Checks.isNotNull(onEvent, () -> new IllegalArgumentException("onEvent 不能为空"));
        BooleanSupplier stillRunning = running == null ? () -> true : running;

        StringBuilder url = new StringBuilder(buildCollectionUrl(kind))
                .append("?watch=true&allowWatchBookmarks=true&timeoutSeconds=")
                .append(settings.watchTimeoutSeconds());
        if (resourceVersion != null && !resourceVersion.isBlank()) {
            url.append("&resourceVersion=")
                    .append(URLEncoder.encode(resourceVersion, StandardCharsets.UTF_8));
        }

        HttpRequest request = newRequestBuilder(URI.create(url.toString()))
                .GET()
                .build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        InputStream rawStream = response.body();
        if (status < 200 || status >= 300) {
            String errBody = readAndClose(rawStream);
            throw new K8sApiException(status, "K8s Watch " + kind.plural() + " 失败 (HTTP " + status + "): "
                    + abbreviate(errBody));
        }

        String latestRv = resourceVersion;
        activeStreams.add(rawStream);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(rawStream, StandardCharsets.UTF_8))) {
            String line;
            while (stillRunning.getAsBoolean() && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                WatchEvent event = parseWatchEvent(trimmed);
                if (event == null) {
                    continue;
                }
                if (event.type() == EventType.ERROR) {
                    int code = event.object().path("code").asInt(0);
                    String reason = event.object().path("message").asText(trimmed);
                    throw new K8sApiException(code > 0 ? code : HTTP_GONE,
                            "K8s Watch " + kind.plural() + " 返回 ERROR 事件 (code=" + code + "): " + reason);
                }
                if (event.resourceVersion() != null && !event.resourceVersion().isBlank()) {
                    latestRv = event.resourceVersion();
                }
                onEvent.accept(event);
            }
        } finally {
            activeStreams.remove(rawStream);
        }
        return latestRv;
    }

    /** 主动关闭所有进行中的 Watch 流，用于优雅停机立即唤醒阻塞读线程。 */
    public void closeActiveWatches() {
        for (Closeable stream : activeStreams) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // ignore close errors during shutdown
            }
        }
        activeStreams.clear();
    }

    @Override
    public void close() {
        closeActiveWatches();
    }

    String buildCollectionUrl(ResourceKind kind) {
        StringBuilder sb = new StringBuilder(baseUrl)
                .append("/apis/")
                .append(kind.apiGroup())
                .append('/')
                .append(kind.version());
        String namespace = settings.namespace();
        if (namespace != null && !namespace.isBlank()) {
            sb.append("/namespaces/")
                    .append(URLEncoder.encode(namespace, StandardCharsets.UTF_8));
        }
        sb.append('/').append(kind.plural());
        return sb.toString();
    }

    /** 读取当前生效的 Bearer Token：显式配置优先，其次读取 In-Cluster ServiceAccount Token 文件。 */
    String resolveBearerToken() {
        if (settings.bearerToken() != null) {
            return settings.bearerToken();
        }
        Path tokenPath = settings.tokenFilePath();
        if (tokenPath != null && Files.isRegularFile(tokenPath) && Files.isReadable(tokenPath)) {
            try {
                String token = Files.readString(tokenPath, StandardCharsets.UTF_8).trim();
                return token.isEmpty() ? null : token;
            } catch (IOException ex) {
                log.warn("读取 Kubernetes ServiceAccount Token 文件失败 ({}): {}", tokenPath, ex.getMessage());
            }
        }
        return null;
    }

    private HttpRequest.Builder newRequestBuilder(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Accept", "application/json")
                .header("User-Agent", "rover-gateway-k8s-sync/1.0");
        String token = resolveBearerToken();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder;
    }

    private static WatchEvent parseWatchEvent(String line) {
        try {
            JsonNode envelope = MAPPER.readTree(line);
            String rawType = envelope.path("type").asText("");
            EventType type = EventType.fromWire(rawType);
            if (type == null) {
                log.debug("忽略未知 K8s Watch 事件类型: {}", rawType);
                return null;
            }
            JsonNode object = envelope.path("object");
            String rv = object.path("metadata").path("resourceVersion").asText(null);
            return new WatchEvent(type, object, rv);
        } catch (Exception ex) {
            log.warn("解析 K8s Watch NDJSON 行失败: {}", ex.getMessage());
            return null;
        }
    }

    private static HttpClient buildHttpClient(K8sSyncSettings settings) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(settings.connectTimeoutMillis()))
                .followRedirects(HttpClient.Redirect.NORMAL);
        SSLContext sslContext = buildSslContext(settings);
        if (sslContext != null) {
            builder.sslContext(sslContext);
        }
        return builder.build();
    }

    private static SSLContext buildSslContext(K8sSyncSettings settings) {
        if (settings.insecureSkipTlsVerify()) {
            log.warn("K8sApiClient 已开启 insecureSkipTlsVerify=true，跳过服务端 TLS 证书校验（仅限开发/测试环境）");
            return buildTrustAllSslContext();
        }
        Path caPath = settings.caCertFilePath();
        if (caPath != null && Files.isRegularFile(caPath) && Files.isReadable(caPath)) {
            return buildCaSslContext(caPath);
        }
        return null;
    }

    private static SSLContext buildCaSslContext(Path caPath) {
        try (InputStream in = Files.newInputStream(caPath)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(in);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int idx = 0;
            for (Certificate cert : certs) {
                ks.setCertificateEntry("k8s-ca-" + idx++, cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), new SecureRandom());
            return ssl;
        } catch (IOException | GeneralSecurityException ex) {
            throw new IllegalStateException("加载 Kubernetes CA 证书失败: " + caPath, ex);
        }
    }

    private static SSLContext buildTrustAllSslContext() {
        try {
            TrustManager trustAll = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[]{trustAll}, new SecureRandom());
            return ssl;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("初始化跳过校验 SSLContext 失败", ex);
        }
    }

    private static String readAndClose(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "";
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replace('\n', ' ').replace('\r', ' ').trim();
        return singleLine.length() <= 256 ? singleLine : singleLine.substring(0, 256) + "...";
    }

    /** 受支持的 Kubernetes 路由资源类型。 */
    public enum ResourceKind {
        INGRESS("networking.k8s.io", "v1", "ingresses"),
        HTTP_ROUTE("gateway.networking.k8s.io", "v1", "httproutes");

        private final String apiGroup;
        private final String version;
        private final String plural;

        ResourceKind(String apiGroup, String version, String plural) {
            this.apiGroup = apiGroup;
            this.version = version;
            this.plural = plural;
        }

        public String apiGroup() {
            return apiGroup;
        }

        public String version() {
            return version;
        }

        public String plural() {
            return plural;
        }
    }

    /** Kubernetes Watch NDJSON 事件类型。 */
    public enum EventType {
        ADDED,
        MODIFIED,
        DELETED,
        BOOKMARK,
        ERROR;

        static EventType fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ADDED" -> ADDED;
                case "MODIFIED" -> MODIFIED;
                case "DELETED" -> DELETED;
                case "BOOKMARK" -> BOOKMARK;
                case "ERROR" -> ERROR;
                default -> null;
            };
        }
    }

    /** List 调用返回结果。 */
    public record ListResult(String resourceVersion, List<JsonNode> items) {
    }

    /** 单条 Watch NDJSON 事件。 */
    public record WatchEvent(EventType type, JsonNode object, String resourceVersion) {
    }

    /** Kubernetes API HTTP / Watch 状态异常。 */
    public static final class K8sApiException extends RuntimeException {

        private final int statusCode;

        public K8sApiException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public int statusCode() {
            return statusCode;
        }

        public boolean isGone() {
            return statusCode == HTTP_GONE;
        }

        public boolean isNotFound() {
            return statusCode == HTTP_NOT_FOUND;
        }
    }
}
