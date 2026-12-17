package com.rover.gateway.core.plugin.ext;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

/**
 * RVRP v1 请求帧直写缓冲：直接向 Netty 池化 {@link ByteBuf}（或兼容 {@link ByteBuffer}）
 * 预留 10B 大端帧头并流式编码 UTF-8 JSON 字节，消除中间 Map 与多层字节数组拷贝。
 */
final class ExtPluginFrameWriter {

    private static final int INITIAL_HEADER_SCRATCH_SIZE = 16;
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final ThreadLocal<HeaderScratch> HEADER_SCRATCH = ThreadLocal.withInitial(HeaderScratch::new);

    private ByteBuf buf;

    ExtPluginFrameWriter(int initialCapacity) {
        int capacity = Math.max(initialCapacity, ExtPluginProtocol.HEADER_BYTES + 64);
        this.buf = Unpooled.buffer(capacity);
        this.buf.writerIndex(ExtPluginProtocol.HEADER_BYTES);
    }

    ExtPluginFrameWriter(ByteBufAllocator allocator, int initialCapacity) {
        int capacity = Math.max(initialCapacity, ExtPluginProtocol.HEADER_BYTES + 64);
        this.buf = allocator.buffer(capacity);
        this.buf.writerIndex(ExtPluginProtocol.HEADER_BYTES);
    }

    void writeByte(int b) {
        buf.writeByte(b);
    }

    void writeBytes(byte[] src) {
        buf.writeBytes(src);
    }

    void writeJsonString(CharSequence value) {
        buf.writeByte('"');
        if (value != null && !value.isEmpty()) {
            writeJsonStringContent(value);
        }
        buf.writeByte('"');
    }

    void writeJsonStringContent(CharSequence value) {
        int len = value.length();
        buf.ensureWritable(len);
        int i = 0;
        while (i < len) {
            char ch = value.charAt(i++);
            if (ch >= 0x20 && ch < 0x80 && ch != '"' && ch != '\\') {
                buf.writeByte(ch);
            } else if (ch < 0x80) {
                writeEscapedAscii(ch);
            } else if (Character.isHighSurrogate(ch) && i < len && Character.isLowSurrogate(value.charAt(i))) {
                int cp = Character.toCodePoint(ch, value.charAt(i++));
                buf.ensureWritable(4);
                buf.writeByte(0xF0 | (cp >> 18));
                buf.writeByte(0x80 | ((cp >> 12) & 0x3F));
                buf.writeByte(0x80 | ((cp >> 6) & 0x3F));
                buf.writeByte(0x80 | (cp & 0x3F));
            } else if (ch < 0x800) {
                buf.ensureWritable(2);
                buf.writeByte(0xC0 | (ch >> 6));
                buf.writeByte(0x80 | (ch & 0x3F));
            } else {
                buf.ensureWritable(3);
                buf.writeByte(0xE0 | (ch >> 12));
                buf.writeByte(0x80 | ((ch >> 6) & 0x3F));
                buf.writeByte(0x80 | (ch & 0x3F));
            }
        }
    }

    /** 将 Netty {@link HttpHeaders} 直接序列化为 JSON 对象字段（同名头按到达顺序以 ", " 合并）。 */
    void writeHttpHeaders(HttpHeaders httpHeaders) {
        Iterator<Map.Entry<CharSequence, CharSequence>> it = httpHeaders.iteratorCharSequence();
        if (!it.hasNext()) {
            return;
        }
        Map.Entry<CharSequence, CharSequence> firstEntry = it.next();
        if (!it.hasNext()) {
            writeJsonString(firstEntry.getKey());
            writeByte(':');
            writeJsonString(firstEntry.getValue());
            return;
        }
        HeaderScratch scratch = HEADER_SCRATCH.get();
        int count = 0;
        scratch.ensureCapacity(Math.max(httpHeaders.size(), 2));
        scratch.keys[count] = firstEntry.getKey();
        scratch.values[count] = firstEntry.getValue();
        scratch.consumed[count] = false;
        count++;
        while (it.hasNext()) {
            Map.Entry<CharSequence, CharSequence> entry = it.next();
            scratch.ensureCapacity(count + 1);
            scratch.keys[count] = entry.getKey();
            scratch.values[count] = entry.getValue();
            scratch.consumed[count] = false;
            count++;
        }
        try {
            int emitted = 0;
            for (int i = 0; i < count; i++) {
                if (scratch.consumed[i]) {
                    continue;
                }
                if (emitted > 0) {
                    writeByte(',');
                }
                emitted++;
                CharSequence key = scratch.keys[i];
                writeJsonString(key);
                writeByte(':');
                writeByte('"');
                if (scratch.values[i] != null && !scratch.values[i].isEmpty()) {
                    writeJsonStringContent(scratch.values[i]);
                }
                for (int j = i + 1; j < count; j++) {
                    if (!scratch.consumed[j] && exactEquals(key, scratch.keys[j])) {
                        scratch.consumed[j] = true;
                        writeByte(',');
                        writeByte(' ');
                        if (scratch.values[j] != null && !scratch.values[j].isEmpty()) {
                            writeJsonStringContent(scratch.values[j]);
                        }
                    }
                }
                writeByte('"');
            }
        } finally {
            scratch.clearRefs(count);
        }
    }

