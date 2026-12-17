package com.rover.gateway.core.logging;

import com.rover.common.constants.HttpConstants;
import com.rover.common.util.Checks;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 异步结构化访问日志不可变配置：集中管理批处理参数、采样规则、敏感头脱敏清单与输出目标参数。
 */
public final class AccessLogSettings {

    public static final int DEFAULT_BATCH_SIZE = 256;
    public static final int MIN_BATCH_SIZE = 1;
    public static final int MAX_BATCH_SIZE = 65_536;

    public static final int DEFAULT_FLUSH_INTERVAL_MS = 200;
    public static final int MIN_FLUSH_INTERVAL_MS = 1;
    public static final int MAX_FLUSH_INTERVAL_MS = 60_000;

    public static final int DEFAULT_MAX_QUEUE_SIZE = 16_384;
    public static final int MIN_MAX_QUEUE_SIZE = 2;
    public static final int MAX_MAX_QUEUE_SIZE = 1_048_576;

    public static final boolean DEFAULT_ALWAYS_LOG_ERRORS = true;
    public static final long DEFAULT_SLOW_THRESHOLD_MS = 1_000L;
    public static final double DEFAULT_SAMPLE_RATE = 1.0d;
    public static final double MIN_SAMPLE_RATE = 0.0d;
    public static final double MAX_SAMPLE_RATE = 1.0d;

    public static final int DEFAULT_MAX_FILE_SIZE_MB = 100;
    public static final int MIN_MAX_FILE_SIZE_MB = 1;
    public static final int MAX_MAX_FILE_SIZE_MB = 10_240;
    public static final long BYTES_PER_MB = 1024L * 1024L;
    public static final long MIN_MAX_FILE_SIZE_BYTES = 128L;

    public static final int DEFAULT_MAX_BACKUPS = 5;
    public static final int MIN_MAX_BACKUPS = 0;
    public static final int MAX_MAX_BACKUPS = 100;

    public static final int DEFAULT_HTTP_TIMEOUT_MS = 3_000;
    public static final int MIN_HTTP_TIMEOUT_MS = 100;
    public static final int MAX_HTTP_TIMEOUT_MS = 30_000;

    public static final int HTTP_ERROR_STATUS_MIN = 400;
    public static final String DEFAULT_REDACTED_VALUE = "[REDACTED]";
    public static final String OTLP_LOGS_PATH_SUFFIX = "/v1/logs";

    /** 默认脱敏的敏感请求头（全小写归一化）。 */
    public static final Set<String> DEFAULT_REDACT_HEADERS = Set.of(
            "authorization",
            "cookie",
            "x-api-key");

    /** 输出目标类型。 */
    public enum SinkType {
        STDOUT,
        FILE,
        HTTP;

