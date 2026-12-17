package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 纯 Netty {@link ByteBuf} 实现的 RESP2 编解码器：
 * 支持 SimpleString（{@code +}）、Error（{@code -}）、Integer（{@code :}）、
 * 二进制安全 BulkString（{@code $}）与递归 Array（{@code *}），天然处理任意 TCP 拆包与粘包。
 */
public final class RespCodec {

    private static final byte PREFIX_SIMPLE_STRING = '+';
    private static final byte PREFIX_ERROR = '-';
    private static final byte PREFIX_INTEGER = ':';
    private static final byte PREFIX_BULK_STRING = '$';
    private static final byte PREFIX_ARRAY = '*';

    private static final byte CR = '\r';
    private static final byte LF = '\n';
    private static final int CRLF_LEN = 2;

    /** 防止畸形响应导致内存爆炸或栈溢出的安全护栏。 */
    static final int MAX_BULK_BYTES = 64 * 1024 * 1024;
    static final int MAX_ARRAY_ELEMENTS = 1_048_576;
    static final int MAX_NESTING_DEPTH = 32;

    private RespCodec() {
    }

    /** 将二进制安全命令参数列表编码为 RESP2 Multi-Bulk Array 帧（{@code *N\r\n$len\r\nbytes\r\n...}）。 */
    public static ByteBuf encodeCommand(ByteBufAllocator allocator, List<byte[]> args) {
        Checks.isNotNull(allocator, () -> new IllegalArgumentException("allocator 不能为空"));
        Checks.isTrue(args != null && !args.isEmpty(), () -> new IllegalArgumentException("Redis 命令参数不能为空"));
        int estimated = 16;
        for (byte[] arg : args) {
            Checks.isNotNull(arg, () -> new IllegalArgumentException("Redis 命令参数元素不能为 null"));
            estimated += 16 + arg.length;
        }
        ByteBuf out = allocator.buffer(estimated);
        try {
            writePrefixAndNumber(out, PREFIX_ARRAY, args.size());
            for (byte[] arg : args) {
                writePrefixAndNumber(out, PREFIX_BULK_STRING, arg.length);
                out.writeBytes(arg);
                out.writeByte(CR);
                out.writeByte(LF);
            }
            return out;
        } catch (RuntimeException ex) {
            out.release();
            throw ex;
        }
    }

    /** 将 UTF-8 字符串命令参数编码为 RESP2 Multi-Bulk Array 帧。 */
    public static ByteBuf encodeStringCommand(ByteBufAllocator allocator, String... args) {
        Checks.isTrue(args != null && args.length > 0, () -> new IllegalArgumentException("Redis 命令参数不能为空"));
        List<byte[]> encoded = new ArrayList<>(args.length);
        for (String arg : args) {
            Checks.isNotNull(arg, () -> new IllegalArgumentException("Redis 命令参数元素不能为 null"));
            encoded.add(arg.getBytes(StandardCharsets.UTF_8));
        }
        return encodeCommand(allocator, encoded);
    }

    /** 将任意 {@link RespValue} 编码写入目标 {@link ByteBuf}（用于协议往返与内嵌测试服务端）。 */
    public static void encodeValue(RespValue value, ByteBuf out) {
        Checks.isNotNull(value, () -> new IllegalArgumentException("RespValue 不能为空"));
        Checks.isNotNull(out, () -> new IllegalArgumentException("ByteBuf 不能为空"));
        if (value instanceof RespValue.SimpleString simple) {
            out.writeByte(PREFIX_SIMPLE_STRING);
            out.writeBytes(simple.value().getBytes(StandardCharsets.UTF_8));
            out.writeByte(CR);
            out.writeByte(LF);
        } else if (value instanceof RespValue.ErrorValue error) {
            out.writeByte(PREFIX_ERROR);
            out.writeBytes(error.message().getBytes(StandardCharsets.UTF_8));
            out.writeByte(CR);
            out.writeByte(LF);
        } else if (value instanceof RespValue.IntegerValue integer) {
            writePrefixAndNumber(out, PREFIX_INTEGER, integer.value());
        } else if (value instanceof RespValue.BulkString bulk) {
            if (bulk.isNull()) {
                writePrefixAndNumber(out, PREFIX_BULK_STRING, -1L);
            } else {
                byte[] bytes = bulk.bytes();
                writePrefixAndNumber(out, PREFIX_BULK_STRING, bytes.length);
                out.writeBytes(bytes);
                out.writeByte(CR);
                out.writeByte(LF);
            }
        } else if (value instanceof RespValue.ArrayValue array) {
            if (array.isNull()) {
                writePrefixAndNumber(out, PREFIX_ARRAY, -1L);
            } else {
                List<RespValue> elements = array.elements();
                writePrefixAndNumber(out, PREFIX_ARRAY, elements.size());
                for (RespValue elem : elements) {
                    encodeValue(elem, out);
                }
            }
        }
    }

