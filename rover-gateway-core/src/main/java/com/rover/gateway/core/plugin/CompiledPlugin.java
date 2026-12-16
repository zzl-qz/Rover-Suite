package com.rover.gateway.core.plugin;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.util.Checks;

/**
 * 已预编译的单条路由插件条目：不可变、零解析，供热路径数组直接遍历执行。
 *
 * @param name     插件唯一名称
 * @param priority 生效执行优先级（数值越小越先执行）
 * @param instance 已编译完成的插件实例
 */
public record CompiledPlugin(String name, int priority, RoutePlugin instance) {

    public CompiledPlugin {
        name = Checks.isNotBlank(name, () -> new IllegalArgumentException("插件名称不能为空"));
        Checks.isNotNull(instance, () -> new IllegalArgumentException("插件实例不能为空"));
    }
}
