package com.rover.gateway.core.plugin.ext;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.constants.HttpConstants;
import io.netty.handler.codec.http.HttpHeaders;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
 *
 * <p>热路径零拷贝优化：
 * <ul>
 *   <li>支持编译期预序列化静态 {@code conf} JSON 前缀，请求通过 {@link ExtPluginFrameWriter} 直写单块带 10B 帧头缓冲，
 *       避免 {@code LinkedHashMap} 头拷贝与 {@code byte[] -> ByteBuffer} 二次复制；</li>
 *   <li>响应解析采用 Jackson 流式 {@link JsonParser} 替代 {@code ObjectMapper.readTree()} 构建整棵 DOM 树。</li>
 * </ul>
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
    private static final int INITIAL_FRAME_BUFFER_CAPACITY = 512;
    private static final String HEADER_CONTENT_LENGTH = "content-length";
    private static final String HEADER_TRANSFER_ENCODING = "transfer-encoding";

    private static final byte[] JSON_CONF_OPEN = "{\"conf\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_FIELD_METHOD = ",\"method\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_FIELD_PATH = ",\"path\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_FIELD_URI = ",\"uri\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_FIELD_CLIENT_IP = ",\"clientIp\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_FIELD_HEADERS_OPEN = ",\"headers\":{".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] JSON_OBJECT_DOUBLE_CLOSE = "}}".getBytes(StandardCharsets.US_ASCII);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private static final JsonFactory JSON_FACTORY = MAPPER.getFactory();

    private ExtPluginProtocol() {
    }

    /** 校验后的 10 字节 RVRP 帧头。 */
    public record FrameHeader(int type, int payloadLength) {
    }

    /** 完整解码的 RVRP 帧。 */
    public record Frame(int type, byte[] payload) {
    }

    /** 编译期预序列化静态 {@code conf} 列表为 {@code {"conf":[...]} 字节前缀，热路径直接拷贝复用。 */
    public static byte[] precompileConfPrefix(List<ExtPluginConf> conf) throws ExtPluginProtocolException {
        if (conf == null) {
            throw new ExtPluginProtocolException("REQ_CALL 的 conf 列表不能为 null");
        }
        try {
            byte[] confJson = MAPPER.writeValueAsBytes(conf);
            int total = JSON_CONF_OPEN.length + confJson.length;
            if (total > MAX_FRAME_BYTES) {
                throw new ExtPluginProtocolException(
                        "REQ_CALL 静态 conf 序列化长度超过单帧上限: " + total + " > " + MAX_FRAME_BYTES);
            }
            byte[] prefix = new byte[total];
            System.arraycopy(JSON_CONF_OPEN, 0, prefix, 0, JSON_CONF_OPEN.length);
            System.arraycopy(confJson, 0, prefix, JSON_CONF_OPEN.length, confJson.length);
            return prefix;
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("预序列化外部插件 conf 配置失败", ex);
        }
    }

    /**
     * 使用编译期预序列化的 {@code conf} 前缀与 Netty {@link HttpHeaders} 直接写入带 10B 帧头的单块缓冲区，
     * 消除中间 {@code LinkedHashMap}、{@code ExtPluginRequest}、{@code byte[]} 与 {@code ByteBuffer} 多次拷贝。
     */
    public static ByteBuffer encodeRequestFrame(
            byte[] precompiledConfPrefix,
            String method,
            String path,
            String uri,
            String clientIp,
            HttpHeaders httpHeaders) throws ExtPluginProtocolException {
        if (precompiledConfPrefix == null) {
            throw new ExtPluginProtocolException("预编译 conf 前缀不能为 null");
        }
        String safeMethod = method == null ? "" : method;
        String safePath = path == null ? "" : path;
        String safeUri = uri == null ? safePath : uri;
        String safeIp = clientIp == null ? "" : clientIp;

        int estimated = Math.max(
                INITIAL_FRAME_BUFFER_CAPACITY,
                HEADER_BYTES + precompiledConfPrefix.length + safeUri.length() + 128);
        ExtPluginFrameWriter writer = new ExtPluginFrameWriter(estimated);
        writer.writeBytes(precompiledConfPrefix);
        writer.writeBytes(JSON_FIELD_METHOD);
        writer.writeJsonString(safeMethod);
        writer.writeBytes(JSON_FIELD_PATH);
        writer.writeJsonString(safePath);
        writer.writeBytes(JSON_FIELD_URI);
        writer.writeJsonString(safeUri);
        writer.writeBytes(JSON_FIELD_CLIENT_IP);
        writer.writeJsonString(safeIp);
        writer.writeBytes(JSON_FIELD_HEADERS_OPEN);
        if (httpHeaders != null && !httpHeaders.isEmpty()) {
            writer.writeHttpHeaders(httpHeaders);
        }
        writer.writeBytes(JSON_OBJECT_DOUBLE_CLOSE);
        return writer.finishFrame(TYPE_REQ_CALL);
    }

    /** 将 {@link ExtPluginRequest} 直接编码为带 10B 帧头的完整 RVRP v1 请求帧（单次缓冲分配）。 */
    public static ByteBuffer encodeRequestFrame(ExtPluginRequest request) throws ExtPluginProtocolException {
        if (request == null) {
            throw new ExtPluginProtocolException("REQ_CALL 请求对象不能为 null");
        }
        byte[] confPrefix = precompileConfPrefix(request.conf());
        int estimated = Math.max(
                INITIAL_FRAME_BUFFER_CAPACITY,
                HEADER_BYTES + confPrefix.length + request.uri().length() + 128);
        ExtPluginFrameWriter writer = new ExtPluginFrameWriter(estimated);
        writer.writeBytes(confPrefix);
        writer.writeBytes(JSON_FIELD_METHOD);
        writer.writeJsonString(request.method());
        writer.writeBytes(JSON_FIELD_PATH);
        writer.writeJsonString(request.path());
        writer.writeBytes(JSON_FIELD_URI);
        writer.writeJsonString(request.uri());
        writer.writeBytes(JSON_FIELD_CLIENT_IP);
        writer.writeJsonString(request.clientIp());
        writer.writeBytes(JSON_FIELD_HEADERS_OPEN);
        Map<String, String> headers = request.headers();
        if (!headers.isEmpty()) {
            boolean first = true;
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (!first) {
                    writer.writeByte(',');
                }
                first = false;
                writer.writeJsonString(entry.getKey());
                writer.writeByte(':');
                writer.writeJsonString(entry.getValue());
            }
        }
        writer.writeBytes(JSON_OBJECT_DOUBLE_CLOSE);
        return writer.finishFrame(TYPE_REQ_CALL);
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
        byte[] frame = new byte[HEADER_BYTES + body.length];
        writeHeader(frame, type, body.length);
        if (body.length > 0) {
            System.arraycopy(body, 0, frame, HEADER_BYTES, body.length);
        }
        return ByteBuffer.wrap(frame);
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
        int base = headerBytes.position();
        if (headerBytes.hasArray()) {
            return decodeHeader(headerBytes.array(), headerBytes.arrayOffset() + base);
        }
        ByteBuffer bigEndian = headerBytes.duplicate().order(ByteOrder.BIG_ENDIAN);
        return decodeHeaderBytes(
                bigEndian.get(base),
                bigEndian.get(base + 1),
                bigEndian.get(base + 2),
                bigEndian.get(base + 3),
                bigEndian.get(base + 4),
                bigEndian.get(base + 5),
                bigEndian.getInt(base + 6));
    }

    /** 直接从字节数组切片解码并校验 10 字节 RVRP 帧头（零 ByteBuffer 分配）。 */
    static FrameHeader decodeHeader(byte[] bytes, int offset) throws ExtPluginProtocolException {
        if (bytes == null || offset < 0 || offset + HEADER_BYTES > bytes.length) {
            throw new ExtPluginProtocolException("RVRP 帧头长度不足 10 字节");
        }
        int rawLength = ((bytes[offset + 6] & 0xFF) << 24)
                | ((bytes[offset + 7] & 0xFF) << 16)
                | ((bytes[offset + 8] & 0xFF) << 8)
                | (bytes[offset + 9] & 0xFF);
        return decodeHeaderBytes(
                bytes[offset],
                bytes[offset + 1],
                bytes[offset + 2],
                bytes[offset + 3],
                bytes[offset + 4],
                bytes[offset + 5],
                rawLength);
    }

    static void writeHeader(byte[] target, int type, int payloadLength) {
        target[0] = MAGIC_0;
        target[1] = MAGIC_1;
        target[2] = MAGIC_2;
        target[3] = MAGIC_3;
        target[4] = (byte) VERSION_1;
        target[5] = (byte) type;
        target[6] = (byte) (payloadLength >>> 24);
        target[7] = (byte) (payloadLength >>> 16);
        target[8] = (byte) (payloadLength >>> 8);
        target[9] = (byte) payloadLength;
    }

    private static FrameHeader decodeHeaderBytes(
            byte b0,
            byte b1,
            byte b2,
            byte b3,
            byte b4,
            byte b5,
            int rawLength) throws ExtPluginProtocolException {
        if (b0 != MAGIC_0 || b1 != MAGIC_1 || b2 != MAGIC_2 || b3 != MAGIC_3) {
            throw new ExtPluginProtocolException("RVRP 帧头魔数校验失败");
        }
        int version = Byte.toUnsignedInt(b4);
        if (version != VERSION_1) {
            throw new ExtPluginProtocolException("不支持的 RVRP 协议版本: " + version);
        }
        int type = Byte.toUnsignedInt(b5);
        long unsignedLength = Integer.toUnsignedLong(rawLength);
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
        ByteBuffer frame = encodeRequestFrame(request);
        int payloadLength = frame.remaining() - HEADER_BYTES;
        byte[] payload = new byte[payloadLength];
        System.arraycopy(frame.array(), frame.arrayOffset() + HEADER_BYTES, payload, 0, payloadLength);
        return payload;
    }

    /**
     * 解码并严格校验 Runner 返回的 {@code RESP_CALL} JSON 载荷：
     * 校验动作类型、状态码、请求/响应头合法性以及禁止改写 HTTP/1.1 帧头（Content-Length / Transfer-Encoding）。
     */
    public static ExtPluginResponse decodeResponse(byte[] payload) throws ExtPluginProtocolException {
        if (payload == null || payload.length == 0) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        return decodeResponse(payload, 0, payload.length);
    }

    /** 基于 Jackson 流式 {@link JsonParser} 直接从字节切片解码 {@code RESP_CALL}，零 {@code JsonNode} DOM 分配。 */
    public static ExtPluginResponse decodeResponse(byte[] payload, int offset, int length)
            throws ExtPluginProtocolException {
        if (payload == null || length <= 0 || offset < 0 || offset + length > payload.length) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        try (JsonParser parser = JSON_FACTORY.createParser(payload, offset, length)) {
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
        } catch (ExtPluginProtocolException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ExtPluginProtocolException("解析 RESP_CALL JSON 失败", ex);
        }
    }

    /** 提取 ERROR 帧中的错误描述（支持 JSON 的 message/error 字段或纯文本）。 */
    public static String decodeErrorMessage(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "External plugin runner returned an empty error frame";
        }
        return decodeErrorMessage(payload, 0, payload.length);
    }

    /** 直接从字节切片流式提取 ERROR 帧错误描述。 */
    public static String decodeErrorMessage(byte[] payload, int offset, int length) {
        if (payload == null || length <= 0 || offset < 0 || offset + length > payload.length) {
            return "External plugin runner returned an empty error frame";
        }
        try (JsonParser parser = JSON_FACTORY.createParser(payload, offset, length)) {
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
        } catch (IOException ignored) {
            // 非 JSON 载荷直接按 UTF-8 文本展示
        }
        return truncate(new String(payload, offset, length, StandardCharsets.UTF_8));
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
