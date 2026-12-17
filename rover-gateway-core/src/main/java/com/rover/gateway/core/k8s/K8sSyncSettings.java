package com.rover.gateway.core.k8s;

import com.rover.common.util.Checks;
import java.nio.file.Path;

/**
 * Kubernetes {@code Ingress} / Gateway API {@code HTTPRoute} 动态同步适配器不可变配置。
 *
 * <p>默认支持 In-Cluster ServiceAccount 自动认证（读取 Pod 内挂载的 Token 与 CA 证书），
 * 也支持通过 {@code apiServerUrl} / {@code bearerToken} 连接外部或本地测试 API Server。
 */
public final class K8sSyncSettings {

    /** Kubernetes In-Cluster 默认 ServiceAccount Token 文件路径。 */
    public static final Path DEFAULT_TOKEN_FILE =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token");

    /** Kubernetes In-Cluster 默认集群 CA 证书路径。 */
    public static final Path DEFAULT_CA_CERT_FILE =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/ca.crt");

    /** Kubernetes In-Cluster 默认 API Server 主机环境变量名。 */
    public static final String ENV_KUBERNETES_SERVICE_HOST = "KUBERNETES_SERVICE_HOST";

    /** Kubernetes In-Cluster 默认 API Server 端口环境变量名。 */
    public static final String ENV_KUBERNETES_SERVICE_PORT = "KUBERNETES_SERVICE_PORT";

    /** 默认集群内部 DNS 后缀。 */
    public static final String DEFAULT_CLUSTER_DOMAIN = "cluster.local";

    /** 默认过滤的 IngressClass 名称。 */
    public static final String DEFAULT_INGRESS_CLASS_NAME = "rover";

    /** 监听全集群所有命名空间的通配符。 */
    public static final String ALL_NAMESPACES = "*";

    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 5_000;
    public static final int DEFAULT_REQUEST_TIMEOUT_MILLIS = 15_000;
    public static final int DEFAULT_WATCH_TIMEOUT_SECONDS = 300;
    public static final long DEFAULT_INITIAL_BACKOFF_MILLIS = 500L;
    public static final long DEFAULT_MAX_BACKOFF_MILLIS = 30_000L;

    private final String apiServerUrl;
    private final String bearerToken;
    private final Path tokenFilePath;
    private final Path caCertFilePath;
    private final boolean insecureSkipTlsVerify;
    private final String namespace;
    private final String ingressClassName;
    private final String gatewayName;
    private final String clusterDomain;
    private final boolean watchIngress;
    private final boolean watchHttpRoute;
    private final int connectTimeoutMillis;
    private final int requestTimeoutMillis;
    private final int watchTimeoutSeconds;
    private final long initialBackoffMillis;
    private final long maxBackoffMillis;
    private final boolean validateRoutes;

    private K8sSyncSettings(Builder builder) {
        this.apiServerUrl = trimTrailingSlashes(builder.apiServerUrl);
        this.bearerToken = trimToNull(builder.bearerToken);
        this.tokenFilePath = builder.tokenFilePath;
        this.caCertFilePath = builder.caCertFilePath;
        this.insecureSkipTlsVerify = builder.insecureSkipTlsVerify;
        this.namespace = normalizeNamespace(builder.namespace);
        this.ingressClassName = trimToNull(builder.ingressClassName);
        this.gatewayName = trimToNull(builder.gatewayName);
        this.clusterDomain = trimToNull(builder.clusterDomain);
        this.watchIngress = builder.watchIngress;
        this.watchHttpRoute = builder.watchHttpRoute;
        this.connectTimeoutMillis = Checks.isPositive(builder.connectTimeoutMillis,
                () -> new IllegalArgumentException("connectTimeoutMillis 必须大于 0"));
        this.requestTimeoutMillis = Checks.isPositive(builder.requestTimeoutMillis,
                () -> new IllegalArgumentException("requestTimeoutMillis 必须大于 0"));
        this.watchTimeoutSeconds = Checks.isPositive(builder.watchTimeoutSeconds,
                () -> new IllegalArgumentException("watchTimeoutSeconds 必须大于 0"));
        Checks.isTrue(builder.initialBackoffMillis > 0,
                () -> new IllegalArgumentException("initialBackoffMillis 必须大于 0"));
        Checks.isTrue(builder.maxBackoffMillis >= builder.initialBackoffMillis,
                () -> new IllegalArgumentException("maxBackoffMillis 不能小于 initialBackoffMillis"));
        Checks.isTrue(builder.watchIngress || builder.watchHttpRoute,
                () -> new IllegalArgumentException("watchIngress 与 watchHttpRoute 至少需要启用一项"));
        this.initialBackoffMillis = builder.initialBackoffMillis;
        this.maxBackoffMillis = builder.maxBackoffMillis;
        this.validateRoutes = builder.validateRoutes;
    }

    /** 构造默认 In-Cluster 配置（读取 Pod ServiceAccount Token 与 CA 证书）。 */
    public static K8sSyncSettings inCluster() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /** 解析生效的 API Server 基础地址：优先显式配置，其次环境变量，最后集群默认域名。 */
    public String resolveApiServerUrl() {
        if (apiServerUrl != null) {
            return apiServerUrl;
        }
        String host = trimToNull(System.getenv(ENV_KUBERNETES_SERVICE_HOST));
        String port = trimToNull(System.getenv(ENV_KUBERNETES_SERVICE_PORT));
        if (host != null) {
            String formattedHost = host.contains(":") && !host.startsWith("[")
                    ? "[" + host + "]"
                    : host;
            return "https://" + formattedHost + (port == null ? "" : ":" + port);
        }
        return "https://kubernetes.default.svc";
    }

