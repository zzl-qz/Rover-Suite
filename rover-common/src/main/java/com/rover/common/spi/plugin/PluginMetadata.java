package com.rover.common.spi.plugin;

import com.rover.common.util.Checks;

/**
 * 路由级插件的不可变元数据描述，用于注册表展示与管理接口查询。
 *
 * @param name            插件唯一名称（如 {@code key-auth}、{@code limit-req}）
 * @param defaultPriority 默认执行优先级，数值越小越先执行
 * @param description     插件用途简介
 * @param source          插件来源（{@link RoutePluginConstants#SOURCE_BUILTIN} /
 *                        {@link RoutePluginConstants#SOURCE_SPI} /
 *                        {@link RoutePluginConstants#SOURCE_CUSTOM}）
 */
public record PluginMetadata(
        String name,
        int defaultPriority,
        String description,
        String source) {

    public PluginMetadata {
        name = Checks.isNotBlank(name, () -> new IllegalArgumentException("插件名称不能为空"));
        description = description == null ? "" : description;
        source = (source == null || source.isBlank())
                ? RoutePluginConstants.SOURCE_CUSTOM
                : source.strip();
    }

    /** 使用默认来源 {@link RoutePluginConstants#SOURCE_CUSTOM} 构造插件元数据。 */
    public static PluginMetadata of(String name, int defaultPriority, String description) {
        return new PluginMetadata(name, defaultPriority, description, RoutePluginConstants.SOURCE_CUSTOM);
    }

    /** 指定来源构造插件元数据。 */
    public static PluginMetadata of(String name, int defaultPriority, String description, String source) {
        return new PluginMetadata(name, defaultPriority, description, source);
    }

    /** 返回仅替换来源标识的新元数据副本。 */
    public PluginMetadata withSource(String newSource) {
        return new PluginMetadata(name, defaultPriority, description, newSource);
    }
}
