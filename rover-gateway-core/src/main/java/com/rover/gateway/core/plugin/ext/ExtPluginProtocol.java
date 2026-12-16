package com.rover.gateway.core.plugin.ext;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.constants.HttpConstants;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RVRP v1（Rover External Plugin Binary-Frame RPC Protocol）编解码与安全校验器。
 *
 * <p>帧格式（大端序，10 字节固定头 + UTF-8 JSON 载荷）：
 * <pre>
 *   [0..3]  4B magic: 'R','V','R','P'
 *   [4]     1B version: 1
 *   [5]     1B type: 1=REQ_CALL, 2=RESP_CALL, 3=PING, 4=PONG, 255=ERROR
 *   [6..9]  4B uint32 payloadLength (<= MAX_FRAME_BYTES = 1 MiB)
 *   [10..]  UTF-8 JSON payload
 * </pre>
 */
public final class ExtPluginProtocol {

    public static final byte MAGIC_0 = 'R';
    public static final byte MAGIC_1 = 'V';
    public static final byte MAGIC_2 = 'R';
    public static final byte MAGIC_3 = 'P';

    public static final int VERSION_1 = 1;
    public static final int HEADER_BYTES = 10;
    public static final int MAX_FRAME_BYTES = 1024 * 1024;

    public static final int TYPE_REQ_CALL = 1;
    public static final int TYPE_RESP_CALL = 2;
    public static final int TYPE_PING = 3;
    public static final int TYPE_PONG = 4;
    public static final int TYPE_ERROR = 255;

    public static final byte[] EMPTY_PAYLOAD = new byte[0];

    private static final int HTTP_STATUS_MIN = 100;
    private static final int HTTP_STATUS_MAX = 599;
    private static final int DEFAULT_STOP_STATUS = 403;
    private static final int MAX_ERROR_PREVIEW_CHARS = 512;
    private static final String HEADER_CONTENT_LENGTH = "content-length";
    private static final String HEADER_TRANSFER_ENCODING = "transfer-encoding";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private ExtPluginProtocol() {
    }

    /** 校验后的 10 字节 RVRP 帧头。 */
    public record FrameHeader(int type, int payloadLength) {
    }

    /** 完整解码的 RVRP 帧。 */
    public record Frame(int type, byte[] payload) {
    }

