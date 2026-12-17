package com.rover.gateway.core.plugin.waf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link AhoCorasickMatcher} 单元测试：验证失配链、压缩输出链、大小写折叠、
 * URL 百分号解码、空白归一、UTF-8 自定义关键词及边界切片行为。
 */
class AhoCorasickMatcherTest {

    @Test
    void matchesSuffixPatternViaCompressedOutputLink() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("test", "abcd"),
                WafRule.of("test", "bc")));

        WafRule hit = matcher.findFirst("xxabce");
        assertNotNull(hit);
        assertEquals("bc", hit.pattern());
        assertEquals("test:bc", hit.hitLabel());
        assertNull(matcher.findFirst("xxabde"));
    }

    @Test
    void handlesCaseInsensitiveAndUrlPercentDecodingInSinglePass() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("sqli", "union select"),
                WafRule.of("sqli", "' or '1'='1"),
                WafRule.of("path-traversal", "../"),
                WafRule.of("xss", "<script")));

        assertEquals("union select", matcher.findFirst("id=1 UnIoN SeLeCt * FROM t").pattern());
        assertEquals("union select", matcher.findFirst("id=1%20UNION%09SELECT%201").pattern());
        assertEquals("' or '1'='1", matcher.findFirst("u=%27%20Or%20%271%27%3d%271").pattern());
        assertEquals("../", matcher.findFirst("/static/%2e%2e%2fetc/passwd").pattern());
        assertEquals("../", matcher.findFirst("/static/%252e%252e%252fetc/passwd").pattern());
        assertEquals("<script", matcher.findFirst("q=%3cScRiPt%3ealert(1)").pattern());
    }

    @Test
    void distinguishesPlusAsSpaceInQueryVersusPathAndEncodedPlus() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("sqli", "union select")));

        String query = "q=1+union+select+password";
        assertNotNull(matcher.findFirst(query, 0, query.length(), 0, true, true));
        assertNull(matcher.findFirst(query, 0, query.length(), 0, true, false));

        // %2b 表示字面量 '+'，即使在 query 模式下也不应被当成空格。
        String encodedPlus = "q=1+union%2bselect+password";
        assertNull(matcher.findFirst(encodedPlus, 0, encodedPlus.length(), 0, true, true));
    }

    @Test
    void handlesMalformedPercentSequencesSafelyWithoutThrowing() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("xss", "<script")));

        assertNull(matcher.findFirst("100%ZZ%2%"));
        assertNull(matcher.findFirst("%"));
        assertEquals("<script", matcher.findFirst("100%ZZ%3cscript%").pattern());
    }

    @Test
    void supportsUtf8NonAsciiCustomKeywordsRawAndPercentEncoded() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("custom", "敏感口令"),
                WafRule.of("custom", "café")));

        assertEquals("敏感口令", matcher.findFirst("header=包含敏感口令的内容").pattern());
        // "敏感口令" 的 UTF-8 百分号编码：%E6%95%8F%E6%84%9F%E5%8F%A3%E4%BB%A4
        assertEquals("敏感口令", matcher.findFirst("q=%E6%95%8F%E6%84%9F%E5%8F%A3%E4%BB%A4").pattern());
        assertEquals("café", matcher.findFirst("shop=CAFÉ-menu").pattern());
        assertNull(matcher.findFirst("q=正常中文业务请求"));
    }

    @Test
    void respectsSliceBoundsAndMaxCharsLimit() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("xss", "<script")));

        String uri = "/api/safe?q=<script>alert(1)</script>";
        int qIdx = uri.indexOf('?');
        assertNull(matcher.findFirst(uri, 0, qIdx, 0, true, false));
        assertNotNull(matcher.findFirst(uri, qIdx + 1, uri.length(), 0, true, true));

        String padded = "a".repeat(120) + "<script>";
        assertNull(matcher.findFirst(padded, 0, padded.length(), 100, true, false));
        assertNotNull(matcher.findFirst(padded, 0, padded.length(), 150, true, false));
    }

    @Test
    void rejectsEmptyRuleSetAndReportsCompiledStats() {
        assertThrows(IllegalArgumentException.class, () -> AhoCorasickMatcher.compile(List.of()));

        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("sqli", "union select"),
                WafRule.of("custom", "UNION   SELECT")));
        // 重复归一化模式应自动去重并保留首条规则分类
        assertEquals(1, matcher.ruleCount());
        assertTrue(matcher.stateCount() > 1);
        assertTrue(matcher.usesCompactTable(), "状态数小于 65536 时应启用紧凑 char[] 转移表");
        assertEquals("sqli:union select", matcher.findFirst("union select").hitLabel());
    }

    @Test
    void compactCaseFoldedNoPercentAndPercentPathsAreStrictlyEquivalent() {
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(List.of(
                WafRule.of("sqli", "union select"),
                WafRule.of("xss", "<script"),
                WafRule.of("path-traversal", "../")));

        assertTrue(matcher.usesCompactTable());

        // 无 '%' 快路径与含 '%' 慢路径在大小写、连续空白、+ 空格折叠上必须严格等价
        assertEquals("union select", matcher.findFirst("id=1 UNION   \t\r\n  SeLeCt * FROM t").pattern());
        assertEquals("union select", matcher.findFirst("id=1%20UNION%09%0aSeLeCt%20*").pattern());
        assertEquals("union select",
                matcher.findFirst("id=1++UNION++SELECT+1", 0, 21, 0, true, true).pattern());
        assertNull(matcher.findFirst("id=1++UNION++SELECT+1", 0, 21, 0, true, false));

        // 含 '%' 但非有效十六进制时同样正确检测后续大小写攻击串
        assertEquals("<script", matcher.findFirst("100%ZZ<ScRiPt>alert(1)").pattern());
        // 非 String CharSequence（StringBuilder）路径等价
        assertEquals("../", matcher.findFirst(new StringBuilder("/files/..%2fetc/passwd")).pattern());
        assertEquals("union select", matcher.findFirst(new StringBuilder("id=1 UNION SELECT 1")).pattern());
    }
}
