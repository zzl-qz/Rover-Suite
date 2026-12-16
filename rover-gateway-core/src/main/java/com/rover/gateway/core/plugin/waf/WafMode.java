package com.rover.gateway.core.plugin.waf;

import com.rover.common.util.Checks;
import java.util.Locale;

/**
 * WAF 执行模式：拦截（{@link #BLOCK}）或仅观测记录（{@link #LOG}）。
 */
public enum WafMode {

    /** 命中规则后记录属性并立即短路拒绝请求。 */
    BLOCK("block"),

    /** 命中规则后记录属性并输出告警日志，但不拦截请求。 */
    LOG("log");

    private final String configValue;

    WafMode(String configValue) {
        this.configValue = configValue;
    }

    public String configValue() {
        return configValue;
    }

    /** 严格解析配置字符串（大小写不敏感），非法值立即在编译期失败。 */
    public static WafMode parse(String raw) {
        String normalized = Checks.isNotBlank(
                raw,
                () -> new IllegalArgumentException("配置项 'mode' 不能为空，仅支持 'block' 或 'log'"))
                .toLowerCase(Locale.ROOT);
        for (WafMode mode : values()) {
            if (mode.configValue.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("配置项 'mode' 不合法: '" + raw + "'，仅支持 'block' 或 'log'");
    }
}