    public String apiServerUrl() {
        return apiServerUrl;
    }

    public String bearerToken() {
        return bearerToken;
    }

    public Path tokenFilePath() {
        return tokenFilePath;
    }

    public Path caCertFilePath() {
        return caCertFilePath;
    }

    public boolean insecureSkipTlsVerify() {
        return insecureSkipTlsVerify;
    }

    /** 目标命名空间；{@code null} 表示监听全集群所有命名空间。 */
    public String namespace() {
        return namespace;
    }

    /** IngressClass 过滤名；{@code null} 表示接收所有 Ingress。 */
    public String ingressClassName() {
        return ingressClassName;
    }

    /** Gateway API parentRef 过滤名；{@code null} 表示接收所有 HTTPRoute。 */
    public String gatewayName() {
        return gatewayName;
    }

    /** 集群内部 DNS 域名后缀（默认 {@code cluster.local}）。 */
    public String clusterDomain() {
        return clusterDomain;
    }

    public boolean watchIngress() {
        return watchIngress;
    }

    public boolean watchHttpRoute() {
        return watchHttpRoute;
    }

    public int connectTimeoutMillis() {
        return connectTimeoutMillis;
    }

    public int requestTimeoutMillis() {
        return requestTimeoutMillis;
    }

    public int watchTimeoutSeconds() {
        return watchTimeoutSeconds;
    }

    public long initialBackoffMillis() {
        return initialBackoffMillis;
    }

    public long maxBackoffMillis() {
        return maxBackoffMillis;
    }

    public boolean validateRoutes() {
        return validateRoutes;
    }

    private static String normalizeNamespace(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null || ALL_NAMESPACES.equals(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static String trimTrailingSlashes(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return null;
        }
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static final class Builder {

        private String apiServerUrl;
        private String bearerToken;
        private Path tokenFilePath = DEFAULT_TOKEN_FILE;
        private Path caCertFilePath = DEFAULT_CA_CERT_FILE;
        private boolean insecureSkipTlsVerify;
        private String namespace;
        private String ingressClassName = DEFAULT_INGRESS_CLASS_NAME;
        private String gatewayName;
        private String clusterDomain = DEFAULT_CLUSTER_DOMAIN;
        private boolean watchIngress = true;
        private boolean watchHttpRoute = true;
        private int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS;
        private int requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MILLIS;
        private int watchTimeoutSeconds = DEFAULT_WATCH_TIMEOUT_SECONDS;
        private long initialBackoffMillis = DEFAULT_INITIAL_BACKOFF_MILLIS;
        private long maxBackoffMillis = DEFAULT_MAX_BACKOFF_MILLIS;
        private boolean validateRoutes = true;

        private Builder() {
        }

        private Builder(K8sSyncSettings source) {
            this.apiServerUrl = source.apiServerUrl;
            this.bearerToken = source.bearerToken;
            this.tokenFilePath = source.tokenFilePath;
            this.caCertFilePath = source.caCertFilePath;
            this.insecureSkipTlsVerify = source.insecureSkipTlsVerify;
            this.namespace = source.namespace;
            this.ingressClassName = source.ingressClassName;
            this.gatewayName = source.gatewayName;
            this.clusterDomain = source.clusterDomain;
            this.watchIngress = source.watchIngress;
            this.watchHttpRoute = source.watchHttpRoute;
            this.connectTimeoutMillis = source.connectTimeoutMillis;
            this.requestTimeoutMillis = source.requestTimeoutMillis;
            this.watchTimeoutSeconds = source.watchTimeoutSeconds;
            this.initialBackoffMillis = source.initialBackoffMillis;
            this.maxBackoffMillis = source.maxBackoffMillis;
            this.validateRoutes = source.validateRoutes;
        }

        public Builder apiServerUrl(String value) {
            this.apiServerUrl = value;
            return this;
        }

        public Builder bearerToken(String value) {
            this.bearerToken = value;
            return this;
        }

        public Builder tokenFilePath(Path value) {
            this.tokenFilePath = value;
            return this;
        }

        public Builder caCertFilePath(Path value) {
            this.caCertFilePath = value;
            return this;
        }

        public Builder insecureSkipTlsVerify(boolean value) {
            this.insecureSkipTlsVerify = value;
            return this;
        }

        public Builder namespace(String value) {
            this.namespace = value;
            return this;
        }

        public Builder ingressClassName(String value) {
            this.ingressClassName = value;
            return this;
        }

        public Builder gatewayName(String value) {
            this.gatewayName = value;
            return this;
        }

        public Builder clusterDomain(String value) {
            this.clusterDomain = value;
            return this;
        }

        public Builder watchIngress(boolean value) {
            this.watchIngress = value;
            return this;
        }

        public Builder watchHttpRoute(boolean value) {
            this.watchHttpRoute = value;
            return this;
        }

        public Builder connectTimeoutMillis(int value) {
            this.connectTimeoutMillis = value;
            return this;
        }

        public Builder requestTimeoutMillis(int value) {
            this.requestTimeoutMillis = value;
            return this;
        }

        public Builder watchTimeoutSeconds(int value) {
            this.watchTimeoutSeconds = value;
            return this;
        }

        public Builder initialBackoffMillis(long value) {
            this.initialBackoffMillis = value;
            return this;
        }

        public Builder maxBackoffMillis(long value) {
            this.maxBackoffMillis = value;
            return this;
        }

        public Builder validateRoutes(boolean value) {
            this.validateRoutes = value;
            return this;
        }

        public K8sSyncSettings build() {
            return new K8sSyncSettings(this);
        }
    }
}
