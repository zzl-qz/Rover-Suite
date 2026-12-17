package com.rover.gateway.core.plugin.ext;

import io.netty.handler.codec.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

/**
 * RVRP v1 请求帧直写缓冲：预留 10B 大端帧头后直接流式编码 JSON 字节，
 * 避免中间 {@code LinkedHashMap}、{@code byte[]} 与 {@code ByteBuffer} 的多次拷贝。
 */
final class ExtPluginFrameWriter {

    private static final int INITIAL_HEADER_SCRATCH_SIZE = 16;
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final ThreadLocal<HeaderScratch> HEADER_SCRATCH = ThreadLocal.withInitial(HeaderScratch::new);

    private byte[] buf;
    private int pos;

    ExtPluginFrameWriter(int initialCapacity) {
        this.buf = new byte[Math.max(initialCapacity, ExtPluginProtocol.HEADER_BYTES + 64)];
        this.pos = ExtPluginProtocol.HEADER_BYTES;
    }

    void writeByte(int b) {
        ensureSpace(1);
        buf[pos++] = (byte) b;
    }

    void writeBytes(byte[] src) {
        ensureSpace(src.length);
        System.arraycopy(src, 0, buf, pos, src.length);
        pos += src.length;
    }

    void writeJsonString(CharSequence value) {
        writeByte('"');
        if (value != null && !value.isEmpty()) {
            writeJsonStringContent(value);
        }
        writeByte('"');
    }

    void writeJsonStringContent(CharSequence value) {
        int len = value.length();
        ensureSpace(len);
        int i = 0;
        while (i < len) {
            char ch = value.charAt(i++);
            if (ch >= 0x20 && ch < 0x80 && ch != '"' && ch != '\\') {
                ensureSpace(1);
                buf[pos++] = (byte) ch;
            } else if (ch < 0x80) {
                writeEscapedAscii(ch);
            } else if (Character.isHighSurrogate(ch) && i < len && Character.isLowSurrogate(value.charAt(i))) {
                int cp = Character.toCodePoint(ch, value.charAt(i++));
                ensureSpace(4);
                buf[pos++] = (byte) (0xF0 | (cp >> 18));
                buf[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                buf[pos++] = (byte) (0x80 | (cp & 0x3F));
            } else if (ch < 0x800) {
                ensureSpace(2);
                buf[pos++] = (byte) (0xC0 | (ch >> 6));
                buf[pos++] = (byte) (0x80 | (ch & 0x3F));
            } else {
                ensureSpace(3);
                buf[pos++] = (byte) (0xE0 | (ch >> 12));
                buf[pos++] = (byte) (0x80 | ((ch >> 6) & 0x3F));
                buf[pos++] = (byte) (0x80 | (ch & 0x3F));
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

    /** 校验载荷上限并回填 10B RVRP v1 大端帧头，返回可直接写入通道的 {@link ByteBuffer}。 */
    ByteBuffer finishFrame(int type) throws ExtPluginProtocolException {
        int payloadLength = pos - ExtPluginProtocol.HEADER_BYTES;
        if (payloadLength > ExtPluginProtocol.MAX_FRAME_BYTES) {
            throw new ExtPluginProtocolException(
                    "REQ_CALL JSON 载荷超过单帧上限: " + payloadLength + " > " + ExtPluginProtocol.MAX_FRAME_BYTES);
        }
        ExtPluginProtocol.writeHeader(buf, type, payloadLength);
        return ByteBuffer.wrap(buf, 0, pos);
    }

    private void writeEscapedAscii(char ch) {
        ensureSpace(6);
        switch (ch) {
            case '"' -> {
                buf[pos++] = '\\';
                buf[pos++] = '"';
            }
            case '\\' -> {
                buf[pos++] = '\\';
                buf[pos++] = '\\';
            }
            case '\b' -> {
                buf[pos++] = '\\';
                buf[pos++] = 'b';
            }
            case '\f' -> {
                buf[pos++] = '\\';
                buf[pos++] = 'f';
            }
            case '\n' -> {
                buf[pos++] = '\\';
                buf[pos++] = 'n';
            }
            case '\r' -> {
                buf[pos++] = '\\';
                buf[pos++] = 'r';
            }
            case '\t' -> {
                buf[pos++] = '\\';
                buf[pos++] = 't';
            }
            default -> {
                buf[pos++] = '\\';
                buf[pos++] = 'u';
                buf[pos++] = '0';
                buf[pos++] = '0';
                buf[pos++] = HEX_DIGITS[(ch >> 4) & 0x0F];
                buf[pos++] = HEX_DIGITS[ch & 0x0F];
            }
        }
    }

    private void ensureSpace(int needed) {
        int required = pos + needed;
        if (required <= buf.length) {
            return;
        }
        int nextSize = Math.max(required, buf.length << 1);
        buf = Arrays.copyOf(buf, nextSize);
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
