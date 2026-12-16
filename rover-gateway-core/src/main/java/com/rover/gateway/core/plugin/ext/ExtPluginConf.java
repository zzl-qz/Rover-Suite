package com.rover.gateway.core.plugin.ext;

import com.rover.common.util.Checks;
import java.util.Map;

/**
 * 外部插件执行项配置：对应 {@code ext-plugin-pre-req} 的 {@code conf} 列表中的单条插件调用配置。
 *
 * @param name  外部 Runner 中注册的插件名（非空）
 * @param value 传给外部插件的任意 JSON 配置值（未配置时默认空 Map）
 */
public record ExtPluginConf(String name, Object value) {

    public ExtPluginConf {
        name = Checks.isNotBlank(name, () -> new IllegalArgumentException("配置项 'conf[].name' 不能为空"));
        if (value == null) {
            value = Map.of();
        }
    }
}
