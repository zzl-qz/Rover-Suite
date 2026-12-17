package com.rover.gateway.core.logging;

import com.rover.common.constants.HttpConstants;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HTTP 批量日志收集器输出目标：支持紧凑 NDJSON（{@code application/x-ndjson}）与标准 OTLP/HTTP Logs JSON。
 */
public final class HttpAccessLogSink implements AccessLogSink {

    private static final String MEDIA_TYPE_NDJSON = "application/x-ndjson";
    private static final String SCOPE_NAME = "rover-gateway-core";
    private static final String SCOPE_VERSION = "1.0.0";
    private static final String SERVICE_NAME = "rover-gateway";
    private static final int HTTP_SUCCESS_MIN = 200;
    private static final int HTTP_SUCCESS_MAX_EXCLUSIVE = 300;
    private static final int HTTP_ERROR_STATUS = 400;
    private static final int HTTP_SERVER_ERROR_STATUS = 500;
    private static final int SEVERITY_INFO = 9;
    private static final int SEVERITY_WARN = 13;
    private static final int SEVERITY_ERROR = 17;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final URI endpointUri;
    private final Duration timeout;
    private final Map<String, String> headers;
    private final AccessLogSettings.HttpPayloadFormat format;
    private final HttpClient httpClient;

    public HttpAccessLogSink(
            String endpoint,
            int timeoutMs,
            Map<String, String> headers,
            AccessLogSettings.HttpPayloadFormat format) {
        this(endpoint, timeoutMs, headers, format, null);
    }

    public HttpAccessLogSink(
            String endpoint,
            int timeoutMs,
            Map<String, String> headers,
            AccessLogSettings.HttpPayloadFormat format,
            HttpClient customClient) {
        String trimmed = Checks.isNotBlank(endpoint, () -> new IllegalArgumentException("httpEndpoint 不能为空"));
        this.endpointUri = URI.create(trimmed);
        this.timeout = Duration.ofMillis(timeoutMs);
        this.headers = headers == null ? Map.of() : Map.copyOf(headers);
        this.format = format == null ? AccessLogSettings.HttpPayloadFormat.NDJSON : format;
        this.httpClient = customClient != null
                ? customClient
                : HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(this.timeout)
                        .build();
    }

    @Override
    public void writeBatch(List<AccessLogRecord> batch) throws IOException {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        String contentType;
        String payload;
        if (format == AccessLogSettings.HttpPayloadFormat.OTLP) {
            contentType = HttpConstants.MEDIA_TYPE_JSON;
            payload = encodeOtlpLogsJson(batch);
        } else {
            contentType = MEDIA_TYPE_NDJSON;
            payload = encodeNdjson(batch);
        }
        if (payload.isEmpty()) {
            return;
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                .timeout(timeout)
                .header(HttpConstants.CONTENT_TYPE_HEADER, contentType)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.setHeader(entry.getKey(), entry.getValue());
        }
        try {
            HttpResponse<Void> response = httpClient.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            if (status < HTTP_SUCCESS_MIN || status >= HTTP_SUCCESS_MAX_EXCLUSIVE) {
                throw new IOException("HTTP access log sink returned non-2xx status: " + status);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP access log sink interrupted", interrupted);
        }
    }

    /** 编码为紧凑 NDJSON（每行一条结构化 JSON）。 */
    public static String encodeNdjson(List<AccessLogRecord> batch) {
        StringBuilder sb = new StringBuilder(batch.size() * 256);
        for (int i = 0; i < batch.size(); i++) {
            AccessLogRecord record = batch.get(i);
            if (record != null) {
                record.appendJsonTo(sb);
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    /** 编码为标准 OTLP/HTTP Logs JSON（{@code resourceLogs -> scopeLogs -> logRecords}）。 */
    public static String encodeOtlpLogsJson(List<AccessLogRecord> batch) {
        List<Map<String, Object>> logRecords = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            AccessLogRecord record = batch.get(i);
            if (record != null) {
                logRecords.add(toOtlpLogRecord(record));
            }
        }
        Map<String, Object> resource = Map.of(
                "attributes", List.of(stringAttribute("service.name", SERVICE_NAME)));
        Map<String, Object> scope = Map.of("name", SCOPE_NAME, "version", SCOPE_VERSION);
        Map<String, Object> scopeLog = new LinkedHashMap<>();
        scopeLog.put("scope", scope);
        scopeLog.put("logRecords", logRecords);
        Map<String, Object> resourceLog = new LinkedHashMap<>();
        resourceLog.put("resource", resource);
        resourceLog.put("scopeLogs", List.of(scopeLog));
        return JsonCodec.toJson(Map.of("resourceLogs", List.of(resourceLog)));
    }

    private static Map<String, Object> toOtlpLogRecord(AccessLogRecord record) {
        long timeUnixNano = Math.max(0L, record.timestampMillis()) * NANOS_PER_MILLI;
        int severityNumber = record.status() >= HTTP_SERVER_ERROR_STATUS
                ? SEVERITY_ERROR
                : (record.status() >= HTTP_ERROR_STATUS ? SEVERITY_WARN : SEVERITY_INFO);
        String severityText = record.status() >= HTTP_SERVER_ERROR_STATUS
                ? "ERROR"
                : (record.status() >= HTTP_ERROR_STATUS ? "WARN" : "INFO");

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("timeUnixNano", Long.toString(timeUnixNano));
        entry.put("severityNumber", severityNumber);
        entry.put("severityText", severityText);
        if (!record.traceId().isEmpty()) {
            entry.put("traceId", record.traceId());
        }
        entry.put("body", Map.of("stringValue", record.toJsonLine()));
        entry.put("attributes", buildOtlpAttributes(record));
        return entry;
    }

    private static List<Map<String, Object>> buildOtlpAttributes(AccessLogRecord record) {
        List<Map<String, Object>> attrs = new ArrayList<>();
        attrs.add(stringAttribute("http.request.method", record.method()));
        attrs.add(stringAttribute("url.path", record.path()));
        attrs.add(intAttribute("http.response.status_code", record.status()));
        attrs.add(intAttribute("rover.latency_ms", record.latencyMs()));
        if (!record.routeId().isEmpty()) {
            attrs.add(stringAttribute("rover.route.id", record.routeId()));
        }
        if (!record.requestId().isEmpty()) {
            attrs.add(stringAttribute("rover.request.id", record.requestId()));
        }
        if (!record.clientIp().isEmpty()) {
            attrs.add(stringAttribute("client.address", record.clientIp()));
        }
        if (!record.upstream().isEmpty()) {
            attrs.add(stringAttribute("rover.upstream", record.upstream()));
        }
        attrs.add(stringAttribute("rover.response.origin", record.responseOrigin()));
        return attrs;
    }

    private static Map<String, Object> stringAttribute(String key, String value) {
        return Map.of("key", key, "value", Map.of("stringValue", value));
    }

    private static Map<String, Object> intAttribute(String key, long value) {
        return Map.of("key", key, "value", Map.of("intValue", Long.toString(value)));
    }
}
