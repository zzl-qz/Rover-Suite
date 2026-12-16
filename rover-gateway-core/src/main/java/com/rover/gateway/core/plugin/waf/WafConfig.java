package com.rover.gateway.core.plugin.waf;

import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 预编译 WAF 插件配置：在插件编译期集中完成全部配置项的类型解析、范围校验与规则集验证，
 * 避免非法配置进入网关运行时快照。
 */
public final class WafConfig {

    public static final String KEY_MODE = "mode";
    public static final String KEY_RULESETS = "rulesets";
    public static final String KEY_CUSTOM_KEYWORDS = "customKeywords";
    public static final String KEY_INSPECT_PATH = "inspectPath";
    public static final String KEY_INSPECT_QUERY = "inspectQuery";
    public static final String KEY_INSPECT_HEADERS = "inspectHeaders";
    public static final String KEY_MAX_INSPECT_CHARS = "maxInspectChars";
    public static final String KEY_STATUS = "status";
    public static final String KEY_MESSAGE = "message";

    public static final WafMode DEFAULT_MODE = WafMode.BLOCK;
    public static final List<String> DEFAULT_INSPECT_HEADERS = List.of(
            "User-Agent",
            "Referer",
            "X-Forwarded-For",
            "Cookie");
    public static final int DEFAULT_MAX_INSPECT_CHARS = 4096;
    public static final int MIN_INSPECT_CHARS = 64;
    public static final int MAX_INSPECT_CHARS = 65536;
    public static final int DEFAULT_STATUS = 403;
    public static final int MIN_REJECT_STATUS = 400;
    public static final int MAX_REJECT_STATUS = 599;
    public static final String DEFAULT_MESSAGE = "Blocked by WAF";

    private final WafMode mode;
    private final List<String> rulesets;
    private final List<String> customKeywords;
    private final boolean inspectPath;
    private final boolean inspectQuery;
    private final List<String> inspectHeaders;
    private final int maxInspectChars;
    private final int status;
    private final String message;

    private WafConfig(
            WafMode mode,
            List<String> rulesets,
            List<String> customKeywords,
            boolean inspectPath,
            boolean inspectQuery,
            List<String> inspectHeaders,
            int maxInspectChars,
            int status,
            String message) {
        this.mode = mode;
        this.rulesets = rulesets;
        this.customKeywords = customKeywords;
        this.inspectPath = inspectPath;
        this.inspectQuery = inspectQuery;
        this.inspectHeaders = inspectHeaders;
        this.maxInspectChars = maxInspectChars;
        this.status = status;
        this.message = message;
    }

    /** 解析并严格校验 {@code waf} 插件配置。 */
    public static WafConfig parse(Map<String, Object> config) {
        String modeRaw = PluginConfigReader.string(config, KEY_MODE, DEFAULT_MODE.configValue());
        WafMode mode = WafMode.parse(modeRaw);

        List<String> rulesets = parseRulesets(config);
        List<String> customKeywords = parseCustomKeywords(config);
        Checks.isTrue(
                !rulesets.isEmpty() || !customKeywords.isEmpty(),
                () -> new IllegalArgumentException("waf 插件至少需要启用一个 rulesets 或配置一个 customKeywords"));

        boolean inspectPath = PluginConfigReader.boolValue(config, KEY_INSPECT_PATH, true);
        boolean inspectQuery = PluginConfigReader.boolValue(config, KEY_INSPECT_QUERY, true);
        List<String> inspectHeaders = parseInspectHeaders(config);

        int maxInspectChars = Checks.inRange(
                PluginConfigReader.intValue(config, KEY_MAX_INSPECT_CHARS, DEFAULT_MAX_INSPECT_CHARS),
                MIN_INSPECT_CHARS,
                MAX_INSPECT_CHARS,
                () -> new IllegalArgumentException(
                        "配置项 '" + KEY_MAX_INSPECT_CHARS + "' 必须位于 "
                                + MIN_INSPECT_CHARS + ".." + MAX_INSPECT_CHARS + " 之间"));

        int status = Checks.inRange(
                PluginConfigReader.intValue(config, KEY_STATUS, DEFAULT_STATUS),
                MIN_REJECT_STATUS,
                MAX_REJECT_STATUS,
                () -> new IllegalArgumentException(
                        "配置项 '" + KEY_STATUS + "' 必须位于 "
                                + MIN_REJECT_STATUS + ".." + MAX_REJECT_STATUS + " 之间"));

        String message = PluginConfigReader.string(config, KEY_MESSAGE, DEFAULT_MESSAGE);
        return new WafConfig(
                mode,
                rulesets,
                customKeywords,
                inspectPath,
                inspectQuery,
                inspectHeaders,
                maxInspectChars,
                status,
                message);
    }

    public WafMode mode() {
        return mode;
    }

    public List<String> rulesets() {
        return rulesets;
    }

    public List<String> customKeywords() {
        return customKeywords;
    }

    public boolean inspectPath() {
        return inspectPath;
    }

    public boolean inspectQuery() {
        return inspectQuery;
    }

    public List<String> inspectHeaders() {
        return inspectHeaders;
    }

    public int maxInspectChars() {
        return maxInspectChars;
    }

    public int status() {
        return status;
    }

    public String message() {
        return message;
    }

    private static List<String> parseRulesets(Map<String, Object> config) {
        if (config == null || !config.containsKey(KEY_RULESETS) || config.get(KEY_RULESETS) == null) {
            return WafRuleSets.allNames();
        }
        List<String> raw = PluginConfigReader.stringList(config, KEY_RULESETS);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<String> validated = new ArrayList<>(raw.size());
        for (String name : raw) {
            String normalized = WafRuleSets.validateName(name);
            if (!validated.contains(normalized)) {
                validated.add(normalized);
            }
        }
        return List.copyOf(validated);
    }

    private static List<String> parseCustomKeywords(Map<String, Object> config) {
        List<String> raw = PluginConfigReader.stringList(config, KEY_CUSTOM_KEYWORDS);
        if (raw.isEmpty()) {
            return List.of();
        }
        for (String keyword : raw) {
            Checks.isTrue(
                    keyword != null && !keyword.isBlank(),
                    () -> new IllegalArgumentException("配置项 '" + KEY_CUSTOM_KEYWORDS + "' 中的模式不能为空白字符串"));
        }
        return raw;
    }

    private static List<String> parseInspectHeaders(Map<String, Object> config) {
        if (config == null || !config.containsKey(KEY_INSPECT_HEADERS) || config.get(KEY_INSPECT_HEADERS) == null) {
            return DEFAULT_INSPECT_HEADERS;
        }
        List<String> raw = PluginConfigReader.stringList(config, KEY_INSPECT_HEADERS);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<String> validated = new ArrayList<>(raw.size());
        for (String name : raw) {
            validated.add(validateHeaderName(name));
        }
        return List.copyOf(validated);
    }

    private static String validateHeaderName(String name) {
        String trimmed = Checks.isNotBlank(
                name,
                () -> new IllegalArgumentException("配置项 '" + KEY_INSPECT_HEADERS + "' 中的 HTTP 头名称不能为空"));
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F || ch == ':') {
                throw new IllegalArgumentException(
                        "配置项 '" + KEY_INSPECT_HEADERS + "' 中的 HTTP 头名称包含非法字符: " + trimmed);
            }
        }
        return trimmed;
    }
}
