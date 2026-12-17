package com.rover.gateway.core.plugin.waf;

import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 内置生产级 WAF 规则库：按攻击类型划分 6 组可独立开关的低误报签名集，
 * 所有模式均保持精确语义边界以避免误伤正常业务流量（如常规 REST 路径、Cookie 与标准浏览器头）。
 */
public final class WafRuleSets {

    public static final String SQLI = "sqli";
    public static final String XSS = "xss";
    public static final String PATH_TRAVERSAL = "path-traversal";
    public static final String CMD_INJECTION = "cmd-injection";
    public static final String SSRF = "ssrf";
    public static final String SCANNER = "scanner";
    public static final String CATEGORY_CUSTOM = "custom";

    private static final Map<String, List<String>> BUILTIN_SETS = buildBuiltinSets();
    private static final List<String> ALL_NAMES = List.copyOf(BUILTIN_SETS.keySet());

    private WafRuleSets() {
    }

    /** 返回全部内置规则集名称（保持稳定顺序）。 */
    public static List<String> allNames() {
        return ALL_NAMES;
    }

    /** 返回合法内置规则集名称集合。 */
    public static Set<String> validNames() {
        return BUILTIN_SETS.keySet();
    }

    /** 校验并归一化单个内置规则集名称，未知名称立即抛出 {@link IllegalArgumentException}。 */
    public static String validateName(String rawName) {
        String normalized = Checks.isNotBlank(
                rawName,
                () -> new IllegalArgumentException("配置项 'rulesets' 中不允许包含空白规则集名"))
                .toLowerCase(Locale.ROOT);
        Checks.isTrue(
                BUILTIN_SETS.containsKey(normalized),
                () -> new IllegalArgumentException(
                        "未知的 WAF 规则集 '" + rawName + "'，支持的内置规则集: " + ALL_NAMES));
        return normalized;
    }

    /** 获取指定内置规则集对应的模式列表（已校验名称）。 */
    public static List<String> patternsOf(String rulesetName) {
        String validated = validateName(rulesetName);
        return BUILTIN_SETS.get(validated);
    }

    /** 按选定内置规则集与自定义关键词汇总全部 {@link WafRule} 列表。 */
    public static List<WafRule> collectRules(List<String> enabledRulesets, List<String> customKeywords) {
        return collectRules(enabledRulesets, customKeywords, List.of());
    }

    /** 按选定内置规则集、自定义关键词与热加载自定义规则汇总全部 {@link WafRule} 列表。 */
    public static List<WafRule> collectRules(
            List<String> enabledRulesets,
            List<String> customKeywords,
            List<WafConfig.CustomRule> customRules) {
        List<WafRule> rules = new ArrayList<>();
        if (enabledRulesets != null) {
            for (String setName : enabledRulesets) {
                String validated = validateName(setName);
                for (String pattern : BUILTIN_SETS.get(validated)) {
                    rules.add(WafRule.of(validated, pattern));
                }
            }
        }
        if (customKeywords != null) {
            for (String keyword : customKeywords) {
                Checks.isTrue(
                        keyword != null && !keyword.isBlank(),
                        () -> new IllegalArgumentException("配置项 'customKeywords' 中的规则不能为空白字符串"));
                rules.add(WafRule.of(CATEGORY_CUSTOM, keyword));
            }
        }
        if (customRules != null) {
            for (WafConfig.CustomRule customRule : customRules) {
                Checks.isNotNull(customRule, () -> new IllegalArgumentException("配置项 'customRules' 中不允许包含 null"));
                rules.add(WafRule.of(customRule.id(), customRule.category(), customRule.pattern()));
            }
        }
        return rules;
    }

    /** 与 {@link AhoCorasickMatcher} 一致的模式归一化：小写化并折叠连续 ASCII 空白。 */
    static String normalizePattern(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean prevSpace = false;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\f') {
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

    private static Map<String, List<String>> buildBuiltinSets() {
        Map<String, List<String>> sets = new LinkedHashMap<>();

        sets.put(SQLI, List.of(
                "union select",
                "union all select",
                "union distinct select",
                "union/*",
                "' or '1'='1",
                "' or 1=1",
                "\" or \"1\"=\"1",
                "\" or 1=1",
                "or 1=1--",
                "' or true--",
                "; drop table",
                "; drop database",
                "; delete from",
                "; truncate table",
                "; insert into",
                "sleep(",
                "pg_sleep(",
                "benchmark(",
                "information_schema",
                "waitfor delay",
                "into outfile",
                "into dumpfile",
                "load_file(",
                "extractvalue(",
                "updatexml(",
                "xp_cmdshell",
                "having 1=1",
                "order by 1--"));

        sets.put(XSS, List.of(
                "<script",
                "</script>",
                "javascript:",
                "vbscript:",
                "onerror=",
                "onload=",
                "onmouseover=",
                "onfocus=",
                "onclick=",
                "document.cookie",
                "document.domain",
                "document.write(",
                "<iframe",
                "<svg/onload",
                "<svg onload",
                "<img/onerror",
                "<body onload",
                "expression(",
                "fromcharcode("));

        sets.put(PATH_TRAVERSAL, List.of(
                "../",
                "..\\",
                "/etc/passwd",
                "/etc/shadow",
                "/etc/hosts",
                "/proc/self/",
                "/proc/version",
                "win.ini",
                "boot.ini",
                "web.config",
                "/.git/config",
                "/.env"));

        // 命令注入规则刻意避免裸 "; id" 等可能与 Cookie 分号分隔冲突的短串。
        sets.put(CMD_INJECTION, List.of(
                "; cat ",
                "| cat ",
                "&& cat ",
                "; ls ",
                "| ls ",
                "| whoami",
                "&& whoami",
                "; rm -rf",
                "| sh ",
                "| bash ",
                "; bash ",
                "; sh -c",
                "$(",
                "`",
                "/bin/sh",
                "/bin/bash",
                "/bin/zsh",
                "cmd.exe",
                "powershell",
                "wget http",
                "curl http",
                "nc -e "));

        // SSRF 聚焦云元数据地址与危险内网协议，不误杀本地开发常用的 localhost / 127.0.0.1。
        sets.put(SSRF, List.of(
                "169.254.169.254",
                "169.254.170.2",
                "metadata.google.internal",
                "metadata.goog",
                "100.100.100.200",
                "fd00:ec2::254",
                "file:///",
                "gopher://",
                "dict://"));

        sets.put(SCANNER, List.of(
                "sqlmap",
                "nikto",
                "acunetix",
                "masscan",
                "nessus",
                "nmap scripting engine",
                "dirbuster",
                "gobuster",
                "w3af",
                "havij",
                "zgrab",
                "nuclei",
                "openvas",
                "burpcollaborator"));

        return Collections.unmodifiableMap(sets);
    }
}
