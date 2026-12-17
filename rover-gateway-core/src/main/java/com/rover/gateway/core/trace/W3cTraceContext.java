package com.rover.gateway.core.trace;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 零正则 W3C Trace Context（{@code traceparent} / {@code tracestate}）解析、继承与生成器。
 *
 * <p>规范格式：{@code 00-<32 hex traceId>-<16 hex spanId>-<2 hex flags>}（总长固定 55 字符）。
 * 热路径采用 256 项双字节十六进制查表 + 单 {@code byte[55]} Latin-1 直构造 {@code outboundTraceparent}，
 * 避免 UTF-16 压缩与多余中间字符串；{@code traceId}/{@code spanId}/{@code parentSpanId}/{@code traceFlags}
 * 仅在实际被读取时按需懒切片。
 */
public final class W3cTraceContext {

    /** W3C 标准入站/出站链路头名称。 */
    public static final String TRACEPARENT_HEADER = "traceparent";

    /** W3C 可选厂商状态透传头名称。 */
    public static final String TRACESTATE_HEADER = "tracestate";

    /** 当前支持的出站 traceparent 版本号。 */
    public static final String VERSION_00 = "00";

    /** 默认采样标志位（bit 0 = 1，sampled）。 */
    public static final String DEFAULT_TRACE_FLAGS = "01";

    private static final String UNSAMPLED_TRACE_FLAGS = "00";

    private static final int TRACEPARENT_LENGTH = 55;
    private static final int VERSION_START = 0;
    private static final int VERSION_END = 2;
    private static final int DASH_1 = 2;
    private static final int TRACE_ID_START = 3;
    private static final int TRACE_ID_END = 35;
    private static final int TRACE_ID_LENGTH = 32;
    private static final int DASH_2 = 35;
    private static final int SPAN_ID_START = 36;
    private static final int SPAN_ID_END = 52;
    private static final int SPAN_ID_LENGTH = 16;
    private static final int DASH_3 = 52;
    private static final int FLAGS_START = 53;
    private static final int FLAGS_END = 55;
    private static final int FLAGS_LENGTH = 2;
    private static final int HEX_LONG_CHARS = 16;
    private static final int BYTE_TABLE_SIZE = 256;
    private static final int ASCII_TABLE_SIZE = 128;
    private static final int BYTE_MASK = 0xFF;
    private static final int NIBBLE_MASK = 0x0F;
    private static final int NIBBLE_SHIFT = 4;

    /** 256 项双字节十六进制编码表：每字节一次查表输出高低两位 ASCII hex，省去循环移位与字符压缩。 */
    private static final byte[] HEX_PAIR_HIGH = new byte[BYTE_TABLE_SIZE];
    private static final byte[] HEX_PAIR_LOW = new byte[BYTE_TABLE_SIZE];

    /** 128 项小写十六进制解码表：合法小写 hex 返回 0..15，其余返回 -1。 */
    private static final byte[] HEX_VALUES = new byte[ASCII_TABLE_SIZE];

