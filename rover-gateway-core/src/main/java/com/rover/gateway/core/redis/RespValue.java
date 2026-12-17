package com.rover.gateway.core.redis;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * RESP2 协议值的不可变模型：覆盖 SimpleString（{@code +}）、Error（{@code -}）、
 * Integer（{@code :}）、二进制安全 BulkString（{@code $}）与 Array（{@code *}）。
 */
public sealed interface RespValue
        permits RespValue.SimpleString,
                RespValue.ErrorValue,
                RespValue.IntegerValue,
                RespValue.BulkString,
                RespValue.ArrayValue {

    /** RESP2 数据类型标识。 */
    enum Type {
        SIMPLE_STRING,
        ERROR,
        INTEGER,
        BULK_STRING,
        ARRAY
    }

    Type type();

    /** 是否为 RESP2 空值（{@code $-1\r\n} 或 {@code *-1\r\n}）。 */
    default boolean isNull() {
        return false;
    }

    /** 是否为 RESP2 错误帧。 */
    default boolean isError() {
        return type() == Type.ERROR;
    }

    /** 以 UTF-8 字符串视图读取值（BulkString null 返回 {@code null}）。 */
    default String asString() {
        throw new RedisException("无法将 RESP 类型 " + type() + " 转换为字符串");
    }

    /** 以原始字节数组读取二进制安全值（BulkString null 返回 {@code null}）。 */
    default byte[] asBytes() {
        throw new RedisException("无法将 RESP 类型 " + type() + " 转换为字节数组");
    }

    /** 读取 64 位整数值（支持 Integer 与数字文本 BulkString/SimpleString）。 */
    default long asLong() {
        throw new RedisException("无法将 RESP 类型 " + type() + " 转换为整数");
    }

    /** 读取数组元素列表（Array null 返回 {@code null}）。 */
    default List<RespValue> asList() {
        throw new RedisException("无法将 RESP 类型 " + type() + " 转换为数组");
    }

    /** 构造 SimpleString（{@code +<text>\r\n}）。 */
    static SimpleString simpleString(String value) {
        return new SimpleString(Objects.requireNonNull(value, "value"));
    }

    /** 构造 Error（{@code -<message>\r\n}）。 */
    static ErrorValue error(String message) {
        return new ErrorValue(Objects.requireNonNull(message, "message"));
    }

    /** 构造 Integer（{@code :<num>\r\n}）。 */
    static IntegerValue integer(long value) {
        return new IntegerValue(value);
    }

    /** 构造二进制安全 BulkString（传入 {@code null} 返回 {@link BulkString#NULL}）。 */
    static BulkString bulkString(byte[] bytes) {
        return bytes == null ? BulkString.NULL : new BulkString(bytes);
    }

    /** 构造 UTF-8 文本 BulkString（传入 {@code null} 返回 {@link BulkString#NULL}）。 */
    static BulkString bulkString(String text) {
        return text == null ? BulkString.NULL : new BulkString(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 构造 Array（传入 {@code null} 返回 {@link ArrayValue#NULL}）。 */
    static ArrayValue array(List<RespValue> elements) {
        return elements == null ? ArrayValue.NULL : new ArrayValue(elements);
    }

    /** RESP2 SimpleString（{@code +}）。 */
    record SimpleString(String value) implements RespValue {

        public static final SimpleString OK = new SimpleString("OK");
        public static final SimpleString PONG = new SimpleString("PONG");

        @Override
        public Type type() {
            return Type.SIMPLE_STRING;
        }

        @Override
        public String asString() {
            return value;
        }

        @Override
        public byte[] asBytes() {
            return value.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public long asLong() {
            try {
                return Long.parseLong(value.strip());
            } catch (NumberFormatException ex) {
                throw new RedisException("无法将 SimpleString 解析为整数: " + value, ex);
            }
        }
    }

    /** RESP2 Error（{@code -}）。 */
    record ErrorValue(String message) implements RespValue {

        private static final String NOSCRIPT_PREFIX = "NOSCRIPT";

        @Override
        public Type type() {
            return Type.ERROR;
        }

        @Override
        public String asString() {
            return message;
        }

        public boolean isNoScript() {
            return message != null && message.startsWith(NOSCRIPT_PREFIX);
        }
    }

    /** RESP2 Integer（{@code :}）。 */
    record IntegerValue(long value) implements RespValue {

        @Override
        public Type type() {
            return Type.INTEGER;
        }

        @Override
        public long asLong() {
            return value;
        }

        @Override
        public String asString() {
            return Long.toString(value);
        }
    }

    /** RESP2 二进制安全 BulkString（{@code $}），{@code bytes == null} 表示 Null Bulk String（{@code $-1\r\n}）。 */
    final class BulkString implements RespValue {

        public static final BulkString NULL = new BulkString(null);
        public static final BulkString EMPTY = new BulkString(new byte[0]);

        private final byte[] bytes;

        private BulkString(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public Type type() {
            return Type.BULK_STRING;
        }

        @Override
        public boolean isNull() {
            return bytes == null;
        }

        /** 返回原始载荷字节引用（null 表示 RESP2 Null Bulk String）。 */
        public byte[] bytes() {
            return bytes;
        }

        @Override
        public byte[] asBytes() {
            return bytes;
        }

        @Override
        public String asString() {
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        @Override
        public long asLong() {
            if (bytes == null) {
                throw new RedisException("无法将 Null BulkString 转换为整数");
            }
            String text = new String(bytes, StandardCharsets.UTF_8).strip();
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ex) {
                throw new RedisException("无法将 BulkString 解析为整数: " + text, ex);
            }
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof BulkString other)) {
                return false;
            }
            return Arrays.equals(this.bytes, other.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }

        @Override
        public String toString() {
            if (bytes == null) {
                return "BulkString[null]";
            }
            return "BulkString[len=" + bytes.length + "]";
        }
    }

    /** RESP2 Array（{@code *}），{@code elements == null} 表示 Null Array（{@code *-1\r\n}）。 */
    final class ArrayValue implements RespValue {

        public static final ArrayValue NULL = new ArrayValue(null);
        public static final ArrayValue EMPTY = new ArrayValue(List.of());

        private final List<RespValue> elements;

        private ArrayValue(List<RespValue> elements) {
            this.elements = elements == null ? null : Collections.unmodifiableList(elements);
        }

        @Override
        public Type type() {
            return Type.ARRAY;
        }

        @Override
        public boolean isNull() {
            return elements == null;
        }

        public List<RespValue> elements() {
            return elements;
        }

        @Override
        public List<RespValue> asList() {
            return elements;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ArrayValue other)) {
                return false;
            }
            return Objects.equals(this.elements, other.elements);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(elements);
        }

        @Override
        public String toString() {
            return elements == null ? "ArrayValue[null]" : "ArrayValue" + elements;
        }
    }
}
