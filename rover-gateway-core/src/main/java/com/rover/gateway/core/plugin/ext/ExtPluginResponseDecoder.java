package com.rover.gateway.core.plugin.ext;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.rover.common.constants.HttpConstants;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RVRP v1 响应与错误帧流式解码器：基于 Jackson {@link JsonParser} 原位消费 Netty {@link ByteBuf}
 * 或字节数组切片（零 {@code JsonNode} DOM 分配），并强制校验 HTTP 状态码、头合法性与帧头安全。
 */
final class ExtPluginResponseDecoder {

    private static final int HTTP_STATUS_MIN = 100;
    private static final int HTTP_STATUS_MAX = 599;
    private static final int DEFAULT_STOP_STATUS = 403;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;
    private static final String HEADER_CONTENT_LENGTH = "content-length";
    private static final String HEADER_TRANSFER_ENCODING = "transfer-encoding";

    private ExtPluginResponseDecoder() {
    }

    static ExtPluginResponse decodeResponse(JsonFactory jsonFactory, ByteBuf payloadBuf)
            throws ExtPluginProtocolException {
        if (payloadBuf == null || !payloadBuf.isReadable()) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        if (payloadBuf.hasArray()) {
            return decodeResponse(
                    jsonFactory,
                    payloadBuf.array(),
                    payloadBuf.arrayOffset() + payloadBuf.readerIndex(),
                    payloadBuf.readableBytes());
        }
        try (JsonParser parser = jsonFactory.createParser(
                (InputStream) new ByteBufInputStream(payloadBuf, payloadBuf.readableBytes(), false))) {
            return decodeResponseFromParser(parser);
        } catch (ExtPluginProtocolException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("解析 RESP_CALL JSON 失败", ex);
        }
    }

    static ExtPluginResponse decodeResponse(JsonFactory jsonFactory, byte[] payload, int offset, int length)
            throws ExtPluginProtocolException {
        if (payload == null || length <= 0 || offset < 0 || offset + length > payload.length) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        try (JsonParser parser = jsonFactory.createParser(payload, offset, length)) {
            return decodeResponseFromParser(parser);
        } catch (ExtPluginProtocolException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("解析 RESP_CALL JSON 失败", ex);
        }
    }

    static String decodeErrorMessage(JsonFactory jsonFactory, ByteBuf payloadBuf) {
        if (payloadBuf == null || !payloadBuf.isReadable()) {
            return "External plugin runner returned an empty error frame";
        }
        if (payloadBuf.hasArray()) {
            return decodeErrorMessage(
                    jsonFactory,
                    payloadBuf.array(),
                    payloadBuf.arrayOffset() + payloadBuf.readerIndex(),
                    payloadBuf.readableBytes());
        }
        int start = payloadBuf.readerIndex();
        int len = payloadBuf.readableBytes();
        try (JsonParser parser = jsonFactory.createParser(
                (InputStream) new ByteBufInputStream(payloadBuf, len, false))) {
            String extracted = extractErrorFromParser(parser);
            if (extracted != null) {
                return extracted;
            }
        } catch (IOException ignored) {
            // 非 JSON 载荷直接按 UTF-8 文本展示
        }
        return truncate(payloadBuf.toString(start, len, StandardCharsets.UTF_8));
    }

    static String decodeErrorMessage(JsonFactory jsonFactory, byte[] payload, int offset, int length) {
        if (payload == null || length <= 0 || offset < 0 || offset + length > payload.length) {
            return "External plugin runner returned an empty error frame";
        }
        try (JsonParser parser = jsonFactory.createParser(payload, offset, length)) {
            String extracted = extractErrorFromParser(parser);
            if (extracted != null) {
                return extracted;
            }
        } catch (IOException ignored) {
            // 非 JSON 载荷直接按 UTF-8 文本展示
        }
        return truncate(new String(payload, offset, length, StandardCharsets.UTF_8));
    }

