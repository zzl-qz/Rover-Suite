package com.rover.gateway.core.logging;

import com.rover.common.constants.HttpConstants;
import com.rover.common.spi.filter.RequestContext;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteConfig;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 不可变结构化访问日志记录：在热路径仅做轻量字段快照，紧凑单行 JSON 序列化延迟到后台刷盘线程执行。
 */
public record AccessLogRecord(
        long timestampMillis,
        String requestId,
        String traceId,
        String routeId,
        String method,
        String path,
        int status,
        long latencyMs,
        String clientIp,
        String upstream,
        String responseOrigin,
        Map<String, String> headers) {

    private static final int INITIAL_JSON_CAPACITY = 256;
    private static final int JSON_CONTROL_CHAR_BOUNDARY = 0x20;
    private static final String EMPTY_FIELD = "";
    private static final String UNKNOWN_ORIGIN = "UNKNOWN";
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    public AccessLogRecord {
        requestId = safeString(requestId);
        traceId = safeString(traceId);
        routeId = safeString(routeId);
        method = safeString(method);
        path = safeString(path);
        clientIp = safeString(clientIp);
        upstream = safeString(upstream);
        responseOrigin = responseOrigin == null || responseOrigin.isBlank() ? UNKNOWN_ORIGIN : responseOrigin;
        headers = headers == null || headers.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /** 从请求上下文提取结构化访问日志快照，并按配置对敏感头执行脱敏。 */
    public static AccessLogRecord fromContext(
            RequestContext context,
            AccessLogSettings settings,
            int status,
            long latencyMs) {
        long nowMillis = System.currentTimeMillis();
        String requestId = safeString(context.requestHeader(HttpConstants.REQUEST_ID_HEADER));
        String method = safeString(context.requestMethod());
        String path = safeString(context.requestPath());
        String clientIp = safeString(context.clientIp());
        String traceId = EMPTY_FIELD;
        String routeId = EMPTY_FIELD;
        String upstream = EMPTY_FIELD;
        String responseOrigin = UNKNOWN_ORIGIN;

        if (context instanceof GatewayRequestContext gatewayContext) {
            traceId = safeString(gatewayContext.traceId());
            RouteConfig route = gatewayContext.getRoute();
            if (route != null) {
                routeId = safeString(route.getId());
            }
            if (gatewayContext.getUpstreamHostPort() != null && !gatewayContext.getUpstreamHostPort().isBlank()) {
                upstream = gatewayContext.getUpstreamHostPort();
            } else if (gatewayContext.getTargetUrl() != null && !gatewayContext.getTargetUrl().isBlank()) {
                upstream = safeString(HttpProxyClient.redactTargetUrl(gatewayContext.getTargetUrl()));
            }
            if (gatewayContext.getResponseOrigin() != null && !gatewayContext.getResponseOrigin().isBlank()) {
                responseOrigin = gatewayContext.getResponseOrigin();
            }
        } else {
            traceId = safeString(context.requestHeader(HttpConstants.TRACE_ID_HEADER));
        }

        Map<String, String> capturedHeaders = extractHeaders(context, settings);
        return new AccessLogRecord(
                nowMillis,
                requestId,
                traceId,
                routeId,
                method,
                path,
                status,
                Math.max(0L, latencyMs),
                clientIp,
                upstream,
                responseOrigin,
                capturedHeaders);
    }

    /** 序列化为紧凑单行 RFC 8259 JSON（不含换行符），由后台刷盘线程调用以保证 EventLoop 零序列化开销。 */
    public String toJsonLine() {
        StringBuilder sb = new StringBuilder(INITIAL_JSON_CAPACITY);
        appendJsonTo(sb);
        return sb.toString();
    }

    /** 直接向复用缓冲区写入紧凑单行 JSON，减少批量刷盘时的临时字符串分配。 */
    public void appendJsonTo(StringBuilder sb) {
        sb.append("{\"timestamp\":\"");
        sb.append(Instant.ofEpochMilli(timestampMillis).toString());
        sb.append("\",\"requestId\":");
        appendJsonString(sb, requestId);
        sb.append(",\"traceId\":");
        appendJsonString(sb, traceId);
        sb.append(",\"routeId\":");
        appendJsonString(sb, routeId);
        sb.append(",\"method\":");
        appendJsonString(sb, method);
        sb.append(",\"path\":");
        appendJsonString(sb, path);
        sb.append(",\"status\":");
        sb.append(status);
        sb.append(",\"latencyMs\":");
        sb.append(latencyMs);
        sb.append(",\"clientIp\":");
        appendJsonString(sb, clientIp);
        sb.append(",\"upstream\":");
        appendJsonString(sb, upstream);
        sb.append(",\"responseOrigin\":");
        appendJsonString(sb, responseOrigin);
        if (!headers.isEmpty()) {
            sb.append(",\"headers\":{");
            boolean first = true;
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJsonString(sb, entry.getKey());
                sb.append(':');
                appendJsonString(sb, entry.getValue());
            }
            sb.append('}');
        }
        sb.append('}');
    }

    private static Map<String, String> extractHeaders(RequestContext context, AccessLogSettings settings) {
        if (settings == null || settings.includeHeaders().isEmpty()) {
            return Map.of();
        }
        List<String> includeHeaders = settings.includeHeaders();
        Map<String, String> captured = null;
        for (int i = 0; i < includeHeaders.size(); i++) {
            String headerName = includeHeaders.get(i);
            String value = context.requestHeader(headerName);
            if (value == null) {
                continue;
            }
            if (captured == null) {
                captured = new LinkedHashMap<>(includeHeaders.size());
            }
            String finalValue = settings.shouldRedactHeader(headerName)
                    ? settings.redactedValue()
                    : value;
            captured.put(headerName, finalValue);
        }
        return captured == null ? Map.of() : captured;
    }

    private static String safeString(String value) {
        return value == null ? EMPTY_FIELD : value;
    }

    static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            int len = value.length();
            for (int i = 0; i < len; i++) {
                char ch = value.charAt(i);
                switch (ch) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (ch < JSON_CONTROL_CHAR_BOUNDARY) {
                            sb.append("\\u00");
                            sb.append(HEX_DIGITS[(ch >> 4) & 0x0F]);
                            sb.append(HEX_DIGITS[ch & 0x0F]);
                        } else {
                            sb.append(ch);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }
}