    static {
        byte[] digits = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < BYTE_TABLE_SIZE; i++) {
            HEX_PAIR_HIGH[i] = digits[(i >>> NIBBLE_SHIFT) & NIBBLE_MASK];
            HEX_PAIR_LOW[i] = digits[i & NIBBLE_MASK];
        }
        Arrays.fill(HEX_VALUES, (byte) -1);
        for (int c = '0'; c <= '9'; c++) {
            HEX_VALUES[c] = (byte) (c - '0');
        }
        for (int c = 'a'; c <= 'f'; c++) {
            HEX_VALUES[c] = (byte) (c - 'a' + 10);
        }
    }

    private final String outboundTraceparent;
    private final String incomingTraceparent;
    private final String traceState;
    private final boolean sampled;

    /** 懒切片缓存字段：String 本身不可变（final 字段），多线程良性竞争下安全可读。 */
    private String traceId;
    private String spanId;
    private String parentSpanId;
    private String traceFlags;

    private W3cTraceContext(
            String outboundTraceparent,
            String incomingTraceparent,
            String traceState,
            boolean sampled) {
        this.outboundTraceparent = outboundTraceparent;
        this.incomingTraceparent = incomingTraceparent;
        this.traceState = traceState;
        this.sampled = sampled;
    }

    /** 基于入站 {@code traceparent} 解析或创建链路上下文。 */
    public static W3cTraceContext fromIncoming(String traceparent) {
        return fromIncoming(traceparent, null);
    }

    /**
     * 基于入站 {@code traceparent} 与可选 {@code tracestate} 解析或创建链路上下文：
     * <ul>
     *     <li>入站 {@code traceparent} 合法时：继承 {@code traceId} 与 {@code traceFlags}，
     *         将入站 {@code spanId} 记为 {@code parentSpanId}，并为本跳生成新的非零 16 位 hex {@code spanId}。</li>
     *     <li>入站缺失或非法时：生成全新非零 32 位 {@code traceId} 与 16 位 {@code spanId}，
     *         {@code parentSpanId = null}，{@code traceFlags = "01"}。</li>
     * </ul>
     */
    public static W3cTraceContext fromIncoming(String traceparent, String tracestate) {
        if (isValidTraceparent(traceparent)) {
            return fromValidatedIncoming(traceparent, tracestate);
        }
        return fresh(tracestate);
    }

    /**
     * 基于已通过 {@link #isValidTraceparent(String)} 校验的入站 {@code traceparent} 直接构造上下文，
     * 避免调用方重复查头与二次校验。
     */
    public static W3cTraceContext fromValidatedIncoming(String validTraceparent, String tracestate) {
        if (validTraceparent == null || validTraceparent.length() != TRACEPARENT_LENGTH) {
            return fresh(tracestate);
        }
        long spanId = nextNonZeroLong();
        String outbound = buildInheritedTraceparent(validTraceparent, spanId);
        boolean isSampled = (hexDigitValue(validTraceparent.charAt(FLAGS_START + 1)) & 1) != 0;
        return new W3cTraceContext(outbound, validTraceparent, normalizeTraceState(tracestate), isSampled);
    }

    /** 直接生成全新根链路上下文（{@code parentSpanId = null}，{@code flags = "01"}）。 */
    public static W3cTraceContext fresh() {
        return fresh(null);
    }

    /** 直接生成全新根链路上下文并保留可选 {@code tracestate}。 */
    public static W3cTraceContext fresh(String tracestate) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long traceHigh = random.nextLong();
        long traceLow = random.nextLong();
        while (traceHigh == 0L && traceLow == 0L) {
            traceLow = random.nextLong();
        }
        long spanId = random.nextLong();
        while (spanId == 0L) {
            spanId = random.nextLong();
        }
        String outbound = buildFreshTraceparent(traceHigh, traceLow, spanId);
        return new W3cTraceContext(outbound, null, normalizeTraceState(tracestate), true);
    }

    /**
     * 严格校验 W3C {@code traceparent}：
     * 固定 55 字符、连字符位于 2/35/52、全小写十六进制、拒绝版本 {@code ff}、拒绝全零 {@code traceId} 与全零 {@code spanId}。
     */
    public static boolean isValidTraceparent(String traceparent) {
        if (traceparent == null || traceparent.length() != TRACEPARENT_LENGTH) {
            return false;
        }
        if (traceparent.charAt(DASH_1) != '-'
                || traceparent.charAt(DASH_2) != '-'
                || traceparent.charAt(DASH_3) != '-') {
            return false;
        }
        if (!isValidHexSegment(traceparent, VERSION_START, VERSION_END, false)) {
            return false;
        }
        if (traceparent.charAt(VERSION_START) == 'f' && traceparent.charAt(VERSION_START + 1) == 'f') {
            return false;
        }
        if (!isValidHexSegment(traceparent, TRACE_ID_START, TRACE_ID_END, true)) {
            return false;
        }
        if (!isValidHexSegment(traceparent, SPAN_ID_START, SPAN_ID_END, true)) {
            return false;
        }
        return isValidHexSegment(traceparent, FLAGS_START, FLAGS_END, false);
    }

    /** 生成保证非零的 32 位小写十六进制 {@code traceId}。 */
    public static String generateTraceId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long high = random.nextLong();
        long low = random.nextLong();
        while (high == 0L && low == 0L) {
            low = random.nextLong();
        }
        byte[] buf = new byte[TRACE_ID_LENGTH];
        writeHexLong(buf, 0, high);
        writeHexLong(buf, HEX_LONG_CHARS, low);
        return new String(buf, StandardCharsets.ISO_8859_1);
    }

    /** 生成保证非零的 16 位小写十六进制 {@code spanId}。 */
    public static String generateSpanId() {
        long value = nextNonZeroLong();
        byte[] buf = new byte[SPAN_ID_LENGTH];
        writeHexLong(buf, 0, value);
        return new String(buf, StandardCharsets.ISO_8859_1);
    }

    /** 格式化标准出站 {@code traceparent}（{@code 00-<traceId>-<spanId>-<flags>}）。 */
    public static String formatTraceparent(String traceId, String spanId, String traceFlags) {
        byte[] out = new byte[TRACEPARENT_LENGTH];
        out[0] = '0';
        out[1] = '0';
        out[DASH_1] = '-';
        copyAscii(traceId, 0, TRACE_ID_LENGTH, out, TRACE_ID_START);
        out[DASH_2] = '-';
        copyAscii(spanId, 0, SPAN_ID_LENGTH, out, SPAN_ID_START);
        out[DASH_3] = '-';
        copyAscii(traceFlags, 0, FLAGS_LENGTH, out, FLAGS_START);
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    public String traceId() {
        String value = traceId;
        if (value == null) {
            value = outboundTraceparent.substring(TRACE_ID_START, TRACE_ID_END);
            traceId = value;
        }
        return value;
    }

    public String spanId() {
        String value = spanId;
        if (value == null) {
            value = outboundTraceparent.substring(SPAN_ID_START, SPAN_ID_END);
            spanId = value;
        }
        return value;
    }

    public String parentSpanId() {
        if (incomingTraceparent == null) {
            return null;
        }
        String value = parentSpanId;
        if (value == null) {
            value = incomingTraceparent.substring(SPAN_ID_START, SPAN_ID_END);
            parentSpanId = value;
        }
        return value;
    }

    public String traceFlags() {
        String value = traceFlags;
        if (value == null) {
            char high = outboundTraceparent.charAt(FLAGS_START);
            char low = outboundTraceparent.charAt(FLAGS_START + 1);
            if (high == '0' && low == '1') {
                value = DEFAULT_TRACE_FLAGS;
            } else if (high == '0' && low == '0') {
                value = UNSAMPLED_TRACE_FLAGS;
            } else {
                value = outboundTraceparent.substring(FLAGS_START, FLAGS_END);
            }
            traceFlags = value;
        }
        return value;
    }

    public String traceState() {
        return traceState;
    }

    public String outboundTraceparent() {
        return outboundTraceparent;
    }

    /** 是否从合法入站 {@code traceparent} 继承而来。 */
    public boolean isInherited() {
        return incomingTraceparent != null;
    }

    /** W3C trace-flags 最低位（sampled bit）是否置 1。 */
    public boolean isSampled() {
        return sampled;
    }

    private static long nextNonZeroLong() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long value = random.nextLong();
        while (value == 0L) {
            value = random.nextLong();
        }
        return value;
    }

    private static String buildFreshTraceparent(long traceHigh, long traceLow, long spanId) {
        byte[] out = new byte[TRACEPARENT_LENGTH];
        out[0] = '0';
        out[1] = '0';
        out[DASH_1] = '-';
        writeHexLong(out, TRACE_ID_START, traceHigh);
        writeHexLong(out, TRACE_ID_START + HEX_LONG_CHARS, traceLow);
        out[DASH_2] = '-';
        writeHexLong(out, SPAN_ID_START, spanId);
        out[DASH_3] = '-';
        out[FLAGS_START] = '0';
        out[FLAGS_START + 1] = '1';
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    private static String buildInheritedTraceparent(String incomingTraceparent, long spanId) {
        byte[] out = new byte[TRACEPARENT_LENGTH];
        out[0] = '0';
        out[1] = '0';
        out[DASH_1] = '-';
        copyAscii(incomingTraceparent, TRACE_ID_START, TRACE_ID_END, out, TRACE_ID_START);
        out[DASH_2] = '-';
        writeHexLong(out, SPAN_ID_START, spanId);
        out[DASH_3] = '-';
        out[FLAGS_START] = (byte) incomingTraceparent.charAt(FLAGS_START);
        out[FLAGS_START + 1] = (byte) incomingTraceparent.charAt(FLAGS_START + 1);
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    private static void copyAscii(String src, int srcStart, int srcEnd, byte[] dest, int destOffset) {
        int pos = destOffset;
        for (int i = srcStart; i < srcEnd; i++) {
            dest[pos++] = (byte) src.charAt(i);
        }
    }

    private static boolean isValidHexSegment(String input, int start, int end, boolean rejectAllZero) {
        int nonZeroMask = 0;
        for (int i = start; i < end; i++) {
            char ch = input.charAt(i);
            if (ch >= ASCII_TABLE_SIZE || HEX_VALUES[ch] < 0) {
                return false;
            }
            nonZeroMask |= ch ^ '0';
        }
        return !rejectAllZero || nonZeroMask != 0;
    }

    private static void writeHexLong(byte[] dest, int offset, long value) {
        int b0 = (int) (value >>> 56) & BYTE_MASK;
        int b1 = (int) (value >>> 48) & BYTE_MASK;
        int b2 = (int) (value >>> 40) & BYTE_MASK;
        int b3 = (int) (value >>> 32) & BYTE_MASK;
        int b4 = (int) (value >>> 24) & BYTE_MASK;
        int b5 = (int) (value >>> 16) & BYTE_MASK;
        int b6 = (int) (value >>> 8) & BYTE_MASK;
        int b7 = (int) value & BYTE_MASK;
        dest[offset] = HEX_PAIR_HIGH[b0];
        dest[offset + 1] = HEX_PAIR_LOW[b0];
        dest[offset + 2] = HEX_PAIR_HIGH[b1];
        dest[offset + 3] = HEX_PAIR_LOW[b1];
        dest[offset + 4] = HEX_PAIR_HIGH[b2];
        dest[offset + 5] = HEX_PAIR_LOW[b2];
        dest[offset + 6] = HEX_PAIR_HIGH[b3];
        dest[offset + 7] = HEX_PAIR_LOW[b3];
        dest[offset + 8] = HEX_PAIR_HIGH[b4];
        dest[offset + 9] = HEX_PAIR_LOW[b4];
        dest[offset + 10] = HEX_PAIR_HIGH[b5];
        dest[offset + 11] = HEX_PAIR_LOW[b5];
        dest[offset + 12] = HEX_PAIR_HIGH[b6];
        dest[offset + 13] = HEX_PAIR_LOW[b6];
        dest[offset + 14] = HEX_PAIR_HIGH[b7];
        dest[offset + 15] = HEX_PAIR_LOW[b7];
    }

    private static int hexDigitValue(char ch) {
        return ch < ASCII_TABLE_SIZE ? HEX_VALUES[ch] : -1;
    }

    private static String normalizeTraceState(String raw) {
        return raw == null || raw.isBlank() ? null : raw;
    }
}
