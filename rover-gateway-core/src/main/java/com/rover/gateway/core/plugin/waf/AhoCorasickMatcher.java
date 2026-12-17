package com.rover.gateway.core.plugin.waf;

import com.rover.common.util.Checks;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 零依赖、确定性线性时间 O(n) 的 Aho-Corasick 自动机（全量 DFA 转移表 + 压缩输出链）。
 *
 * <p>核心设计保障：
 * <ul>
 *   <li><b>绝对免疫 ReDoS</b>：编译期通过 BFS 补全所有失配转移（DFA 化）并压缩输出链，热路径每个字节仅执行一次查表，
 *       无回溯、无失配 while 循环，最坏时间复杂度严格为 O(input.length)，与规则条数及对抗载荷形态无关。</li>
 *   <li><b>极致缓存友好与热路径零分配</b>：编译期将 ASCII 大写 {@code 'A'..'Z'} 直接折叠进 DFA 转移表；
 *       状态数小于 65,536 时使用紧凑 {@code char[]} 转移表将内存占用减半以提升 L1/L2 命中率；
 *       运行时先利用 {@link String#indexOf(int, int)} 跳过无 {@code %} 路径的 URL 解码分支，进入纯 ASCII 紧循环。</li>
 * </ul>
 */
public final class AhoCorasickMatcher {

    private static final int ASCII_ALPHABET = 128;
    private static final int BYTE_ALPHABET = 256;
    private static final int ASCII_SHIFT = 7;
    private static final int BYTE_SHIFT = 8;
    private static final int ASCII_UPPER_START = 'A';
    private static final int ASCII_UPPER_END = 'Z';
    private static final int ASCII_CASE_DELTA = 'a' - 'A';
    private static final int COMPACT_STATE_LIMIT = 65536;
    private static final int NO_MATCH = -1;

    private final char[] compactTransitions;
    private final int[] wideTransitions;
    private final int[] outputs;
    private final WafRule[] rules;
    private final int stateShift;
    private final boolean hasNonAsciiPatterns;
    private final int stateCount;

    private AhoCorasickMatcher(
            char[] compactTransitions,
            int[] wideTransitions,
            int[] outputs,
            WafRule[] rules,
            int stateShift,
            boolean hasNonAsciiPatterns,
            int stateCount) {
        this.compactTransitions = compactTransitions;
        this.wideTransitions = wideTransitions;
        this.outputs = outputs;
        this.rules = rules;
        this.stateShift = stateShift;
        this.hasNonAsciiPatterns = hasNonAsciiPatterns;
        this.stateCount = stateCount;
    }

    /**
     * 编译一组原始规则为不可变自动机。重复的归一化模式保留最先声明的规则分类。
     *
     * @param rawRules 待编译规则列表（不能为空）
     * @return 不可变、线程安全的自动机实例
     */
    public static AhoCorasickMatcher compile(Collection<WafRule> rawRules) {
        Checks.isNotNull(rawRules, () -> new IllegalArgumentException("WAF 规则集合不能为 null"));
        Map<String, WafRule> deduped = new LinkedHashMap<>(rawRules.size());
        boolean nonAscii = false;
        for (WafRule rule : rawRules) {
            Checks.isNotNull(rule, () -> new IllegalArgumentException("WAF 规则不能为 null"));
            String normalized = normalizePattern(rule.pattern());
            Checks.isTrue(!normalized.isEmpty(), () -> new IllegalArgumentException("WAF 规则模式归一化后不能为空"));
            if (!deduped.containsKey(normalized)) {
                WafRule compiledRule = WafRule.of(rule.category(), normalized);
                deduped.put(normalized, compiledRule);
                if (!nonAscii && containsNonAscii(normalized)) {
                    nonAscii = true;
                }
            }
        }
        Checks.isTrue(!deduped.isEmpty(), () -> new IllegalArgumentException("WAF 自动机至少需要一条有效规则"));

        WafRule[] compiledRules = deduped.values().toArray(new WafRule[0]);
        int alphabet = nonAscii ? BYTE_ALPHABET : ASCII_ALPHABET;
        int shift = nonAscii ? BYTE_SHIFT : ASCII_SHIFT;

        List<int[]> trie = new ArrayList<>();
        List<Integer> rawOutputs = new ArrayList<>();
        trie.add(new int[alphabet]);
        rawOutputs.add(NO_MATCH);

        for (int ruleIndex = 0; ruleIndex < compiledRules.length; ruleIndex++) {
            byte[] patternBytes = compiledRules[ruleIndex].pattern().getBytes(StandardCharsets.UTF_8);
            int state = 0;
            for (byte b : patternBytes) {
                int sym = b & 0xFF;
                int[] row = trie.get(state);
                int next = row[sym];
                if (next == 0) {
                    next = trie.size();
                    row[sym] = next;
                    trie.add(new int[alphabet]);
                    rawOutputs.add(NO_MATCH);
                }
                state = next;
            }
            if (rawOutputs.get(state) == NO_MATCH) {
                rawOutputs.set(state, ruleIndex);
            }
        }

        int totalStates = trie.size();
        int[] transitions = new int[totalStates << shift];
        int[] outputs = new int[totalStates];
        for (int s = 0; s < totalStates; s++) {
            System.arraycopy(trie.get(s), 0, transitions, s << shift, alphabet);
            outputs[s] = rawOutputs.get(s);
        }

        // BFS 补全失配转移（DFA 化）并压缩输出链：保证每个状态转移 O(1) 且不漏掉后缀子模式。
        int[] fail = new int[totalStates];
        int[] queue = new int[totalStates];
        int head = 0;
        int tail = 0;
        for (int sym = 0; sym < alphabet; sym++) {
            int child = transitions[sym];
            if (child != 0) {
                fail[child] = 0;
                queue[tail++] = child;
            }
        }
        while (head < tail) {
            int current = queue[head++];
            int currentBase = current << shift;
            int failBase = fail[current] << shift;
            for (int sym = 0; sym < alphabet; sym++) {
                int child = transitions[currentBase + sym];
                if (child != 0) {
                    int childFail = transitions[failBase + sym];
                    fail[child] = childFail;
                    if (outputs[child] == NO_MATCH) {
                        outputs[child] = outputs[childFail];
                    }
                    queue[tail++] = child;
                } else {
                    transitions[currentBase + sym] = transitions[failBase + sym];
                }
            }
        }

        // 编译期将 'A'..'Z' 转移直接折叠到对应小写字母，彻底消除热路径每字符的大小写分支。
        for (int s = 0; s < totalStates; s++) {
            int base = s << shift;
            for (int upper = ASCII_UPPER_START; upper <= ASCII_UPPER_END; upper++) {
                transitions[base + upper] = transitions[base + upper + ASCII_CASE_DELTA];
            }
        }

        if (totalStates < COMPACT_STATE_LIMIT) {
            char[] compact = new char[transitions.length];
            for (int i = 0; i < transitions.length; i++) {
                compact[i] = (char) transitions[i];
            }
            return new AhoCorasickMatcher(compact, null, outputs, compiledRules, shift, nonAscii, totalStates);
        }
        return new AhoCorasickMatcher(null, transitions, outputs, compiledRules, shift, nonAscii, totalStates);
    }

    /** 扫描完整文本（启用 URL 百分号解码，不将 '+' 视为空格，不限长度）。 */
    public WafRule findFirst(CharSequence text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        return findFirst(text, 0, text.length(), 0, true, false);
    }

    /**
     * 在零堆分配的单次线性遍历中查找首个命中规则。
     *
     * @param text        待扫描文本（支持直接传完整 URI 并用起止下标切片，避免 {@code substring} 分配）
     * @param start       起始下标（含）
     * @param end         结束下标（不含）
     * @param maxChars    最多检查的原始字符数；{@code <= 0} 表示不截断
     * @param decodeUrl   是否就地执行 URL 百分号解码（含单层 {@code %25XX} 双重编码还原）
     * @param plusAsSpace 是否将未转义的 {@code +} 视为空格（仅用于 Query 串）
     * @return 首个命中的 {@link WafRule}，未命中返回 {@code null}
     */
    public WafRule findFirst(
            CharSequence text,
            int start,
            int end,
            int maxChars,
            boolean decodeUrl,
            boolean plusAsSpace) {
        if (text == null || rules.length == 0) {
            return null;
        }
        int length = text.length();
        int from = Math.max(0, start);
        int to = Math.min(length, end);
        if (from >= to) {
            return null;
        }
        if (maxChars > 0 && to - from > maxChars) {
            to = from + maxChars;
        }

        boolean needsPercentDecode = false;
        if (decodeUrl) {
            if (text instanceof String str) {
                int firstPercent = str.indexOf('%', from);
                needsPercentDecode = firstPercent >= 0 && firstPercent < to;
            } else {
                needsPercentDecode = true;
            }
        }

        if (compactTransitions != null) {
            if (!needsPercentDecode) {
                if (text instanceof String str) {
                    return findFirstCompactNoPercent(str, from, to, plusAsSpace);
                }
                return findFirstCompactNoPercent(text, from, to, plusAsSpace);
            }
            return findFirstCompactWithPercent(text, from, to, plusAsSpace);
        }
        return findFirstWide(text, from, to, needsPercentDecode, plusAsSpace);
    }

    /** 自动机当前状态总数（用于测试与内存诊断）。 */
    public int stateCount() {
        return stateCount;
    }

    /** 已编译规则条数。 */
    public int ruleCount() {
        return rules.length;
    }

    /** 当前是否启用紧凑 16 位 {@code char[]} 转移表（状态数小于 65,536 时启用）。 */
    boolean usesCompactTable() {
        return compactTransitions != null;
    }

    private WafRule findFirstCompactNoPercent(String text, int from, int to, boolean plusAsSpace) {
        final char[] trans = this.compactTransitions;
        final int[] out = this.outputs;
        final int shift = this.stateShift;
        final boolean nonAsciiEnabled = this.hasNonAsciiPatterns;

        int state = 0;
        boolean prevSpace = false;
        int i = from;
        while (i < to) {
            char ch = text.charAt(i++);
            if (ch < ASCII_ALPHABET) {
                if (ch > ' ' && (!plusAsSpace || ch != '+')) {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                } else if (isAsciiWhitespace(ch) || (plusAsSpace && ch == '+')) {
                    if (prevSpace) {
                        continue;
                    }
                    prevSpace = true;
                    state = trans[(state << shift) + ' '];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                } else {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                }
            } else {
                prevSpace = false;
                if (!nonAsciiEnabled) {
                    state = 0;
                } else {
                    int codePoint = ch;
                    if (Character.isHighSurrogate(ch) && i < to && Character.isLowSurrogate(text.charAt(i))) {
                        codePoint = Character.toCodePoint(ch, text.charAt(i));
                        i++;
                    }
                    state = advanceUnicodeCompact(Character.toLowerCase(codePoint), state, trans, out, shift);
                    if (state < 0) {
                        return rules[-state - 1];
                    }
                }
            }
        }
        return null;
    }

    private WafRule findFirstCompactNoPercent(CharSequence text, int from, int to, boolean plusAsSpace) {
        final char[] trans = this.compactTransitions;
        final int[] out = this.outputs;
        final int shift = this.stateShift;
        final boolean nonAsciiEnabled = this.hasNonAsciiPatterns;

        int state = 0;
        boolean prevSpace = false;
        int i = from;
        while (i < to) {
            char ch = text.charAt(i++);
            if (ch < ASCII_ALPHABET) {
                if (ch > ' ' && (!plusAsSpace || ch != '+')) {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                } else if (isAsciiWhitespace(ch) || (plusAsSpace && ch == '+')) {
                    if (prevSpace) {
                        continue;
                    }
                    prevSpace = true;
                    state = trans[(state << shift) + ' '];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                } else {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                    int hit = out[state];
                    if (hit >= 0) {
                        return rules[hit];
                    }
                }
            } else {
                prevSpace = false;
                if (!nonAsciiEnabled) {
                    state = 0;
                } else {
                    int codePoint = ch;
                    if (Character.isHighSurrogate(ch) && i < to && Character.isLowSurrogate(text.charAt(i))) {
                        codePoint = Character.toCodePoint(ch, text.charAt(i));
                        i++;
                    }
                    state = advanceUnicodeCompact(Character.toLowerCase(codePoint), state, trans, out, shift);
                    if (state < 0) {
                        return rules[-state - 1];
                    }
                }
            }
        }
        return null;
    }

    private WafRule findFirstCompactWithPercent(CharSequence text, int from, int to, boolean plusAsSpace) {
        final char[] trans = this.compactTransitions;
        final int[] out = this.outputs;
        final int shift = this.stateShift;
        final boolean nonAsciiEnabled = this.hasNonAsciiPatterns;

        int state = 0;
        boolean prevSpace = false;
        int i = from;

        while (i < to) {
            char ch = text.charAt(i);
            if (ch == '%' && i + 2 < to) {
                int hi = hexDigit(text.charAt(i + 1));
                int lo = hexDigit(text.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    int decoded = (hi << 4) | lo;
                    i += 3;
                    // 处理常见绕过手法：双重 URL 编码（如 %252e%252e%252f -> %2e%2e%2f -> ../）。
                    if (decoded == '%' && i + 1 < to) {
                        int hi2 = hexDigit(text.charAt(i));
                        int lo2 = hexDigit(text.charAt(i + 1));
                        if (hi2 >= 0 && lo2 >= 0) {
                            decoded = (hi2 << 4) | lo2;
                            i += 2;
                        }
                    }
                    if (decoded < ASCII_ALPHABET) {
                        if (isAsciiWhitespace(decoded)) {
                            if (prevSpace) {
                                continue;
                            }
                            prevSpace = true;
                            state = trans[(state << shift) + ' '];
                        } else {
                            prevSpace = false;
                            state = trans[(state << shift) + decoded];
                        }
                        int hit = out[state];
                        if (hit >= 0) {
                            return rules[hit];
                        }
                    } else {
                        prevSpace = false;
                        if (nonAsciiEnabled) {
                            state = trans[(state << shift) + decoded];
                            int hit = out[state];
                            if (hit >= 0) {
                                return rules[hit];
                            }
                        } else {
                            state = 0;
                        }
                    }
                    continue;
                }
            }

            i++;
            if (ch < ASCII_ALPHABET) {
                if (ch > ' ' && (!plusAsSpace || ch != '+')) {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                } else if (isAsciiWhitespace(ch) || (plusAsSpace && ch == '+')) {
                    if (prevSpace) {
                        continue;
                    }
                    prevSpace = true;
                    state = trans[(state << shift) + ' '];
                } else {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                }
                int hit = out[state];
                if (hit >= 0) {
                    return rules[hit];
                }
            } else {
                prevSpace = false;
                if (!nonAsciiEnabled) {
                    state = 0;
                } else {
                    int codePoint = ch;
                    if (Character.isHighSurrogate(ch) && i < to && Character.isLowSurrogate(text.charAt(i))) {
                        codePoint = Character.toCodePoint(ch, text.charAt(i));
                        i++;
                    }
                    state = advanceUnicodeCompact(Character.toLowerCase(codePoint), state, trans, out, shift);
                    if (state < 0) {
                        return rules[-state - 1];
                    }
                }
            }
        }
        return null;
    }

    private WafRule findFirstWide(
            CharSequence text,
            int from,
            int to,
            boolean decodeUrl,
            boolean plusAsSpace) {
        final int[] trans = this.wideTransitions;
        final int[] out = this.outputs;
        final int shift = this.stateShift;
        final boolean nonAsciiEnabled = this.hasNonAsciiPatterns;

        int state = 0;
        boolean prevSpace = false;
        int i = from;

        while (i < to) {
            char ch = text.charAt(i);
            if (decodeUrl && ch == '%' && i + 2 < to) {
                int hi = hexDigit(text.charAt(i + 1));
                int lo = hexDigit(text.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    int decoded = (hi << 4) | lo;
                    i += 3;
                    if (decoded == '%' && i + 1 < to) {
                        int hi2 = hexDigit(text.charAt(i));
                        int lo2 = hexDigit(text.charAt(i + 1));
                        if (hi2 >= 0 && lo2 >= 0) {
                            decoded = (hi2 << 4) | lo2;
                            i += 2;
                        }
                    }
                    if (decoded < ASCII_ALPHABET) {
                        if (isAsciiWhitespace(decoded)) {
                            if (prevSpace) {
                                continue;
                            }
                            prevSpace = true;
                            state = trans[(state << shift) + ' '];
                        } else {
                            prevSpace = false;
                            state = trans[(state << shift) + decoded];
                        }
                        int hit = out[state];
                        if (hit >= 0) {
                            return rules[hit];
                        }
                    } else {
                        prevSpace = false;
                        if (nonAsciiEnabled) {
                            state = trans[(state << shift) + decoded];
                            int hit = out[state];
                            if (hit >= 0) {
                                return rules[hit];
                            }
                        } else {
                            state = 0;
                        }
                    }
                    continue;
                }
            }

            i++;
            if (ch < ASCII_ALPHABET) {
                if (ch > ' ' && (!plusAsSpace || ch != '+')) {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                } else if (isAsciiWhitespace(ch) || (plusAsSpace && ch == '+')) {
                    if (prevSpace) {
                        continue;
                    }
                    prevSpace = true;
                    state = trans[(state << shift) + ' '];
                } else {
                    prevSpace = false;
                    state = trans[(state << shift) + ch];
                }
                int hit = out[state];
                if (hit >= 0) {
                    return rules[hit];
                }
            } else {
                prevSpace = false;
                if (!nonAsciiEnabled) {
                    state = 0;
                } else {
                    int codePoint = ch;
                    if (Character.isHighSurrogate(ch) && i < to && Character.isLowSurrogate(text.charAt(i))) {
                        codePoint = Character.toCodePoint(ch, text.charAt(i));
                        i++;
                    }
                    state = advanceUnicodeWide(Character.toLowerCase(codePoint), state, trans, out, shift);
                    if (state < 0) {
                        return rules[-state - 1];
                    }
                }
            }
        }
        return null;
    }

    /** 将单个非 ASCII Unicode 码点就地按 UTF-8 编码推进紧凑自动机（零字节数组分配）。 */
    private static int advanceUnicodeCompact(int cp, int state, char[] trans, int[] out, int shift) {
        if (cp < 0x80) {
            int sym = isAsciiWhitespace(cp) ? ' ' : cp;
            state = trans[(state << shift) + sym];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        if (cp < 0x800) {
            state = trans[(state << shift) + (0xC0 | (cp >> 6))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        if (cp < 0x10000) {
            state = trans[(state << shift) + (0xE0 | (cp >> 12))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | ((cp >> 6) & 0x3F))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        state = trans[(state << shift) + (0xF0 | (cp >> 18))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | ((cp >> 12) & 0x3F))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | ((cp >> 6) & 0x3F))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
        int hit = out[state];
        return hit >= 0 ? -(hit + 1) : state;
    }

    /** 将单个非 ASCII Unicode 码点就地按 UTF-8 编码推进 32 位自动机（零字节数组分配）。 */
    private static int advanceUnicodeWide(int cp, int state, int[] trans, int[] out, int shift) {
        if (cp < 0x80) {
            int sym = isAsciiWhitespace(cp) ? ' ' : cp;
            state = trans[(state << shift) + sym];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        if (cp < 0x800) {
            state = trans[(state << shift) + (0xC0 | (cp >> 6))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        if (cp < 0x10000) {
            state = trans[(state << shift) + (0xE0 | (cp >> 12))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | ((cp >> 6) & 0x3F))];
            if (out[state] >= 0) {
                return -(out[state] + 1);
            }
            state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
            int hit = out[state];
            return hit >= 0 ? -(hit + 1) : state;
        }
        state = trans[(state << shift) + (0xF0 | (cp >> 18))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | ((cp >> 12) & 0x3F))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | ((cp >> 6) & 0x3F))];
        if (out[state] >= 0) {
            return -(out[state] + 1);
        }
        state = trans[(state << shift) + (0x80 | (cp & 0x3F))];
        int hit = out[state];
        return hit >= 0 ? -(hit + 1) : state;
    }

    private static boolean isAsciiWhitespace(int b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }

    /** 解析单个十六进制字符，合法返回 0..15，否则返回 -1。 */
    private static int hexDigit(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        if (ch >= 'a' && ch <= 'f') {
            return ch - 'a' + 10;
        }
        if (ch >= 'A' && ch <= 'F') {
            return ch - 'A' + 10;
        }
        return -1;
    }

    /** 模式串编译期归一化：小写化 + 将 Tab/CR/LF 及连续空格折叠为单个空格（保留首尾语义边界空格）。 */
    static String normalizePattern(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean prevSpace = false;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (isAsciiWhitespace(ch)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(ch);
                prevSpace = false;
            }
        }
        return sb.toString();
    }

    private static boolean containsNonAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) >= ASCII_ALPHABET) {
                return true;
            }
        }
        return false;
    }
}
