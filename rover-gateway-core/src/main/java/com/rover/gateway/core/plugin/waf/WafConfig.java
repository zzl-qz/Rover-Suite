package com.rover.gateway.core.plugin.waf;

import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 预编译 WAF 插件配置：在插件编译期集中完成全部配置项的类型解析、范围校验与规则集验证，
 * 避免非法配置进入网关运行时快照。
 */
public final class WafConfig {

    public static final String KEY_MODE = "mode";
    public static final String KEY_RULESETS = "rulesets";
    public static final String KEY_CUSTOM_KEYWORDS = "customKeywords";
    public static final String KEY_CUSTOM_RULES = "customRules";
    public static final String KEY_INSPECT_PATH = "inspectPath";
    public static final String KEY_INSPECT_QUERY = "inspectQuery";
    public static final String KEY_INSPECT_HEADERS = "inspectHeaders";
    public static final String KEY_INSPECT_BODY = "inspectBody";
    public static final String KEY_MAX_BODY_INSPECT_BYTES = "maxBodyInspectBytes";
    public static final String KEY_MAX_INSPECT_CHARS = "maxInspectChars";
    public static final String KEY_STATUS = "status";
    public static final String KEY_MESSAGE = "message";

    public static final WafMode DEFAULT_MODE = WafMode.BLOCK;
    public static final List<String> DEFAULT_INSPECT_HEADERS = List.of(
            "User-Agent",
            "Referer",
            "X-Forwarded-For",
            "Cookie");
    public static final boolean DEFAULT_INSPECT_BODY = false;
    public static final int DEFAULT_MAX_BODY_INSPECT_BYTES = 65_536;
    public static final int MIN_BODY_INSPECT_BYTES = 64;
    public static final int MAX_BODY_INSPECT_BYTES = 1_048_576;
    public static final int DEFAULT_MAX_INSPECT_CHARS = 4096;
    public static final int MIN_INSPECT_CHARS = 64;
    public static final int MAX_INSPECT_CHARS = 65536;
    public static final int DEFAULT_STATUS = 403;
    public static final int MIN_REJECT_STATUS = 400;
    public static final int MAX_REJECT_STATUS = 599;
    public static final String DEFAULT_MESSAGE = "Blocked by WAF";

    /** 热加载的自定义 WAF 规则条目（直接并入 Aho-Corasick 自动机，保持 O(n) 抗 ReDoS）。 */
    public record CustomRule(String id, String category, String pattern) {
        public CustomRule {
            id = Checks.isNotBlank(id, () -> new IllegalArgumentException("customRules.id 不能为空"));
            category = Checks.isNotBlank(
                    category, () -> new IllegalArgumentException("customRules.category 不能为空"))
                    .toLowerCase(Locale.ROOT);
            Checks.isTrue(
                    pattern != null && !pattern.isBlank(),
                    () -> new IllegalArgumentException("customRules.pattern 不能为空白字符串"));
        }
    }

    private final WafMode mode;
    private final List<String> rulesets;
    private final List<String> customKeywords;
    private final List<CustomRule> customRules;
    private final boolean inspectPath;
    private final boolean inspectQuery;
    private final List<String> inspectHeaders;
    private final boolean inspectBody;
    private final int maxBodyInspectBytes;
    private final int maxInspectChars;
    private final int status;
    private final String message;

    private WafConfig(
            WafMode mode,
            List<String> rulesets,
            List<String> customKeywords,
            List<CustomRule> customRules,
            boolean inspectPath,
            boolean inspectQuery,
            List<String> inspectHeaders,
            boolean inspectBody,
            int maxBodyInspectBytes,
            int maxInspectChars,
            int status,
            String message) {
        this.mode = mode;
        this.rulesets = rulesets;
        this.customKeywords = customKeywords;
        this.customRules = customRules;
        this.inspectPath = inspectPath;
        this.inspectQuery = inspectQuery;
        this.inspectHeaders = inspectHeaders;
        this.inspectBody = inspectBody;
        this.maxBodyInspectBytes = maxBodyInspectBytes;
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
        List<CustomRule> customRules = parseCustomRules(config);
        Checks.isTrue(
                !rulesets.isEmpty() || !customKeywords.isEmpty() || !customRules.isEmpty(),
                () -> new IllegalArgumentException("waf 插件至少需要启用一个 rulesets、customKeywords 或 customRules"));

        boolean inspectPath = PluginConfigReader.boolValue(config, KEY_INSPECT_PATH, true);
        boolean inspectQuery = PluginConfigReader.boolValue(config, KEY_INSPECT_QUERY, true);
        List<String> inspectHeaders = parseInspectHeaders(config);
        boolean inspectBody = PluginConfigReader.boolValue(config, KEY_INSPECT_BODY, DEFAULT_INSPECT_BODY);
        int maxBodyInspectBytes = Checks.inRange(
                PluginConfigReader.intValue(config, KEY_MAX_BODY_INSPECT_BYTES, DEFAULT_MAX_BODY_INSPECT_BYTES),
                MIN_BODY_INSPECT_BYTES,
                MAX_BODY_INSPECT_BYTES,
                () -> new IllegalArgumentException(
                        "配置项 '" + KEY_MAX_BODY_INSPECT_BYTES + "' 必须位于 "
                                + MIN_BODY_INSPECT_BYTES + ".." + MAX_BODY_INSPECT_BYTES + " 之间"));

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
                customRules,
                inspectPath,
                inspectQuery,
                inspectHeaders,
                inspectBody,
                maxBodyInspectBytes,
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

    public List<CustomRule> customRules() {
        return customRules;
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

    public boolean inspectBody() {
        return inspectBody;
    }

    public int maxBodyInspectBytes() {
        return maxBodyInspectBytes;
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

    private static List<CustomRule> parseCustomRules(Map<String, Object> config) {
        if (config == null || !config.containsKey(KEY_CUSTOM_RULES) || config.get(KEY_CUSTOM_RULES) == null) {
            return List.of();
        }
        Object raw = config.get(KEY_CUSTOM_RULES);
        if (!(raw instanceof Collection<?> items)) {
            throw new IllegalArgumentException("配置项 '" + KEY_CUSTOM_RULES + "' 必须为规则对象数组");
        }
        if (items.isEmpty()) {
            return List.of();
        }
        List<CustomRule> result = new ArrayList<>(items.size());
        int index = 0;
        for (Object item : items) {
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(
                        "配置项 '" + KEY_CUSTOM_RULES + "[" + (index - 1) + "]' 必须为对象");
            }
            String id = readOptionalRuleField(map, "id", "custom-" + index, index - 1);
            String category = readOptionalRuleField(map, "category", WafRuleSets.CATEGORY_CUSTOM, index - 1);
            Object rawPattern = map.get("pattern");
            if (!(rawPattern instanceof String pattern) || pattern.isBlank()) {
                throw new IllegalArgumentException(
                        "配置项 '" + KEY_CUSTOM_RULES + "[" + (index - 1) + "].pattern' 必须为非空白字符串");
            }
            result.add(new CustomRule(id, category, pattern));
        }
        return List.copyOf(result);
    }

    private static String readOptionalRuleField(Map<?, ?> map, String field, String defaultValue, int index) {
        if (!map.containsKey(field) || map.get(field) == null) {
            return defaultValue;
        }
        Object value = map.get(field);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(
                    "配置项 '" + KEY_CUSTOM_RULES + "[" + index + "]." + field + "' 必须为非空白字符串");
        }
        return text.strip();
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