    /** 将消息类型与载荷编码为完整的大端序 RVRP v1 帧。 */
    public static ByteBuffer encodeFrame(int type, byte[] payload) throws ExtPluginProtocolException {
        if (type < 0 || type > 255) {
            throw new ExtPluginProtocolException("非法的 RVRP 消息类型: " + type);
        }
        byte[] body = payload == null ? EMPTY_PAYLOAD : payload;
        if (body.length > MAX_FRAME_BYTES) {
            throw new ExtPluginProtocolException(
                    "RVRP 发送帧载荷超限: " + body.length + " > " + MAX_FRAME_BYTES);
        }
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + body.length).order(ByteOrder.BIG_ENDIAN);
        buffer.put(MAGIC_0);
        buffer.put(MAGIC_1);
        buffer.put(MAGIC_2);
        buffer.put(MAGIC_3);
        buffer.put((byte) VERSION_1);
        buffer.put((byte) type);
        buffer.putInt(body.length);
        if (body.length > 0) {
            buffer.put(body);
        }
        buffer.flip();
        return buffer;
    }

    /**
     * 校验 10 字节帧头并在分配载荷缓冲区之前强校验 {@link #MAX_FRAME_BYTES}，防止恶意大长度触发 OOM。
     *
     * @param headerBytes 已读满 10 字节的缓冲区（position=0, limit=10）
     * @return 解析并通过安全校验的帧头
     */
    public static FrameHeader decodeHeader(ByteBuffer headerBytes) throws ExtPluginProtocolException {
        if (headerBytes == null || headerBytes.remaining() != HEADER_BYTES) {
            throw new ExtPluginProtocolException("RVRP 帧头长度不足 10 字节");
        }
        ByteBuffer bigEndian = headerBytes.duplicate().order(ByteOrder.BIG_ENDIAN);
        int base = bigEndian.position();
        if (bigEndian.get(base) != MAGIC_0
                || bigEndian.get(base + 1) != MAGIC_1
                || bigEndian.get(base + 2) != MAGIC_2
                || bigEndian.get(base + 3) != MAGIC_3) {
            throw new ExtPluginProtocolException("RVRP 帧头魔数校验失败");
        }
        int version = Byte.toUnsignedInt(bigEndian.get(base + 4));
        if (version != VERSION_1) {
            throw new ExtPluginProtocolException("不支持的 RVRP 协议版本: " + version);
        }
        int type = Byte.toUnsignedInt(bigEndian.get(base + 5));
        long unsignedLength = Integer.toUnsignedLong(bigEndian.getInt(base + 6));
        if (unsignedLength > MAX_FRAME_BYTES) {
            throw new ExtPluginProtocolException(
                    "RVRP 帧载荷长度超限（拒绝分配内存）: " + unsignedLength + " > " + MAX_FRAME_BYTES);
        }
        return new FrameHeader(type, (int) unsignedLength);
    }

    /** 将 {@link ExtPluginRequest} 序列化为 UTF-8 JSON 字节数组并校验帧大小上限。 */
    public static byte[] encodeRequest(ExtPluginRequest request) throws ExtPluginProtocolException {
        if (request == null) {
            throw new ExtPluginProtocolException("REQ_CALL 请求对象不能为 null");
        }
        try {
            byte[] encoded = MAPPER.writeValueAsBytes(request);
            if (encoded.length > MAX_FRAME_BYTES) {
                throw new ExtPluginProtocolException(
                        "REQ_CALL JSON 载荷超过单帧上限: " + encoded.length + " > " + MAX_FRAME_BYTES);
            }
            return encoded;
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("序列化 REQ_CALL 载荷失败", ex);
        }
    }

    /**
     * 解码并严格校验 Runner 返回的 {@code RESP_CALL} JSON 载荷：
     * 校验动作类型、状态码、请求/响应头合法性以及禁止改写 HTTP/1.1 帧头（Content-Length / Transfer-Encoding）。
     */
    public static ExtPluginResponse decodeResponse(byte[] payload) throws ExtPluginProtocolException {
        if (payload == null || payload.length == 0) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(payload);
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("解析 RESP_CALL JSON 失败", ex);
        }
        if (root == null || !root.isObject()) {
            throw new ExtPluginProtocolException("RESP_CALL 顶层必须为 JSON 对象");
        }
        JsonNode actionNode = root.get("action");
        if (actionNode == null || !actionNode.isTextual()) {
            throw new ExtPluginProtocolException("RESP_CALL 缺少字符串字段 'action'");
        }
        String action = actionNode.asText().strip().toLowerCase(Locale.ROOT);
        if ("continue".equals(action)) {
            return decodeContinueResponse(root);
        }
        if ("stop".equals(action)) {
            return decodeStopResponse(root);
        }
        throw new ExtPluginProtocolException("RESP_CALL 包含未知 action: " + action);
    }

    /** 提取 ERROR 帧中的错误描述（支持 JSON 的 message/error 字段或纯文本）。 */
    public static String decodeErrorMessage(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "External plugin runner returned an empty error frame";
        }
        try {
            JsonNode node = MAPPER.readTree(payload);
            if (node != null && node.isObject()) {
                JsonNode message = node.get("message");
                if (message != null && message.isTextual() && !message.asText().isBlank()) {
                    return truncate(message.asText());
                }
                JsonNode error = node.get("error");
                if (error != null && error.isTextual() && !error.asText().isBlank()) {
                    return truncate(error.asText());
                }
            }
        } catch (IOException ignored) {
            // 非 JSON 载荷直接按 UTF-8 文本展示
        }
        return truncate(new String(payload, StandardCharsets.UTF_8));
    }

    private static ExtPluginResponse decodeContinueResponse(JsonNode root) throws ExtPluginProtocolException {
        Map<String, String> setHeaders = readHeaderMap(root, "setHeaders", false);
        Map<String, String> addHeaders = readHeaderMap(root, "addHeaders", false);
        List<String> removeHeaders = readHeaderNameList(root, "removeHeaders", false);
        String rewriteUri = readRewriteUri(root.get("rewriteUri"));
        Map<String, String> setRespHeaders = readHeaderMap(root, "setRespHeaders", true);
        Map<String, String> addRespHeaders = readHeaderMap(root, "addRespHeaders", true);
        List<String> removeRespHeaders = readHeaderNameList(root, "removeRespHeaders", true);
        return ExtPluginResponse.continueWith(
                setHeaders,
                addHeaders,
                removeHeaders,
                rewriteUri,
                setRespHeaders,
                addRespHeaders,
                removeRespHeaders);
    }

    private static ExtPluginResponse decodeStopResponse(JsonNode root) throws ExtPluginProtocolException {
        int status = DEFAULT_STOP_STATUS;
        JsonNode statusNode = root.get("status");
        if (statusNode != null && !statusNode.isNull()) {
            if (!statusNode.isIntegralNumber()) {
                throw new ExtPluginProtocolException("RESP_CALL(stop) 的 status 必须为整数");
            }
            status = statusNode.asInt();
            if (status < HTTP_STATUS_MIN || status > HTTP_STATUS_MAX) {
                throw new ExtPluginProtocolException("RESP_CALL(stop) 的 status 必须在 100..599 之间: " + status);
            }
        }
        String contentType = HttpConstants.MEDIA_TYPE_JSON_UTF8;
        JsonNode contentTypeNode = root.get("contentType");
        if (contentTypeNode != null && !contentTypeNode.isNull()) {
            if (!contentTypeNode.isTextual()) {
                throw new ExtPluginProtocolException("RESP_CALL(stop) 的 contentType 必须为字符串");
            }
            String text = contentTypeNode.asText().strip();
            if (!text.isEmpty()) {
                validateHeaderValue(text, "contentType");
                contentType = text;
            }
        }
        Map<String, String> headers = readHeaderMap(root, "headers", true);
        String body = "";
        JsonNode bodyNode = root.get("body");
        if (bodyNode != null && !bodyNode.isNull()) {
            if (!bodyNode.isTextual()) {
                throw new ExtPluginProtocolException("RESP_CALL(stop) 的 body 必须为字符串");
            }
            body = bodyNode.asText();
        }
        return ExtPluginResponse.stopWith(status, contentType, headers, body);
    }

    private static Map<String, String> readHeaderMap(JsonNode root, String field, boolean rejectFraming)
            throws ExtPluginProtocolException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为 JSON 对象");
        }
        if (node.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>(node.size());
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String name = validateHeaderName(entry.getKey(), field);
            if (rejectFraming) {
                rejectFramingHeader(name, field);
            }
            JsonNode valNode = entry.getValue();
            if (valNode == null || !valNode.isTextual()) {
                throw new ExtPluginProtocolException(
                        "RESP_CALL 字段 '" + field + "." + name + "' 的值必须为字符串");
            }
            String value = validateHeaderValue(valNode.asText(), field);
            result.put(name, value);
        }
        return Collections.unmodifiableMap(result);
    }

    private static List<String> readHeaderNameList(JsonNode root, String field, boolean rejectFraming)
            throws ExtPluginProtocolException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 必须为字符串数组");
        }
        if (node.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new ExtPluginProtocolException("RESP_CALL 字段 '" + field + "' 的元素必须全部为字符串");
            }
            String name = validateHeaderName(item.asText(), field);
            if (rejectFraming) {
                rejectFramingHeader(name, field);
            }
            result.add(name);
        }
        return Collections.unmodifiableList(result);
    }

    private static String readRewriteUri(JsonNode node) throws ExtPluginProtocolException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 'rewriteUri' 必须为字符串");
        }
        String uri = node.asText();
        if (uri.isBlank()) {
            return null;
        }
        if (containsLineBreakOrNull(uri)) {
            throw new ExtPluginProtocolException("RESP_CALL 字段 'rewriteUri' 不能包含换行或空字符");
        }
        return uri;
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