    /** 校验载荷上限并回填 10B RVRP v1 大端帧头，返回可直接 {@code writeAndFlush} 的 {@link ByteBuf}。 */
    ByteBuf finishByteBuf(int type) throws ExtPluginProtocolException {
        int payloadLength = buf.writerIndex() - ExtPluginProtocol.HEADER_BYTES;
        if (payloadLength > ExtPluginProtocol.MAX_FRAME_BYTES) {
            releaseQuietly();
            throw new ExtPluginProtocolException(
                    "REQ_CALL JSON 载荷超过单帧上限: " + payloadLength + " > " + ExtPluginProtocol.MAX_FRAME_BYTES);
        }
        ExtPluginProtocol.writeHeader(buf, type, payloadLength);
        ByteBuf finished = buf;
        buf = null;
        return finished;
    }

    /** 校验载荷上限并回填 10B RVRP v1 大端帧头，返回兼容 {@link ByteBuffer}。 */
    ByteBuffer finishFrame(int type) throws ExtPluginProtocolException {
        ByteBuf finished = finishByteBuf(type);
        return ByteBuffer.wrap(finished.array(), finished.arrayOffset(), finished.writerIndex());
    }

    /** 异常路径释放尚未移交的池化 {@link ByteBuf}，防止内存泄漏。 */
    void releaseQuietly() {
        ByteBuf current = buf;
        if (current != null) {
            buf = null;
            if (current.refCnt() > 0) {
                current.release();
            }
        }
    }

    private void writeEscapedAscii(char ch) {
        buf.ensureWritable(6);
        switch (ch) {
            case '"' -> {
                buf.writeByte('\\');
                buf.writeByte('"');
            }
            case '\\' -> {
                buf.writeByte('\\');
                buf.writeByte('\\');
            }
            case '\b' -> {
                buf.writeByte('\\');
                buf.writeByte('b');
            }
            case '\f' -> {
                buf.writeByte('\\');
                buf.writeByte('f');
            }
            case '\n' -> {
                buf.writeByte('\\');
                buf.writeByte('n');
            }
            case '\r' -> {
                buf.writeByte('\\');
                buf.writeByte('r');
            }
            case '\t' -> {
                buf.writeByte('\\');
                buf.writeByte('t');
            }
            default -> {
                buf.writeByte('\\');
                buf.writeByte('u');
                buf.writeByte('0');
                buf.writeByte('0');
                buf.writeByte(HEX_DIGITS[(ch >> 4) & 0x0F]);
                buf.writeByte(HEX_DIGITS[ch & 0x0F]);
            }
        }
    }

    private static boolean exactEquals(CharSequence a, CharSequence b) {
        if (a == b) {
            return true;
        }
        int len = a.length();
        if (len != b.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (a.charAt(i) != b.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static final class HeaderScratch {
        CharSequence[] keys = new CharSequence[INITIAL_HEADER_SCRATCH_SIZE];
        CharSequence[] values = new CharSequence[INITIAL_HEADER_SCRATCH_SIZE];
        boolean[] consumed = new boolean[INITIAL_HEADER_SCRATCH_SIZE];

        void ensureCapacity(int size) {
            if (keys.length >= size) {
                return;
            }
            int next = Math.max(size, keys.length << 1);
            keys = Arrays.copyOf(keys, next);
            values = Arrays.copyOf(values, next);
            consumed = Arrays.copyOf(consumed, next);
        }

        void clearRefs(int count) {
            Arrays.fill(keys, 0, count, null);
            Arrays.fill(values, 0, count, null);
        }
    }
}