    static String validateHeaderName(String name, String field) throws ExtPluginProtocolException {
        if (name == null || name.isBlank()) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 包含空 HTTP 头名称");
        }
        String trimmed = name.strip();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F || ch == ':') {
                throw new ExtPluginProtocolException(
                        "RESP_CALL 字段 '" + field + "' 包含非法 HTTP 头名称: " + trimmed);
            }
        }
        return trimmed;
    }

    static String validateHeaderValue(String value, String field) throws ExtPluginProtocolException {
        if (value == null || containsLineBreakOrNull(value)) {
            throw new ExtPluginProtocolException(
                    "RESP_CALL 字段 '" + field + "' 包含非法 HTTP 头值（含 CR/LF/NUL）");
        }
        return value;
    }

    static void rejectFramingHeader(String headerName, String field) throws ExtPluginProtocolException {
        String lower = headerName.toLowerCase(Locale.ROOT);
        if (HEADER_CONTENT_LENGTH.equals(lower) || HEADER_TRANSFER_ENCODING.equals(lower)) {
            throw new ExtPluginProtocolException(
                    "禁止外部插件通过 '" + field + "' 改写 HTTP 帧头: " + headerName);
        }
    }

    private static ExtPluginResponse decodeResponseFromParser(JsonParser parser) throws IOException {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            throw new ExtPluginProtocolException("RESP_CALL 顶层必须为 JSON 对象");
        }
        String action = null;
        boolean actionSeen = false;
        boolean actionInvalid = false;

        Map<String, String> setHeaders = Map.of();
        Map<String, String> addHeaders = Map.of();
        List<String> removeHeaders = List.of();
        String rewriteUri = null;
        Map<String, String> setRespHeaders = Map.of();
        Map<String, String> addRespHeaders = Map.of();
        List<String> removeRespHeaders = List.of();

        int status = DEFAULT_STOP_STATUS;
        String contentType = HttpConstants.MEDIA_TYPE_JSON_UTF8;
        Map<String, String> headers = Map.of();
        String body = "";

        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String fieldName = parser.currentName();
            JsonToken valueToken = parser.nextToken();
            switch (fieldName) {
                case "action" -> {
                    actionSeen = true;
                    if (valueToken == JsonToken.VALUE_STRING) {
                        action = parser.getText().strip().toLowerCase(Locale.ROOT);
                        actionInvalid = false;
                    } else {
                        action = null;
                        actionInvalid = true;
                        parser.skipChildren();
                    }
                }
                case "setHeaders" -> setHeaders = readHeaderMap(parser, valueToken, "setHeaders", false);
                case "addHeaders" -> addHeaders = readHeaderMap(parser, valueToken, "addHeaders", false);
                case "removeHeaders" -> removeHeaders = readHeaderNameList(parser, valueToken, "removeHeaders", false);
                case "rewriteUri" -> rewriteUri = readRewriteUri(parser, valueToken);
                case "setRespHeaders" -> setRespHeaders = readHeaderMap(parser, valueToken, "setRespHeaders", true);
                case "addRespHeaders" -> addRespHeaders = readHeaderMap(parser, valueToken, "addRespHeaders", true);
                case "removeRespHeaders" -> removeRespHeaders =
                        readHeaderNameList(parser, valueToken, "removeRespHeaders", true);
                case "status" -> status = readStopStatus(parser, valueToken);
                case "contentType" -> contentType = readStopContentType(parser, valueToken);
                case "headers" -> headers = readHeaderMap(parser, valueToken, "headers", true);
                case "body" -> body = readStopBody(parser, valueToken);
                default -> parser.skipChildren();
            }
        }
        if (parser.currentToken() != JsonToken.END_OBJECT) {
            throw new ExtPluginProtocolException("解析 RESP_CALL JSON 失败");
        }
        if (!actionSeen || actionInvalid || action == null) {
            throw new ExtPluginProtocolException("RESP_CALL 缺少字符串字段 'action'");
        }
        if ("continue".equals(action)) {
            return ExtPluginResponse.continueWith(
                    setHeaders,
                    addHeaders,
                    removeHeaders,
                    rewriteUri,
                    setRespHeaders,
                    addRespHeaders,
                    removeRespHeaders);
        }
        if ("stop".equals(action)) {
            return ExtPluginResponse.stopWith(status, contentType, headers, body);
        }
        throw new ExtPluginProtocolException("RESP_CALL 包含未知 action: " + action);
    }

    private static String extractErrorFromParser(JsonParser parser) throws IOException {
        if (parser.nextToken() == JsonToken.START_OBJECT) {
            String message = null;
            String error = null;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                if ("message".equals(field) && token == JsonToken.VALUE_STRING) {
                    String text = parser.getText();
                    if (!text.isBlank()) {
                        message = text;
                    }
                } else if ("error".equals(field) && token == JsonToken.VALUE_STRING) {
                    String text = parser.getText();
                    if (!text.isBlank()) {
                        error = text;
                    }
                } else {
                    parser.skipChildren();
                }
            }
            if (message != null) {
                return truncate(message);
            }
            if (error != null) {
                return truncate(error);
            }
        }
        return null;
    }

    private static int readStopStatus(JsonParser parser, JsonToken token) throws IOException {
        if (token == JsonToken.VALUE_NULL) {
            return DEFAULT_STOP_STATUS;
        }
        if (token != JsonToken.VALUE_NUMBER_INT) {
            throw new ExtPluginProtocolException("RESP_CALL(stop) 的 status 必须为整数");
        }
        long raw = parser.getLongValue();
        if (raw < HTTP_STATUS_MIN || raw > HTTP_STATUS_MAX) {
            throw new ExtPluginProtocolException("RESP_CALL(stop) 的 status 必须在 100..599 之间: " + raw);
        }
        return (int) raw;
    }

    private static String readStopContentType(JsonParser parser, JsonToken token) throws IOException {
        if (token == JsonToken.VALUE_NULL) {
            return HttpConstants.MEDIA_TYPE_JSON_UTF8;
        }
        if (token != JsonToken.VALUE_STRING) {
            throw new ExtPluginProtocolException("RESP_CALL(stop) 的 contentType 必须为字符串");
        }
        String text = parser.getText().strip();
        if (text.isEmpty()) {
            return HttpConstants.MEDIA_TYPE_JSON_UTF8;
        }
        validateHeaderValue(text, "contentType");
        return text;
    }

    private static String readStopBody(JsonParser parser, JsonToken token) throws IOException {
        if (token == JsonToken.VALUE_NULL) {
            return "";
        }
        if (token != JsonToken.VALUE_STRING) {
            throw new ExtPluginProtocolException("RESP_CALL(stop) 的 body 必须为字符串");
        }
        return parser.getText();
    }

    private static Map<String, String> readHeaderMap(
            JsonParser parser,
            JsonToken startToken,
            String field,
            boolean rejectFraming) throws IOException {
        if (startToken == JsonToken.VALUE_NULL) {
            return Map.of();
        }
        if (startToken != JsonToken.START_OBJECT) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为 JSON 对象");
        }
        JsonToken next = parser.nextToken();
        if (next == JsonToken.END_OBJECT) {
            return Map.of();
        }
        String firstKey = readValidatedHeaderEntryName(parser, next, field, rejectFraming);
        String firstVal = readValidatedHeaderEntryValue(parser, field, firstKey);

        next = parser.nextToken();
        if (next == JsonToken.END_OBJECT) {
            return Collections.singletonMap(firstKey, firstVal);
        }
        Map<String, String> result = new LinkedHashMap<>(4);
        result.put(firstKey, firstVal);
        while (next == JsonToken.FIELD_NAME) {
            String name = readValidatedHeaderEntryName(parser, next, field, rejectFraming);
            String value = readValidatedHeaderEntryValue(parser, field, name);
            result.put(name, value);
            next = parser.nextToken();
        }
        if (next != JsonToken.END_OBJECT) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为 JSON 对象");
        }
        return Collections.unmodifiableMap(result);
    }

    private static String readValidatedHeaderEntryName(
            JsonParser parser,
            JsonToken token,
            String field,
            boolean rejectFraming) throws IOException {
        if (token != JsonToken.FIELD_NAME) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为 JSON 对象");
        }
        String name = validateHeaderName(parser.currentName(), field);
        if (rejectFraming) {
            rejectFramingHeader(name, field);
        }
        return name;
    }

    private static String readValidatedHeaderEntryValue(
            JsonParser parser,
            String field,
            String headerName) throws IOException {
        JsonToken valToken = parser.nextToken();
        if (valToken != JsonToken.VALUE_STRING) {
            throw new ExtPluginProtocolException(
                    "RESP_CALL 字段 '" + field + "." + headerName + "' 的值必须为字符串");
        }
        return validateHeaderValue(parser.getText(), field);
    }

    private static List<String> readHeaderNameList(
            JsonParser parser,
            JsonToken startToken,
            String field,
            boolean rejectFraming) throws IOException {
        if (startToken == JsonToken.VALUE_NULL) {
            return List.of();
        }
        if (startToken != JsonToken.START_ARRAY) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为字符串数组");
        }
        JsonToken item = parser.nextToken();
        if (item == JsonToken.END_ARRAY) {
            return List.of();
        }
        String first = readValidatedHeaderListItem(parser, item, field, rejectFraming);
        item = parser.nextToken();
        if (item == JsonToken.END_ARRAY) {
            return List.of(first);
        }
        List<String> result = new ArrayList<>(4);
        result.add(first);
        while (item != JsonToken.END_ARRAY) {
            result.add(readValidatedHeaderListItem(parser, item, field, rejectFraming));
            item = parser.nextToken();
        }
        return Collections.unmodifiableList(result);
    }

    private static String readValidatedHeaderListItem(
            JsonParser parser,
            JsonToken token,
            String field,
            boolean rejectFraming) throws IOException {
        if (token != JsonToken.VALUE_STRING) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 的元素必须全部为字符串");
        }
        String name = validateHeaderName(parser.getText(), field);
        if (rejectFraming) {
            rejectFramingHeader(name, field);
        }
        return name;
    }

    private static String readRewriteUri(JsonParser parser, JsonToken token) throws IOException {
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token != JsonToken.VALUE_STRING) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 'rewriteUri' 必须为字符串");
        }
        String uri = parser.getText();
        if (uri.isBlank()) {
            return null;
        }
        if (containsLineBreakOrNull(uri)) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 'rewriteUri' 不能包含换行或空字符");
        }
        return uri;
    }

    private static boolean containsLineBreakOrNull(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String text) {
        if (text.length() <= MAX_ERROR_PREVIEW_CHARS) {
            return text;
        }
        return text.substring(0, MAX_ERROR_PREVIEW_CHARS) + "...";
    }
}
