package com.rover.gateway.core.manage;

import com.rover.common.constants.ManageApiPaths;
import com.rover.common.util.Checks;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 管理 API 共用的请求体、查询参数与严格数值解析工具。 */
final class ManageRequestSupport {

    private ManageRequestSupport() {
    }

    static String bodyOf(FullHttpRequest request) {
        return request.content().toString(StandardCharsets.UTF_8);
    }

    /** 取 query 参数第一个值。 */
    static String firstQuery(QueryStringDecoder decoder, String name) {
        List<String> values = decoder.parameters().get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.get(0);
    }

    /** null 安全转去空白字符串。 */
    static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    static String operationId(Map<String, Object> body) {
        return text(body.get(ManageApiPaths.PARAM_OPERATION_ID));
    }

    /** 写路径必须显式带期望版本，否则无从判断「我看到的是不是最新的」。 */
    static int requiredRevision(Map<String, Object> body) {
        Object value = Checks.isNotNull(
                body.get(ManageApiPaths.PARAM_REVISION),
                () -> new IllegalArgumentException("缺少 revision：请先 GET /_manage/routes 取当前版本"));
        return intValue(value);
    }

    static int requiredRevision(String raw) {
        Checks.isNotBlank(raw,
                () -> new IllegalArgumentException("缺少 revision：请先 GET /_manage/routes 取当前版本"));
        return intValue(raw);
    }

    /** 写入参数必须为精确整数；不能把缺失/非法输入变成合法的停流权重 0。 */
    static int intValue(Object value) {
        try {
            return new BigDecimal(text(value)).intValueExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new IllegalArgumentException("需要 32 位精确整数: " + text(value));
        }
    }

    static long longValue(Object value) {
        try {
            return new BigDecimal(text(value)).longValueExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new IllegalArgumentException("需要精确长整数");
        }
    }
}