        public static SinkType parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return STDOUT;
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "stdout" -> STDOUT;
                case "file" -> FILE;
                case "http" -> HTTP;
                default -> throw new IllegalArgumentException(
                        "配置项 'sink' 仅支持 stdout / file / http: " + raw);
            };
        }
    }

    /** HTTP 输出载荷格式。 */
    public enum HttpPayloadFormat {
        NDJSON,
        OTLP;

        public static HttpPayloadFormat parse(String raw, String endpoint) {
            if (raw == null || raw.isBlank()) {
                if (endpoint != null && endpoint.strip().toLowerCase(Locale.ROOT).endsWith(OTLP_LOGS_PATH_SUFFIX)) {
                    return OTLP;
                }
                return NDJSON;
            }
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "json", "ndjson" -> NDJSON;
                case "otlp", "otlp-json", "otlp_json" -> OTLP;
                default -> throw new IllegalArgumentException(
                        "配置项 'format' 仅支持 json / ndjson / otlp: " + raw);
            };
        }
    }

    private final int batchSize;
    private final int flushIntervalMs;
    private final int maxQueueSize;
    private final boolean alwaysLogErrors;
    private final long slowThresholdMs;
    private final double sampleRate;
    private final SinkType sinkType;
    private final String filePath;
    private final int maxFileSizeMb;
    private final long maxFileSizeBytes;
    private final int maxBackups;
    private final String httpEndpoint;
    private final int httpTimeoutMs;
    private final Map<String, String> httpHeaders;
    private final HttpPayloadFormat httpFormat;
    private final List<String> includeHeaders;
    private final Set<String> redactHeaders;
    private final String redactedValue;

    private AccessLogSettings(Builder builder) {
        this.batchSize = Checks.inRange(
                builder.batchSize,
                MIN_BATCH_SIZE,
                MAX_BATCH_SIZE,
                () -> new IllegalArgumentException(
                        "配置项 'batchSize' 必须在 " + MIN_BATCH_SIZE + ".." + MAX_BATCH_SIZE + " 范围内"));
        this.flushIntervalMs = Checks.inRange(
                builder.flushIntervalMs,
                MIN_FLUSH_INTERVAL_MS,
                MAX_FLUSH_INTERVAL_MS,
                () -> new IllegalArgumentException(
                        "配置项 'flushIntervalMs' 必须在 "
                                + MIN_FLUSH_INTERVAL_MS + ".." + MAX_FLUSH_INTERVAL_MS + " 范围内"));
        this.maxQueueSize = Checks.inRange(
                builder.maxQueueSize,
                MIN_MAX_QUEUE_SIZE,
                MAX_MAX_QUEUE_SIZE,
                () -> new IllegalArgumentException(
                        "配置项 'maxQueueSize' 必须在 "
                                + MIN_MAX_QUEUE_SIZE + ".." + MAX_MAX_QUEUE_SIZE + " 范围内"));
        this.alwaysLogErrors = builder.alwaysLogErrors;
        Checks.isTrue(
                builder.slowThresholdMs >= 0L,
                () -> new IllegalArgumentException("配置项 'slowThresholdMs' 不能为负数: " + builder.slowThresholdMs));
        this.slowThresholdMs = builder.slowThresholdMs;
        Checks.isTrue(
                Double.isFinite(builder.sampleRate)
                        && builder.sampleRate >= MIN_SAMPLE_RATE
                        && builder.sampleRate <= MAX_SAMPLE_RATE,
                () -> new IllegalArgumentException("配置项 'sampleRate' 必须在 0.0..1.0 范围内: " + builder.sampleRate));
        this.sampleRate = builder.sampleRate;
        this.sinkType = builder.sinkType == null ? SinkType.STDOUT : builder.sinkType;

        this.maxFileSizeMb = Checks.inRange(
                builder.maxFileSizeMb,
                MIN_MAX_FILE_SIZE_MB,
                MAX_MAX_FILE_SIZE_MB,
                () -> new IllegalArgumentException(
                        "配置项 'maxFileSizeMb' 必须在 "
                                + MIN_MAX_FILE_SIZE_MB + ".." + MAX_MAX_FILE_SIZE_MB + " 范围内"));
        if (builder.maxFileSizeBytesOverride != null) {
            long customBytes = builder.maxFileSizeBytesOverride;
            Checks.isTrue(
                    customBytes >= MIN_MAX_FILE_SIZE_BYTES,
                    () -> new IllegalArgumentException(
                            "配置项 'maxFileSizeBytes' 不能小于 " + MIN_MAX_FILE_SIZE_BYTES));
            this.maxFileSizeBytes = customBytes;
        } else {
            this.maxFileSizeBytes = this.maxFileSizeMb * BYTES_PER_MB;
        }
        this.maxBackups = Checks.inRange(
                builder.maxBackups,
                MIN_MAX_BACKUPS,
                MAX_MAX_BACKUPS,
                () -> new IllegalArgumentException(
                        "配置项 'maxBackups' 必须在 " + MIN_MAX_BACKUPS + ".." + MAX_MAX_BACKUPS + " 范围内"));

        if (this.sinkType == SinkType.FILE) {
            this.filePath = Checks.isNotBlank(
                    builder.filePath,
                    () -> new IllegalArgumentException("sink=file 时缺少必填配置项 'filePath'"));
        } else {
            this.filePath = builder.filePath;
        }

        this.httpTimeoutMs = Checks.inRange(
                builder.httpTimeoutMs,
                MIN_HTTP_TIMEOUT_MS,
                MAX_HTTP_TIMEOUT_MS,
                () -> new IllegalArgumentException(
                        "配置项 'httpTimeoutMs' 必须在 "
                                + MIN_HTTP_TIMEOUT_MS + ".." + MAX_HTTP_TIMEOUT_MS + " 范围内"));
        if (this.sinkType == SinkType.HTTP) {
            this.httpEndpoint = validateHttpEndpoint(builder.httpEndpoint);
        } else {
            this.httpEndpoint = builder.httpEndpoint;
        }
        this.httpHeaders = builder.httpHeaders == null || builder.httpHeaders.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.httpHeaders));
        this.httpFormat = builder.httpFormat != null
                ? builder.httpFormat
                : HttpPayloadFormat.parse(null, this.httpEndpoint);

        this.includeHeaders = normalizeHeaderNames(builder.includeHeaders);
        this.redactHeaders = normalizeRedactHeaders(builder.redactHeaders, builder.includeDefaultRedactions);
        this.redactedValue = builder.redactedValue == null || builder.redactedValue.isEmpty()
                ? DEFAULT_REDACTED_VALUE
                : builder.redactedValue;
    }

    public static AccessLogSettings defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 根据采样策略判定本次请求是否应进入异步访问日志队列。 */
    public boolean shouldSample(int statusCode, long latencyMs) {
        if (alwaysLogErrors && statusCode >= HTTP_ERROR_STATUS_MIN) {
            return true;
        }
        if (slowThresholdMs > 0L && latencyMs >= slowThresholdMs) {
            return true;
        }
        if (sampleRate <= MIN_SAMPLE_RATE) {
            return false;
        }
        if (sampleRate >= MAX_SAMPLE_RATE) {
            return true;
        }
        return ThreadLocalRandom.current().nextDouble() < sampleRate;
    }

    /** 判断指定请求头名是否需要脱敏（大小写不敏感）。 */
    public boolean shouldRedactHeader(String headerName) {
        if (headerName == null || headerName.isBlank() || redactHeaders.isEmpty()) {
            return false;
        }
        return redactHeaders.contains(headerName.strip().toLowerCase(Locale.ROOT));
    }

    public int batchSize() {
        return batchSize;
    }

    public int flushIntervalMs() {
        return flushIntervalMs;
    }

    public int maxQueueSize() {
        return maxQueueSize;
    }

    public boolean alwaysLogErrors() {
        return alwaysLogErrors;
    }

    public long slowThresholdMs() {
        return slowThresholdMs;
    }

    public double sampleRate() {
        return sampleRate;
    }

    public SinkType sinkType() {
        return sinkType;
    }

    public String filePath() {
        return filePath;
    }

    public int maxFileSizeMb() {
        return maxFileSizeMb;
    }

    public long maxFileSizeBytes() {
        return maxFileSizeBytes;
    }

    public int maxBackups() {
        return maxBackups;
    }

    public String httpEndpoint() {
        return httpEndpoint;
    }

    public int httpTimeoutMs() {
        return httpTimeoutMs;
    }

    public Map<String, String> httpHeaders() {
        return httpHeaders;
    }

    public HttpPayloadFormat httpFormat() {
        return httpFormat;
    }

    public List<String> includeHeaders() {
        return includeHeaders;
    }

    public Set<String> redactHeaders() {
        return redactHeaders;
    }

    public String redactedValue() {
        return redactedValue;
    }

    private static String validateHttpEndpoint(String rawEndpoint) {
        String trimmed = Checks.isNotBlank(
                rawEndpoint,
                () -> new IllegalArgumentException("sink=http 时缺少必填配置项 'httpEndpoint'"));
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("配置项 'httpEndpoint' 不是合法 URI: " + trimmed, ex);
        }
        String scheme = uri.getScheme();
        Checks.isTrue(
                HttpConstants.SCHEME_HTTP.equalsIgnoreCase(scheme)
                        || HttpConstants.SCHEME_HTTPS.equalsIgnoreCase(scheme),
                () -> new IllegalArgumentException("配置项 'httpEndpoint' 仅支持 http/https 协议: " + trimmed));
        Checks.isNotBlank(
                uri.getHost(),
                () -> new IllegalArgumentException("配置项 'httpEndpoint' 缺少合法主机名: " + trimmed));
        return trimmed;
    }

    private static List<String> normalizeHeaderNames(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(raw.size());
        Set<String> seenLower = new LinkedHashSet<>(raw.size());
        for (String name : raw) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String trimmed = name.strip();
            if (seenLower.add(trimmed.toLowerCase(Locale.ROOT))) {
                result.add(trimmed);
            }
        }
        return result.isEmpty() ? List.of() : List.copyOf(result);
    }

    private static Set<String> normalizeRedactHeaders(Collection<String> custom, boolean includeDefaults) {
        Set<String> merged = new LinkedHashSet<>();
        if (includeDefaults) {
            merged.addAll(DEFAULT_REDACT_HEADERS);
        }
        if (custom != null) {
            for (String name : custom) {
                if (name != null && !name.isBlank()) {
                    merged.add(name.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return merged.isEmpty() ? Set.of() : Collections.unmodifiableSet(merged);
    }

    /** {@link AccessLogSettings} 具名建造器。 */
    public static final class Builder {
        private int batchSize = DEFAULT_BATCH_SIZE;
        private int flushIntervalMs = DEFAULT_FLUSH_INTERVAL_MS;
        private int maxQueueSize = DEFAULT_MAX_QUEUE_SIZE;
        private boolean alwaysLogErrors = DEFAULT_ALWAYS_LOG_ERRORS;
        private long slowThresholdMs = DEFAULT_SLOW_THRESHOLD_MS;
        private double sampleRate = DEFAULT_SAMPLE_RATE;
        private SinkType sinkType = SinkType.STDOUT;
        private String filePath;
        private int maxFileSizeMb = DEFAULT_MAX_FILE_SIZE_MB;
        private Long maxFileSizeBytesOverride;
        private int maxBackups = DEFAULT_MAX_BACKUPS;
        private String httpEndpoint;
        private int httpTimeoutMs = DEFAULT_HTTP_TIMEOUT_MS;
        private Map<String, String> httpHeaders = Map.of();
        private HttpPayloadFormat httpFormat;
        private List<String> includeHeaders = List.of();
        private Collection<String> redactHeaders = List.of();
        private boolean includeDefaultRedactions = true;
        private String redactedValue = DEFAULT_REDACTED_VALUE;

        private Builder() {
        }

        public Builder batchSize(int value) {
            this.batchSize = value;
            return this;
        }

        public Builder flushIntervalMs(int value) {
            this.flushIntervalMs = value;
            return this;
        }

        public Builder maxQueueSize(int value) {
            this.maxQueueSize = value;
            return this;
        }

        public Builder alwaysLogErrors(boolean value) {
            this.alwaysLogErrors = value;
            return this;
        }

        public Builder slowThresholdMs(long value) {
            this.slowThresholdMs = value;
            return this;
        }

        public Builder sampleRate(double value) {
            this.sampleRate = value;
            return this;
        }

        public Builder sinkType(SinkType value) {
            this.sinkType = value;
            return this;
        }

        public Builder filePath(String value) {
            this.filePath = value;
            return this;
        }

        public Builder maxFileSizeMb(int value) {
            this.maxFileSizeMb = value;
            return this;
        }

        public Builder maxFileSizeBytes(long value) {
            this.maxFileSizeBytesOverride = value;
            return this;
        }

        public Builder maxBackups(int value) {
            this.maxBackups = value;
            return this;
        }

        public Builder httpEndpoint(String value) {
            this.httpEndpoint = value;
            return this;
        }

        public Builder httpTimeoutMs(int value) {
            this.httpTimeoutMs = value;
            return this;
        }

        public Builder httpHeaders(Map<String, String> value) {
            this.httpHeaders = value == null ? Map.of() : value;
            return this;
        }

        public Builder httpFormat(HttpPayloadFormat value) {
            this.httpFormat = value;
            return this;
        }

        public Builder includeHeaders(Collection<String> value) {
            this.includeHeaders = value == null ? List.of() : new ArrayList<>(value);
            return this;
        }

        public Builder redactHeaders(Collection<String> value) {
            this.redactHeaders = value == null ? List.of() : value;
            return this;
        }

        public Builder includeDefaultRedactions(boolean value) {
            this.includeDefaultRedactions = value;
            return this;
        }

        public Builder redactedValue(String value) {
            this.redactedValue = value;
            return this;
        }

        public AccessLogSettings build() {
            return new AccessLogSettings(this);
        }
    }
}
