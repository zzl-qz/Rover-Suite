package com.rover.gateway.core.plugin.waf;

import com.rover.common.util.Checks;

/**
 * 单条预编译 WAF 匹配规则：保存所属规则集分类、归一化后的模式串以及预拼接的命中标签，
 * 避免热路径命中时再做字符串拼接分配。
 *
 * @param category 规则集分类名（如 {@code sqli}、{@code xss} 或 {@code custom}）
 * @param pattern  归一化后的小写匹配模式
 * @param hitLabel 预生成的命中标识（{@code <category>:<pattern>}），直接写入请求上下文属性
 */
public record WafRule(String category, String pattern, String hitLabel) {

    public WafRule {
        Checks.isNotBlank(category, () -> new IllegalArgumentException("WAF 规则分类不能为空"));
        Checks.isTrue(pattern != null && !pattern.isEmpty(), () -> new IllegalArgumentException("WAF 规则模式不能为空"));
        Checks.isNotBlank(hitLabel, () -> new IllegalArgumentException("WAF 规则命中标签不能为空"));
    }

    /** 构造规则并预计算命中标签。 */
    public static WafRule of(String category, String pattern) {
        return new WafRule(category, pattern, category + ":" + pattern);
    }

    /** 构造带自定义规则 ID 的规则并预计算命中标签。 */
    public static WafRule of(String id, String category, String pattern) {
        if (id == null || id.isBlank()) {
            return of(category, pattern);
        }
        return new WafRule(category, pattern, category + ":" + id.strip() + ":" + pattern);
    }
}
