package com.rover.gateway.core.plugin.ext;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.handler.codec.http.HttpHeaders;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
 *   <li>支持编译期预序列化静态 {@code conf} JSON 前缀，请求通过 {@link ExtPluginFrameWriter} 直写池化 {@link ByteBuf}，
 *       避免 {@code LinkedHashMap} 头拷贝与多次字节数组复制；</li>
 *   <li>响应解析委托 {@link ExtPluginResponseDecoder} 基于 Jackson 流式 {@code JsonParser} 原位消费 {@link ByteBuf}。</li>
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

    private static final int INITIAL_FRAME_BUFFER_CAPACITY = 512;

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
     * 使用编译期预序列化的 {@code conf} 前缀与 Netty {@link HttpHeaders} 直接写入池化 {@link ByteBuf}，
     * 返回完整带 10B 帧头的请求帧供 Netty 通道一次 {@code writeAndFlush}（零中间数组拷贝）。
     */
    public static ByteBuf encodeRequestFrameBuf(
            ByteBufAllocator allocator,
            byte[] precompiledConfPrefix,
            String method,
            String path,
            String uri,
            String clientIp,
            HttpHeaders httpHeaders) throws ExtPluginProtocolException {
        if (precompiledConfPrefix == null) {
            throw new ExtPluginProtocolException("预编译 conf 前缀不能为 null");
        }
        ByteBufAllocator effectiveAlloc = allocator == null ? PooledByteBufAllocator.DEFAULT : allocator;
        String safeMethod = method == null ? "" : method;
        String safePath = path == null ? "" : path;
        String safeUri = uri == null ? safePath : uri;
        String safeIp = clientIp == null ? "" : clientIp;

        int estimated = Math.max(
                INITIAL_FRAME_BUFFER_CAPACITY,
                HEADER_BYTES + precompiledConfPrefix.length + safeUri.length() + 128);
        ExtPluginFrameWriter writer = new ExtPluginFrameWriter(effectiveAlloc, estimated);
        try {
            writeRequestBody(writer, precompiledConfPrefix, safeMethod, safePath, safeUri, safeIp, httpHeaders);
            return writer.finishByteBuf(TYPE_REQ_CALL);
        } catch (ExtPluginProtocolException | RuntimeException ex) {
            writer.releaseQuietly();
            throw ex;
        }
    }

    /** 将 {@link ExtPluginRequest} 直接编码进池化 {@link ByteBuf}（含 10B 帧头）。 */
    public static ByteBuf encodeRequestFrameBuf(
            ByteBufAllocator allocator,
            ExtPluginRequest request) throws ExtPluginProtocolException {
        if (request == null) {
            throw new ExtPluginProtocolException("REQ_CALL 请求对象不能为 null");
        }
        ByteBufAllocator effectiveAlloc = allocator == null ? PooledByteBufAllocator.DEFAULT : allocator;
        byte[] confPrefix = precompileConfPrefix(request.conf());
        int estimated = Math.max(
                INITIAL_FRAME_BUFFER_CAPACITY,
                HEADER_BYTES + confPrefix.length + request.uri().length() + 128);
        ExtPluginFrameWriter writer = new ExtPluginFrameWriter(effectiveAlloc, estimated);
        try {
            writeRequestBody(writer, confPrefix, request);
            return writer.finishByteBuf(TYPE_REQ_CALL);
        } catch (ExtPluginProtocolException | RuntimeException ex) {
            writer.releaseQuietly();
            throw ex;
        }
    }

    /** 将消息类型与载荷编码为池化 {@link ByteBuf} 完整帧（含 10B 帧头）。 */
    public static ByteBuf encodeFrameBuf(
            ByteBufAllocator allocator,
            int type,
            byte[] payload) throws ExtPluginProtocolException {
        if (type < 0 || type > 255) {
            throw new ExtPluginProtocolException("非法的 RVRP 消息类型: " + type);
        }
        byte[] body = payload == null ? EMPTY_PAYLOAD : payload;
        if (body.length > MAX_FRAME_BYTES) {
            throw new ExtPluginProtocolException(
                    "RVRP 发送帧载荷超限: " + body.length + " > " + MAX_FRAME_BYTES);
        }
        ByteBufAllocator effectiveAlloc = allocator == null ? PooledByteBufAllocator.DEFAULT : allocator;
        ByteBuf buf = effectiveAlloc.buffer(HEADER_BYTES + body.length);
        try {
            buf.writerIndex(HEADER_BYTES);
            if (body.length > 0) {
                buf.writeBytes(body);
            }
            writeHeader(buf, type, body.length);
            return buf;
        } catch (RuntimeException ex) {
            buf.release();
            throw ex;
        }
    }

    /** 使用编译期预序列化的 {@code conf} 前缀与 Netty {@link HttpHeaders} 直接写入带 10B 帧头的 {@link ByteBuffer}。 */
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
        writeRequestBody(writer, precompiledConfPrefix, safeMethod, safePath, safeUri, safeIp, httpHeaders);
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
        writeRequestBody(writer, confPrefix, request);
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

    /** 校验 10 字节帧头并在分配载荷缓冲区之前强校验 {@link #MAX_FRAME_BYTES}，防止恶意大长度触发 OOM。 */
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

    /** 直接从 Netty {@link ByteBuf} 头部窥视并校验 10 字节 RVRP 帧头（不修改 {@code readerIndex}）。 */
    public static FrameHeader decodeHeader(ByteBuf headerBuf) throws ExtPluginProtocolException {
        if (headerBuf == null || headerBuf.readableBytes() < HEADER_BYTES) {
            throw new ExtPluginProtocolException("RVRP 帧头长度不足 10 字节");
        }
        int base = headerBuf.readerIndex();
        return decodeHeaderBytes(
                headerBuf.getByte(base),
                headerBuf.getByte(base + 1),
                headerBuf.getByte(base + 2),
                headerBuf.getByte(base + 3),
                headerBuf.getByte(base + 4),
                headerBuf.getByte(base + 5),
                headerBuf.getInt(base + 6));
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

    static void writeHeader(ByteBuf target, int type, int payloadLength) {
        target.setByte(0, MAGIC_0);
        target.setByte(1, MAGIC_1);
        target.setByte(2, MAGIC_2);
        target.setByte(3, MAGIC_3);
        target.setByte(4, VERSION_1);
        target.setByte(5, type);
        target.setInt(6, payloadLength);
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

    /** 解码并严格校验 Runner 返回的 {@code RESP_CALL} JSON 载荷。 */
    public static ExtPluginResponse decodeResponse(byte[] payload) throws ExtPluginProtocolException {
        if (payload == null || payload.length == 0) {
            throw new ExtPluginProtocolException("RESP_CALL 载荷为空");
        }
        return ExtPluginResponseDecoder.decodeResponse(JSON_FACTORY, payload, 0, payload.length);
    }

    /** 基于 Jackson 流式 {@code JsonParser} 直接从 Netty {@link ByteBuf} 原位解码 {@code RESP_CALL}（调用方负责释放）。 */
    public static ExtPluginResponse decodeResponse(ByteBuf payloadBuf) throws ExtPluginProtocolException {
        return ExtPluginResponseDecoder.decodeResponse(JSON_FACTORY, payloadBuf);
    }

    /** 基于 Jackson 流式 {@code JsonParser} 直接从字节切片解码 {@code RESP_CALL}，零 {@code JsonNode} DOM 分配。 */
    public static ExtPluginResponse decodeResponse(byte[] payload, int offset, int length)
            throws ExtPluginProtocolException {
        return ExtPluginResponseDecoder.decodeResponse(JSON_FACTORY, payload, offset, length);
    }

    /** 提取 ERROR 帧中的错误描述（支持 JSON 的 message/error 字段或纯文本）。 */
    public static String decodeErrorMessage(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "External plugin runner returned an empty error frame";
        }
        return ExtPluginResponseDecoder.decodeErrorMessage(JSON_FACTORY, payload, 0, payload.length);
    }

    /** 直接从 Netty {@link ByteBuf} 流式提取 ERROR 帧错误描述（调用方负责释放）。 */
    public static String decodeErrorMessage(ByteBuf payloadBuf) {
        return ExtPluginResponseDecoder.decodeErrorMessage(JSON_FACTORY, payloadBuf);
    }

    /** 直接从字节切片流式提取 ERROR 帧错误描述。 */
    public static String decodeErrorMessage(byte[] payload, int offset, int length) {
        return ExtPluginResponseDecoder.decodeErrorMessage(JSON_FACTORY, payload, offset, length);
    }

    static String validateHeaderName(String name, String field) throws ExtPluginProtocolException {
        return ExtPluginResponseDecoder.validateHeaderName(name, field);
    }

    static String validateHeaderValue(String value, String field) throws ExtPluginProtocolException {
        return ExtPluginResponseDecoder.validateHeaderValue(value, field);
    }

    static void rejectFramingHeader(String headerName, String field) throws ExtPluginProtocolException {
        ExtPluginResponseDecoder.rejectFramingHeader(headerName, field);
    }

    private static void writeRequestBody(
            ExtPluginFrameWriter writer,
            byte[] confPrefix,
            String method,
            String path,
            String uri,
            String clientIp,
            HttpHeaders httpHeaders) {
        writer.writeBytes(confPrefix);
        writer.writeBytes(JSON_FIELD_METHOD);
        writer.writeJsonString(method);
        writer.writeBytes(JSON_FIELD_PATH);
        writer.writeJsonString(path);
        writer.writeBytes(JSON_FIELD_URI);
        writer.writeJsonString(uri);
        writer.writeBytes(JSON_FIELD_CLIENT_IP);
        writer.writeJsonString(clientIp);
        writer.writeBytes(JSON_FIELD_HEADERS_OPEN);
        if (httpHeaders != null && !httpHeaders.isEmpty()) {
            writer.writeHttpHeaders(httpHeaders);
        }
        writer.writeBytes(JSON_OBJECT_DOUBLE_CLOSE);
    }

    private static void writeRequestBody(
            ExtPluginFrameWriter writer,
            byte[] confPrefix,
            ExtPluginRequest request) {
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
}
