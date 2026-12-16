package com.rover.gateway.core.trace;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 零正则 W3C Trace Context（{@code traceparent} / {@code tracestate}）解析、继承与生成器。
 *
 * <p>规范格式：{@code 00-<32 hex traceId>-<16 hex spanId>-<2 hex flags>}（总长固定 55 字符）。
 * 热路径全程采用 char 级扫描与查表十六进制编码，避免正则与 UUID 分配开销。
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
    private static final int HEX_SHIFT = 4;
    private static final long HEX_MASK = 0xFL;

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private final String traceId;
    private final String spanId;
    private final String parentSpanId;
    private final String traceFlags;
    private final String traceState;
    private final String outboundTraceparent;

    private W3cTraceContext(
            String traceId,
            String spanId,
            String parentSpanId,
            String traceFlags,
            String traceState) {
        this.traceId = traceId;
        this.spanId = spanId;
        this.parentSpanId = parentSpanId;
        this.traceFlags = traceFlags;
        this.traceState = traceState;
        this.outboundTraceparent = formatTraceparent(traceId, spanId, traceFlags);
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
        String normalizedState = normalizeTraceState(tracestate);
        if (isValidTraceparent(traceparent)) {
            String inheritedTraceId = traceparent.substring(TRACE_ID_START, TRACE_ID_END);
            String incomingSpanId = traceparent.substring(SPAN_ID_START, SPAN_ID_END);
            String inheritedFlags = traceparent.substring(FLAGS_START, FLAGS_END);
            return new W3cTraceContext(
                    inheritedTraceId,
                    generateSpanId(),
                    incomingSpanId,
                    inheritedFlags,
                    normalizedState);
        }
        return new W3cTraceContext(
                generateTraceId(),
                generateSpanId(),
                null,
                DEFAULT_TRACE_FLAGS,
                normalizedState);
    }

    /** 直接生成全新根链路上下文（{@code parentSpanId = null}，{@code flags = "01"}）。 */
    public static W3cTraceContext fresh() {
        return fresh(null);
    }

    /** 直接生成全新根链路上下文并保留可选 {@code tracestate}。 */
    public static W3cTraceContext fresh(String tracestate) {
        return new W3cTraceContext(
                generateTraceId(),
                generateSpanId(),
                null,
                DEFAULT_TRACE_FLAGS,
                normalizeTraceState(tracestate));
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
        char[] buf = new char[TRACE_ID_LENGTH];
        writeHexLong(buf, 0, high);
        writeHexLong(buf, HEX_LONG_CHARS, low);
        return new String(buf);
    }

    /** 生成保证非零的 16 位小写十六进制 {@code spanId}。 */
    public static String generateSpanId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long value = random.nextLong();
        while (value == 0L) {
            value = random.nextLong();
        }
        char[] buf = new char[SPAN_ID_LENGTH];
        writeHexLong(buf, 0, value);
        return new String(buf);
    }

    /** 格式化标准出站 {@code traceparent}（{@code 00-<traceId>-<spanId>-<flags>}）。 */
    public static String formatTraceparent(String traceId, String spanId, String traceFlags) {
        char[] out = new char[TRACEPARENT_LENGTH];
        out[0] = '0';
        out[1] = '0';
        out[DASH_1] = '-';
        traceId.getChars(0, TRACE_ID_LENGTH, out, TRACE_ID_START);
        out[DASH_2] = '-';
        spanId.getChars(0, SPAN_ID_LENGTH, out, SPAN_ID_START);
        out[DASH_3] = '-';
        traceFlags.getChars(0, FLAGS_LENGTH, out, FLAGS_START);
        return new String(out);
    }

    public String traceId() {
        return traceId;
    }

    public String spanId() {
        return spanId;
    }

    public String parentSpanId() {
        return parentSpanId;
    }

    public String traceFlags() {
        return traceFlags;
    }

    public String traceState() {
        return traceState;
    }

    public String outboundTraceparent() {
        return outboundTraceparent;
    }

    /** 是否从合法入站 {@code traceparent} 继承而来。 */
    public boolean isInherited() {
        return parentSpanId != null;
    }

    /** W3C trace-flags 最低位（sampled bit）是否置 1。 */
    public boolean isSampled() {
        return (hexDigitValue(traceFlags.charAt(1)) & 1) != 0;
    }

    private static boolean isValidHexSegment(String input, int start, int end, boolean rejectAllZero) {
        boolean anyNonZero = false;
        for (int i = start; i < end; i++) {
            char ch = input.charAt(i);
            if ((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f')) {
                if (ch != '0') {
                    anyNonZero = true;
                }
            } else {
                return false;
            }
        }
        return !rejectAllZero || anyNonZero;
    }

    private static void writeHexLong(char[] dest, int offset, long value) {
        long remaining = value;
        for (int i = HEX_LONG_CHARS - 1; i >= 0; i--) {
            dest[offset + i] = HEX_DIGITS[(int) (remaining & HEX_MASK)];
            remaining >>>= HEX_SHIFT;
        }
    }

    private static int hexDigitValue(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        return ch - 'a' + 10;
    }

    private static String normalizeTraceState(String raw) {
        return raw == null || raw.isBlank() ? null : raw;
    }
}
