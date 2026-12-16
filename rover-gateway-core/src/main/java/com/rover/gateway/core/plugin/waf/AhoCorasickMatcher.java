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
 *   <li><b>热路径零堆分配</b>：平铺一维 {@code int[]} 转移表（纯 ASCII 规则集为 128 槽/状态，含非 ASCII 规则时自动升级为
 *       256 槽/状态的 UTF-8 字节表），在单次线性扫描内就地完成大小写折叠、URL 百分号解码（含单层双重编码 {@code %25XX}）、
 *       查询串 {@code +} 还原空格以及连续空白折叠。</li>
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
    private static final int NO_MATCH = -1;

    private final int[] transitions;
    private final int[] outputs;
    private final WafRule[] rules;
    private final int stateShift;
    private final boolean hasNonAsciiPatterns;
    private final int stateCount;

    private AhoCorasickMatcher(
            int[] transitions,
            int[] outputs,
            WafRule[] rules,
            int stateShift,
            boolean hasNonAsciiPatterns,
            int stateCount) {
        this.transitions = transitions;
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

        return new AhoCorasickMatcher(transitions, outputs, compiledRules, shift, nonAscii, totalStates);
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

        final int[] trans = this.transitions;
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
                        int folded = foldAsciiByte(decoded);
                        if (folded == ' ') {
                            if (prevSpace) {
                                continue;
                            }
                            prevSpace = true;
                        } else {
                            prevSpace = false;
                        }
                        state = trans[(state << shift) + folded];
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
                int rawByte = (plusAsSpace && ch == '+') ? ' ' : ch;
                int folded = foldAsciiByte(rawByte);
                if (folded == ' ') {
                    if (prevSpace) {
                        continue;
                    }
                    prevSpace = true;
                } else {
                    prevSpace = false;
                }
                state = trans[(state << shift) + folded];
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
                    state = advanceUnicodeCodePoint(Character.toLowerCase(codePoint), state, trans, out, shift);
                    if (state < 0) {
                        return rules[-state - 1];
                    }
                }
            }
        }
        return null;
    }

    /** 自动机当前状态总数（用于测试与内存诊断）。 */
    public int stateCount() {
        return stateCount;
    }

    /** 已编译规则条数。 */
    public int ruleCount() {
        return rules.length;
    }

    /**
     * 将单个非 ASCII Unicode 码点就地按 UTF-8 编码推进自动机（零字节数组分配）。
     * 若命中规则，返回 {@code -(ruleIndex + 1)}；否则返回推进后的新状态号。
     */
    private static int advanceUnicodeCodePoint(int cp, int state, int[] trans, int[] out, int shift) {
        if (cp < 0x80) {
            state = trans[(state << shift) + foldAsciiByte(cp)];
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

    /** 将 ASCII 大写字母折为小写，并将 Tab/CR/LF 统一归并为普通空格以抵御空白混淆。 */
    private static int foldAsciiByte(int b) {
        if (b >= ASCII_UPPER_START && b <= ASCII_UPPER_END) {
            return b + ASCII_CASE_DELTA;
        }
        if (b == '\t' || b == '\r' || b == '\n') {
            return ' ';
        }
        return b;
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
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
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
