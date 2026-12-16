package com.rover.gateway.core.plugin.ext;

import com.rover.common.constants.HttpConstants;
import java.util.List;
import java.util.Map;

/**
 * 外部多语言 Runner 返回的 {@code RESP_CALL} 响应模型（已完成合法性与 HTTP 帧头安全校验）。
 *
 * @param action            执行动作（CONTINUE 放行并应用改写 / STOP 短路回写）
 * @param setHeaders        覆盖写入的请求头（CONTINUE 生效）
 * @param addHeaders        追加写入的请求头（CONTINUE 生效）
 * @param removeHeaders     待移除的请求头名（CONTINUE 生效）
 * @param rewriteUri        改写后的转发 URI，未改写时为 {@code null}（CONTINUE 生效）
 * @param setRespHeaders    覆盖写入的响应头（CONTINUE 生效，禁止帧头）
 * @param addRespHeaders    追加写入的响应头（CONTINUE 生效，禁止帧头）
 * @param removeRespHeaders 待移除的响应头名（CONTINUE 生效，禁止帧头）
 * @param status            短路响应状态码（STOP 生效，100..599）
 * @param contentType       短路响应 Content-Type（STOP 生效）
 * @param headers           短路响应自定义响应头（STOP 生效，禁止帧头）
 * @param body              短路响应 UTF-8 正文（STOP 生效）
 */
public record ExtPluginResponse(
        Action action,
        Map<String, String> setHeaders,
        Map<String, String> addHeaders,
        List<String> removeHeaders,
        String rewriteUri,
        Map<String, String> setRespHeaders,
        Map<String, String> addRespHeaders,
        List<String> removeRespHeaders,
        int status,
        String contentType,
        Map<String, String> headers,
        String body) {

    /** 外部插件返回的处理动作。 */
    public enum Action {
        CONTINUE,
        STOP
    }

    /** 构造放行（continue）响应。 */
    public static ExtPluginResponse continueWith(
            Map<String, String> setHeaders,
            Map<String, String> addHeaders,
            List<String> removeHeaders,
            String rewriteUri,
            Map<String, String> setRespHeaders,
            Map<String, String> addRespHeaders,
            List<String> removeRespHeaders) {
        return new ExtPluginResponse(
                Action.CONTINUE,
                setHeaders == null ? Map.of() : setHeaders,
                addHeaders == null ? Map.of() : addHeaders,
                removeHeaders == null ? List.of() : removeHeaders,
                rewriteUri,
                setRespHeaders == null ? Map.of() : setRespHeaders,
                addRespHeaders == null ? Map.of() : addRespHeaders,
                removeRespHeaders == null ? List.of() : removeRespHeaders,
                0,
                null,
                Map.of(),
                "");
    }

    /** 构造短路（stop）响应。 */
    public static ExtPluginResponse stopWith(
            int status,
            String contentType,
            Map<String, String> headers,
            String body) {
        String resolvedContentType = (contentType == null || contentType.isBlank())
                ? HttpConstants.MEDIA_TYPE_JSON_UTF8
                : contentType;
        return new ExtPluginResponse(
                Action.STOP,
                Map.of(),
                Map.of(),
                List.of(),
                null,
                Map.of(),
                Map.of(),
                List.of(),
                status,
                resolvedContentType,
                headers == null ? Map.of() : headers,
                body == null ? "" : body);
    }

    public boolean isStop() {
        return action == Action.STOP;
    }
}
