package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.logging.AccessLogRecord;
import com.rover.gateway.core.logging.AccessLogSettings;
import com.rover.gateway.core.logging.AccessLogSink;
import com.rover.gateway.core.logging.AsyncAccessLogWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 内置异步无锁结构化访问日志路由插件（{@code access-log}）：
 * 支持路由级热配置采样策略、敏感头脱敏清单与输出目标（stdout / 滚动文件 / HTTP & OTLP Logs），
 * 在热路径仅做无锁 MPSC 入队，{@link RoutePlugin#close()} 时排空全部剩余日志并回收后台线程。
 */
public final class AccessLogPluginFactory implements RoutePluginFactory {

    public static final String NAME = "access-log";
    public static final int DEFAULT_PRIORITY = 10;

    private static final String KEY_SINK = "sink";
    private static final String KEY_FILE_PATH = "filePath";
    private static final String KEY_MAX_FILE_SIZE_MB = "maxFileSizeMb";
    private static final String KEY_MAX_FILE_SIZE_BYTES = "maxFileSizeBytes";
    private static final String KEY_MAX_BACKUPS = "maxBackups";
    private static final String KEY_HTTP_ENDPOINT = "httpEndpoint";
    private static final String KEY_ENDPOINT = "endpoint";
    private static final String KEY_HTTP_TIMEOUT_MS = "httpTimeoutMs";
    private static final String KEY_TIMEOUT_MS = "timeoutMs";
    private static final String KEY_HTTP_HEADERS = "httpHeaders";
    private static final String KEY_HEADERS = "headers";
    private static final String KEY_FORMAT = "format";
    private static final String KEY_BATCH_SIZE = "batchSize";
    private static final String KEY_FLUSH_INTERVAL_MS = "flushIntervalMs";
    private static final String KEY_MAX_QUEUE_SIZE = "maxQueueSize";
    private static final String KEY_ALWAYS_LOG_ERRORS = "alwaysLogErrors";
    private static final String KEY_SLOW_THRESHOLD_MS = "slowThresholdMs";
    private static final String KEY_SAMPLE_RATE = "sampleRate";
    private static final String KEY_INCLUDE_HEADERS = "includeHeaders";
    private static final String KEY_REDACT_HEADERS = "redactHeaders";
    private static final String KEY_INCLUDE_DEFAULT_REDACTIONS = "includeDefaultRedactions";
    private static final String KEY_REDACTED_VALUE = "redactedValue";

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final int DEFAULT_OK_STATUS = 200;
    private static final int DEFAULT_ERROR_STATUS = 500;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "异步无锁结构化 JSON 访问日志插件，支持采样策略、敏感头脱敏与 stdout/file/http 批量刷盘",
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
        AccessLogSettings settings = parseSettings(config);
        return new AccessLogPlugin(settings, new AsyncAccessLogWriter(settings));
    }

    /** 便于测试注入自定义 {@link AccessLogSink} 构造插件实例。 */
    static AccessLogPlugin createWithSink(Map<String, Object> config, AccessLogSink customSink) {
        AccessLogSettings settings = parseSettings(config);
        return new AccessLogPlugin(settings, new AsyncAccessLogWriter(settings, customSink));
    }

    static AccessLogSettings parseSettings(Map<String, Object> rawConfig) {
        Map<String, Object> config = rawConfig == null ? Map.of() : rawConfig;
        AccessLogSettings.SinkType sinkType = AccessLogSettings.SinkType.parse(
                PluginConfigReader.string(config, KEY_SINK, null));

        String httpEndpoint = PluginConfigReader.string(config, KEY_HTTP_ENDPOINT, null);
        if (httpEndpoint == null) {
            httpEndpoint = PluginConfigReader.string(config, KEY_ENDPOINT, null);
        }
        int httpTimeoutMs = config.containsKey(KEY_HTTP_TIMEOUT_MS)
                ? PluginConfigReader.intValue(config, KEY_HTTP_TIMEOUT_MS, AccessLogSettings.DEFAULT_HTTP_TIMEOUT_MS)
                : PluginConfigReader.intValue(config, KEY_TIMEOUT_MS, AccessLogSettings.DEFAULT_HTTP_TIMEOUT_MS);
        Map<String, String> httpHeaders = config.containsKey(KEY_HTTP_HEADERS)
                ? PluginConfigReader.stringMap(config, KEY_HTTP_HEADERS)
                : PluginConfigReader.stringMap(config, KEY_HEADERS);
        validateHttpHeaders(httpHeaders);

        AccessLogSettings.HttpPayloadFormat format = AccessLogSettings.HttpPayloadFormat.parse(
                PluginConfigReader.string(config, KEY_FORMAT, null),
                httpEndpoint);

        List<String> includeHeaders = BuiltinPluginSupport.stringOrList(config, KEY_INCLUDE_HEADERS);
        List<String> redactHeaders = BuiltinPluginSupport.stringOrList(config, KEY_REDACT_HEADERS);

        AccessLogSettings.Builder builder = AccessLogSettings.builder()
                .sinkType(sinkType)
                .filePath(PluginConfigReader.string(config, KEY_FILE_PATH, null))
                .maxFileSizeMb(PluginConfigReader.intValue(
                        config, KEY_MAX_FILE_SIZE_MB, AccessLogSettings.DEFAULT_MAX_FILE_SIZE_MB))
                .maxBackups(PluginConfigReader.intValue(
                        config, KEY_MAX_BACKUPS, AccessLogSettings.DEFAULT_MAX_BACKUPS))
                .httpEndpoint(httpEndpoint)
                .httpTimeoutMs(httpTimeoutMs)
                .httpHeaders(httpHeaders)
                .httpFormat(format)
                .batchSize(PluginConfigReader.intValue(
                        config, KEY_BATCH_SIZE, AccessLogSettings.DEFAULT_BATCH_SIZE))
                .flushIntervalMs(PluginConfigReader.intValue(
                        config, KEY_FLUSH_INTERVAL_MS, AccessLogSettings.DEFAULT_FLUSH_INTERVAL_MS))
                .maxQueueSize(PluginConfigReader.intValue(
                        config, KEY_MAX_QUEUE_SIZE, AccessLogSettings.DEFAULT_MAX_QUEUE_SIZE))
                .alwaysLogErrors(PluginConfigReader.boolValue(
                        config, KEY_ALWAYS_LOG_ERRORS, AccessLogSettings.DEFAULT_ALWAYS_LOG_ERRORS))
                .slowThresholdMs(PluginConfigReader.longValue(
                        config, KEY_SLOW_THRESHOLD_MS, AccessLogSettings.DEFAULT_SLOW_THRESHOLD_MS))
                .sampleRate(PluginConfigReader.doubleValue(
                        config, KEY_SAMPLE_RATE, AccessLogSettings.DEFAULT_SAMPLE_RATE))
                .includeHeaders(includeHeaders)
                .redactHeaders(redactHeaders)
                .includeDefaultRedactions(PluginConfigReader.boolValue(
                        config, KEY_INCLUDE_DEFAULT_REDACTIONS, true))
                .redactedValue(PluginConfigReader.string(
                        config, KEY_REDACTED_VALUE, AccessLogSettings.DEFAULT_REDACTED_VALUE));

        if (config.containsKey(KEY_MAX_FILE_SIZE_BYTES) && config.get(KEY_MAX_FILE_SIZE_BYTES) != null) {
            builder.maxFileSizeBytes(PluginConfigReader.longValue(
                    config, KEY_MAX_FILE_SIZE_BYTES, AccessLogSettings.MIN_MAX_FILE_SIZE_BYTES));
        }
        return builder.build();
    }

    private static void validateHttpHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            BuiltinPluginSupport.validateHeaderName(entry.getKey(), KEY_HTTP_HEADERS);
            BuiltinPluginSupport.validateHeaderValue(entry.getValue(), KEY_HTTP_HEADERS);
        }
    }

    static final class AccessLogPlugin implements RoutePlugin {

        private final AccessLogSettings settings;
        private final AsyncAccessLogWriter writer;

        AccessLogPlugin(AccessLogSettings settings, AsyncAccessLogWriter writer) {
            this.settings = settings;
            this.writer = writer;
        }

        @Override
        public CompletableFuture<Void> execute(RequestContext context, FilterChain chain) {
            long startNanos = context instanceof GatewayRequestContext gw
                    ? gw.getStartNanos()
                    : System.nanoTime();
            return chain.doFilter(context).whenComplete((ignored, err) -> {
                long latencyMs = resolveLatencyMillis(context, startNanos);
                int status = resolveStatus(context, err);
                if (!settings.shouldSample(status, latencyMs)) {
                    return;
                }
                AccessLogRecord record = AccessLogRecord.fromContext(context, settings, status, latencyMs);
                writer.offer(record);
            });
        }

        @Override
        public void close() {
            writer.close();
        }

        AsyncAccessLogWriter writer() {
            return writer;
        }

        AccessLogSettings settings() {
            return settings;
        }

        private static long resolveLatencyMillis(RequestContext context, long startNanos) {
            if (context instanceof GatewayRequestContext gw) {
                return gw.metricsLatencyMillis();
            }
            return Math.max(0L, (System.nanoTime() - startNanos) / NANOS_PER_MILLI);
        }

        private static int resolveStatus(RequestContext context, Throwable err) {
            if (context instanceof GatewayRequestContext gw && gw.getStatusCode() != null) {
                return gw.getStatusCode();
            }
            return err != null ? DEFAULT_ERROR_STATUS : DEFAULT_OK_STATUS;
        }
    }
}
