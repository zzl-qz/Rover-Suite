package com.rover.gateway.core.plugin.builtin;

import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内置路由插件共享的编译期校验工具：集中处理 HTTP 状态码、头名/头值安全校验与列表参数归一化。
 */
final class BuiltinPluginSupport {

    private static final int HTTP_STATUS_MIN = 100;
    private static final int HTTP_STATUS_MAX = 599;
    private static final String HEADER_CONTENT_LENGTH = "content-length";
    private static final String HEADER_TRANSFER_ENCODING = "transfer-encoding";

    private BuiltinPluginSupport() {
    }

    /** 校验 HTTP 状态码位于 100..599 合法范围。 */
    static int validateStatus(int status, String key) {
        return Checks.inRange(
                status,
                HTTP_STATUS_MIN,
                HTTP_STATUS_MAX,
                () -> new IllegalArgumentException(
                        "配置项 '" + key + "' 必须为 100..599 之间的 HTTP 状态码: " + status));
    }

    /** 校验 HTTP 头名非空白且不包含控制字符、空白或冒号，防止响应/请求头注入。 */
    static String validateHeaderName(String name, String field) {
        String trimmed = Checks.isNotBlank(
                name,
                () -> new IllegalArgumentException("配置项 '" + field + "' 中的 HTTP 头名称不能为空"));
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F || ch == ':') {
                throw new IllegalArgumentException(
                        "配置项 '" + field + "' 中的 HTTP 头名称包含非法字符: " + trimmed);
            }
        }
        return trimmed;
    }

    /** 校验 HTTP 头值非 null 且不包含 CR/LF/NUL 字符，防止头注入攻击。 */
    static String validateHeaderValue(String value, String field) {
        Checks.isNotNull(value, () -> new IllegalArgumentException("配置项 '" + field + "' 的 HTTP 头值不能为 null"));
        Checks.isTrue(
                !containsLineBreakOrNull(value),
                () -> new IllegalArgumentException("配置项 '" + field + "' 的 HTTP 头值不能包含换行或空字符"));
        return value;
    }

    /** 拒绝改写 HTTP 帧定界头（Content-Length / Transfer-Encoding），避免响应走私或帧损坏。 */
    static void rejectFramingHeader(String headerName) {
        String lower = headerName.toLowerCase(Locale.ROOT);
        if (HEADER_CONTENT_LENGTH.equals(lower) || HEADER_TRANSFER_ENCODING.equals(lower)) {
            throw new IllegalArgumentException("不允许通过插件改写 HTTP 帧头: " + headerName);
        }
    }

    /** 检查运行时输入值是否包含 CR/LF/NUL，防止将外部输入回写进响应头时触发 CRLF 注入。 */
    static boolean containsLineBreakOrNull(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                return true;
            }
        }
        return false;
    }

    /** 读取兼容字符串（逗号分隔）与字符串列表的字段，返回去空白后的非空元素列表。 */
    static List<String> stringOrList(Map<String, Object> config, String key) {
        if (config == null || !config.containsKey(key) || config.get(key) == null) {
            return List.of();
        }
        Object raw = config.get(key);
        if (raw instanceof String text) {
            if (text.isBlank()) {
                return List.of();
            }
            String[] parts = text.split(",");
            List<String> result = new ArrayList<>(parts.length);
            for (String part : parts) {
                String trimmed = part.strip();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return List.copyOf(result);
        }
        if (raw instanceof Collection<?> items) {
            List<String> result = new ArrayList<>(items.size());
            for (Object item : items) {
                if (!(item instanceof String text)) {
                    throw new IllegalArgumentException("配置项 '" + key + "' 的元素必须全部为字符串");
                }
                String trimmed = text.strip();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return List.copyOf(result);
        }
        throw new IllegalArgumentException("配置项 '" + key + "' 必须为字符串或字符串列表");
    }

    /** 读取逗号拼接的头部值，兼容直接传字符串或字符串列表。 */
    static String joinedHeaderList(Map<String, Object> config, String key, String defaultValue) {
        if (config == null || !config.containsKey(key) || config.get(key) == null) {
            return defaultValue;
        }
        Object raw = config.get(key);
        if (raw instanceof String text) {
            String trimmed = Checks.isNotBlank(
                    text,
                    () -> new IllegalArgumentException("配置项 '" + key + "' 不能为空白字符串"));
            return validateHeaderValue(trimmed, key);
        }
        List<String> items = stringOrList(config, key);
        Checks.isTrue(!items.isEmpty(), () -> new IllegalArgumentException("配置项 '" + key + "' 不能为空"));
        String joined = String.join(",", items);
        return validateHeaderValue(joined, key);
    }
}
