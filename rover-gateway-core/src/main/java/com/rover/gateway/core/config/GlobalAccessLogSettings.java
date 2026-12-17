package com.rover.gateway.core.config;

import com.rover.gateway.core.logging.AccessLogSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 全局异步访问日志不可变配置（对应 {@code rover.gateway.accessLog.*} 与 {@code -Drover.gateway.accessLog.*}）。
 */
public record GlobalAccessLogSettings(
        boolean enabled,
        String sink,
        String filePath,
        int maxFileSizeMb,
        int maxBackups,
        String httpEndpoint,
        boolean alwaysLogErrors,
        long slowThresholdMs,
        double sampleRate,
        int maxQueueSize,
        int batchSize,
        int flushIntervalMs,
        List<String> includeHeaders,
        List<String> redactHeaders) {

    public static final String PROP_PREFIX = "rover.gateway.accessLog.";
    public static final String PROP_ENABLED = PROP_PREFIX + "enabled";
    public static final String PROP_SINK = PROP_PREFIX + "sink";
    public static final String PROP_FILE_PATH = PROP_PREFIX + "filePath";
    public static final String PROP_MAX_FILE_SIZE_MB = PROP_PREFIX + "maxFileSizeMb";
    public static final String PROP_MAX_BACKUPS = PROP_PREFIX + "maxBackups";
    public static final String PROP_HTTP_ENDPOINT = PROP_PREFIX + "httpEndpoint";
    public static final String PROP_ALWAYS_LOG_ERRORS = PROP_PREFIX + "alwaysLogErrors";
    public static final String PROP_SLOW_THRESHOLD_MS = PROP_PREFIX + "slowThresholdMs";
    public static final String PROP_SAMPLE_RATE = PROP_PREFIX + "sampleRate";
    public static final String PROP_MAX_QUEUE_SIZE = PROP_PREFIX + "maxQueueSize";
    public static final String PROP_BATCH_SIZE = PROP_PREFIX + "batchSize";
    public static final String PROP_FLUSH_INTERVAL_MS = PROP_PREFIX + "flushIntervalMs";
    public static final String PROP_INCLUDE_HEADERS = PROP_PREFIX + "includeHeaders";
    public static final String PROP_REDACT_HEADERS = PROP_PREFIX + "redactHeaders";

    public GlobalAccessLogSettings {
        sink = (sink == null || sink.isBlank()) ? "stdout" : sink.strip().toLowerCase(Locale.ROOT);
        filePath = blankToNull(filePath);
        httpEndpoint = blankToNull(httpEndpoint);
        includeHeaders = includeHeaders == null || includeHeaders.isEmpty()
                ? List.of() : List.copyOf(includeHeaders);
        redactHeaders = redactHeaders == null || redactHeaders.isEmpty()
                ? List.of() : List.copyOf(redactHeaders);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public static GlobalAccessLogSettings defaults() {
        return new GlobalAccessLogSettings(
                false, "stdout", null,
                AccessLogSettings.DEFAULT_MAX_FILE_SIZE_MB,
                AccessLogSettings.DEFAULT_MAX_BACKUPS,
                null,
                AccessLogSettings.DEFAULT_ALWAYS_LOG_ERRORS,
                AccessLogSettings.DEFAULT_SLOW_THRESHOLD_MS,
                AccessLogSettings.DEFAULT_SAMPLE_RATE,
                AccessLogSettings.DEFAULT_MAX_QUEUE_SIZE,
                AccessLogSettings.DEFAULT_BATCH_SIZE,
                AccessLogSettings.DEFAULT_FLUSH_INTERVAL_MS,
                List.of(), List.of());
    }

    public static GlobalAccessLogSettings fromSystemProperties() {
        return new GlobalAccessLogSettings(
                sysBool(PROP_ENABLED, false),
                sysStr(PROP_SINK, "stdout"),
                sysStr(PROP_FILE_PATH, null),
                sysInt(PROP_MAX_FILE_SIZE_MB, AccessLogSettings.DEFAULT_MAX_FILE_SIZE_MB),
                sysInt(PROP_MAX_BACKUPS, AccessLogSettings.DEFAULT_MAX_BACKUPS),
                sysStr(PROP_HTTP_ENDPOINT, null),
                sysBool(PROP_ALWAYS_LOG_ERRORS, AccessLogSettings.DEFAULT_ALWAYS_LOG_ERRORS),
                sysLong(PROP_SLOW_THRESHOLD_MS, AccessLogSettings.DEFAULT_SLOW_THRESHOLD_MS),
                sysDouble(PROP_SAMPLE_RATE, AccessLogSettings.DEFAULT_SAMPLE_RATE),
                sysInt(PROP_MAX_QUEUE_SIZE, AccessLogSettings.DEFAULT_MAX_QUEUE_SIZE),
                sysInt(PROP_BATCH_SIZE, AccessLogSettings.DEFAULT_BATCH_SIZE),
                sysInt(PROP_FLUSH_INTERVAL_MS, AccessLogSettings.DEFAULT_FLUSH_INTERVAL_MS),
                splitCsv(System.getProperty(PROP_INCLUDE_HEADERS)),
                splitCsv(System.getProperty(PROP_REDACT_HEADERS)));
    }

    /** 转换为核心异步日志引擎使用的 {@link AccessLogSettings} 并执行参数校验。 */
    public AccessLogSettings toCoreSettings() {
        return AccessLogSettings.builder()
                .sinkType(AccessLogSettings.SinkType.parse(sink))
                .filePath(filePath)
                .maxFileSizeMb(maxFileSizeMb)
                .maxBackups(maxBackups)
                .httpEndpoint(httpEndpoint)
                .alwaysLogErrors(alwaysLogErrors)
                .slowThresholdMs(slowThresholdMs)
                .sampleRate(sampleRate)
                .maxQueueSize(maxQueueSize)
                .batchSize(batchSize)
                .flushIntervalMs(flushIntervalMs)
                .includeHeaders(includeHeaders)
                .redactHeaders(redactHeaders)
                .build();
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip();
    }

    private static boolean sysBool(String key, boolean fallback) {
        String raw = System.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : Boolean.parseBoolean(raw.strip());
    }

    private static String sysStr(String key, String fallback) {
        String raw = System.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : raw.strip();
    }

    private static int sysInt(String key, int fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("系统属性 " + key + " 必须为整数: " + raw, ex);
        }
    }

    private static long sysLong(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("系统属性 " + key + " 必须为长整数: " + raw, ex);
        }
    }

    private static double sysDouble(String key, double fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("系统属性 " + key + " 必须为数值: " + raw, ex);
        }
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }
}
