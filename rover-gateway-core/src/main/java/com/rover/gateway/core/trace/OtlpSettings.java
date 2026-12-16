package com.rover.gateway.core.trace;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 轻量异步 OTLP/HTTP JSON 导出器配置（默认关闭，零外部 OpenTelemetry SDK 依赖）。
 */
public record OtlpSettings(
        boolean enabled,
        String endpoint,
        String serviceName,
        Map<String, String> headers,
        int batchSize,
        long flushIntervalMillis,
        int queueCapacity,
        long timeoutMillis) {

    public static final boolean DEFAULT_ENABLED = false;
    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:4318/v1/traces";
    public static final String DEFAULT_SERVICE_NAME = "rover-gateway";
    public static final int DEFAULT_BATCH_SIZE = 128;
    public static final long DEFAULT_FLUSH_INTERVAL_MILLIS = 2_000L;
    public static final int DEFAULT_QUEUE_CAPACITY = 4_096;
    public static final long DEFAULT_TIMEOUT_MILLIS = 3_000L;

    public OtlpSettings {
        endpoint = normalizeOrDefault(endpoint, DEFAULT_ENDPOINT);
        serviceName = normalizeOrDefault(serviceName, DEFAULT_SERVICE_NAME);
        headers = copyHeaders(headers);
        batchSize = batchSize > 0 ? batchSize : DEFAULT_BATCH_SIZE;
        flushIntervalMillis = flushIntervalMillis > 0L ? flushIntervalMillis : DEFAULT_FLUSH_INTERVAL_MILLIS;
        queueCapacity = queueCapacity > 0 ? queueCapacity : DEFAULT_QUEUE_CAPACITY;
        timeoutMillis = timeoutMillis > 0L ? timeoutMillis : DEFAULT_TIMEOUT_MILLIS;
    }

    /** 默认关闭状态的出厂配置。 */
    public static OtlpSettings defaults() {
        return builder().build();
    }

    /** 创建流式配置构造器。 */
    public static Builder builder() {
        return new Builder();
    }

    public boolean isEnabled() {
        return enabled;
    }

    private static String normalizeOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static Map<String, String> copyHeaders(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key != null && !key.isBlank() && value != null) {
                copy.put(key.strip(), value);
            }
        }
        return copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
    }

    /** {@link OtlpSettings} 流式构造器。 */
    public static final class Builder {

        private boolean enabled = DEFAULT_ENABLED;
        private String endpoint = DEFAULT_ENDPOINT;
        private String serviceName = DEFAULT_SERVICE_NAME;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private int batchSize = DEFAULT_BATCH_SIZE;
        private long flushIntervalMillis = DEFAULT_FLUSH_INTERVAL_MILLIS;
        private int queueCapacity = DEFAULT_QUEUE_CAPACITY;
        private long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        public Builder serviceName(String serviceName) {
            this.serviceName = serviceName;
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            this.headers.clear();
            if (headers != null) {
                this.headers.putAll(headers);
            }
            return this;
        }

        public Builder header(String name, String value) {
            if (name != null && !name.isBlank() && value != null) {
                this.headers.put(name.strip(), value);
            }
            return this;
        }

        public Builder batchSize(int batchSize) {
            this.batchSize = batchSize;
            return this;
        }

        public Builder flushIntervalMillis(long flushIntervalMillis) {
            this.flushIntervalMillis = flushIntervalMillis;
            return this;
        }

        public Builder queueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
            return this;
        }

        public Builder timeoutMillis(long timeoutMillis) {
            this.timeoutMillis = timeoutMillis;
            return this;
        }

        public OtlpSettings build() {
            return new OtlpSettings(
                    enabled,
                    endpoint,
                    serviceName,
                    headers,
                    batchSize,
                    flushIntervalMillis,
                    queueCapacity,
                    timeoutMillis);
        }
    }
}