    /**
     * 尝试从 {@link ByteBuf} 解码一个完整 RESP2 值。
     * 若当前字节不足以构成完整帧，恢复 {@code readerIndex} 并返回 {@code null}。
     */
    public static RespValue tryDecode(ByteBuf in) {
        int mark = in.readerIndex();
        RespValue decoded = decodeAtDepth(in, 0);
        if (decoded == null) {
            in.readerIndex(mark);
        }
        return decoded;
    }

    private static RespValue decodeAtDepth(ByteBuf in, int depth) {
        if (depth > MAX_NESTING_DEPTH) {
            throw new RedisException("RESP2 数组嵌套层数超过上限: " + MAX_NESTING_DEPTH);
        }
        if (!in.isReadable()) {
            return null;
        }
        byte prefix = in.readByte();
        return switch (prefix) {
            case PREFIX_SIMPLE_STRING -> {
                String line = readLine(in);
                yield line == null ? null : RespValue.simpleString(line);
            }
            case PREFIX_ERROR -> {
                String line = readLine(in);
                yield line == null ? null : RespValue.error(line);
            }
            case PREFIX_INTEGER -> {
                String line = readLine(in);
                yield line == null ? null : RespValue.integer(parseLongStrict(line, "RESP2 整数"));
            }
            case PREFIX_BULK_STRING -> decodeBulkString(in);
            case PREFIX_ARRAY -> decodeArray(in, depth);
            default -> throw new RedisException("未知 RESP2 类型前缀字节: 0x" + Integer.toHexString(prefix & 0xFF));
        };
    }

    private static RespValue decodeBulkString(ByteBuf in) {
        String lenLine = readLine(in);
        if (lenLine == null) {
            return null;
        }
        long length = parseLongStrict(lenLine, "BulkString 长度");
        if (length == -1L) {
            return RespValue.BulkString.NULL;
        }
        if (length < 0L || length > MAX_BULK_BYTES) {
            throw new RedisException("非法 BulkString 长度: " + length);
        }
        int byteLen = (int) length;
        if (in.readableBytes() < byteLen + CRLF_LEN) {
            return null;
        }
        byte[] payload = byteLen == 0 ? new byte[0] : new byte[byteLen];
        if (byteLen > 0) {
            in.readBytes(payload);
        }
        byte cr = in.readByte();
        byte lf = in.readByte();
        if (cr != CR || lf != LF) {
            throw new RedisException("BulkString 尾部缺少合法 CRLF 终止符");
        }
        return byteLen == 0 ? RespValue.BulkString.EMPTY : RespValue.bulkString(payload);
    }

    private static RespValue decodeArray(ByteBuf in, int depth) {
        String countLine = readLine(in);
        if (countLine == null) {
            return null;
        }
        long count = parseLongStrict(countLine, "Array 长度");
        if (count == -1L) {
            return RespValue.ArrayValue.NULL;
        }
        if (count < 0L || count > MAX_ARRAY_ELEMENTS) {
            throw new RedisException("非法 Array 长度: " + count);
        }
        int size = (int) count;
        if (size == 0) {
            return RespValue.ArrayValue.EMPTY;
        }
        List<RespValue> elements = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            RespValue element = decodeAtDepth(in, depth + 1);
            if (element == null) {
                return null;
            }
            elements.add(element);
        }
        return RespValue.array(elements);
    }

    /** 查找 {@code \r\n} 并消费整行；未找到完整 CRLF 时返回 {@code null}。 */
    private static String readLine(ByteBuf in) {
        int start = in.readerIndex();
        int end = in.writerIndex();
        for (int i = start; i < end - 1; i++) {
            if (in.getByte(i) == CR && in.getByte(i + 1) == LF) {
                int len = i - start;
                String line = in.toString(start, len, StandardCharsets.UTF_8);
                in.readerIndex(i + CRLF_LEN);
                return line;
            }
        }
        return null;
    }

    private static long parseLongStrict(String text, String label) {
        if (text.isEmpty()) {
            throw new RedisException(label + " 不能为空");
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new RedisException("非法 " + label + ": " + text, ex);
        }
    }

    private static void writePrefixAndNumber(ByteBuf out, byte prefix, long value) {
        out.writeByte(prefix);
        String digits = Long.toString(value);
        for (int i = 0; i < digits.length(); i++) {
            out.writeByte(digits.charAt(i));
        }
        out.writeByte(CR);
        out.writeByte(LF);
    }

    /** Netty 入站 RESP2 解码器：自动处理拆包、粘包并将解码出的 {@link RespValue} 传递到下游 Handler。 */
    public static final class Decoder extends ByteToMessageDecoder {

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            RespValue value = tryDecode(in);
            if (value != null) {
                out.add(value);
            }
        }
    }
}
