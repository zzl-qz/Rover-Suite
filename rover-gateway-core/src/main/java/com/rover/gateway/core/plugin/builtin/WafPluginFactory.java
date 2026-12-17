package com.rover.gateway.core.plugin.builtin;

import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.gateway.core.plugin.waf.AhoCorasickMatcher;
import com.rover.gateway.core.plugin.waf.WafConfig;
import com.rover.gateway.core.plugin.waf.WafPlugin;
import com.rover.gateway.core.plugin.waf.WafRule;
import com.rover.gateway.core.plugin.waf.WafRuleSets;
import java.util.List;
import java.util.Map;

/**
 * 内置线性时间抗 ReDoS WAF 路由插件工厂（{@code waf}）：
 * 编译期将内置 6 类安全规则集与自定义关键词构建为平铺 Aho-Corasick DFA 自动机，
 * 运行期以严格 O(n) 零分配扫描路径、Query 与请求头，支持拦截（{@code block}）与观测（{@code log}）双模式。
 */
public final class WafPluginFactory implements RoutePluginFactory {

    public static final String NAME = "waf";
    public static final int DEFAULT_PRIORITY = 120;
    public static final String ATTR_WAF_HIT = WafPlugin.ATTR_WAF_HIT;

    private static final PluginMetadata METADATA = PluginMetadata.of(
            NAME,
            DEFAULT_PRIORITY,
            "基于纯 Java 线性时间 Aho-Corasick 自动机的抗 ReDoS WAF 安全防护插件",
            RoutePluginConstants.SOURCE_BUILTIN);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int defaultPriority() {
        return DEFAULT_PRIORITY;
    }

    @Override
    public PluginMetadata metadata() {
        return METADATA;
    }

    @Override
    public RoutePlugin create(Map<String, Object> config) {
        WafConfig parsed = WafConfig.parse(config);
        List<WafRule> rules = WafRuleSets.collectRules(
                parsed.rulesets(), parsed.customKeywords(), parsed.customRules());
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(rules);
        return new WafPlugin(parsed, matcher);
    }
}
