package com.rover.common.spi.plugin;

import com.rover.common.util.Checks;
import java.util.Map;
import java.util.function.Function;

/**
 * 路由级插件工厂 SPI：负责校验并编译单条路由上的插件配置，产出不可变、热路径零解析的 {@link RoutePlugin} 实例。
 *
 * <p>外部插件 JAR 可通过标准 Java {@code META-INF/services/com.rover.common.spi.plugin.RoutePluginFactory}
 * 自动发现，也可使用 {@link #of(String, int, Function)} 或 {@link #stateless(String, int, RoutePlugin)}
 * 一行代码注册自定义 Java 插件。
 */
public interface RoutePluginFactory {

    /** 路由插件配置中的保留开关键。 */
    String META_DISABLED = RoutePluginConstants.META_DISABLED;

    /** 路由插件配置中的保留优先级覆盖键。 */
    String META_PRIORITY = RoutePluginConstants.META_PRIORITY;

    /** 插件唯一名称（全局注册表按此键索引）。 */
    String name();

    /** 默认执行优先级，数值越小越先执行。 */
    default int defaultPriority() {
        return RoutePluginConstants.DEFAULT_PRIORITY;
    }

    /**
     * 校验并将原始配置编译为不可变插件实例。
     *
     * @param config 路由级插件配置（可能为空 Map）
     * @return 已预编译的插件实例
     * @throws IllegalArgumentException 配置缺失或字段非法时抛出
     */
    RoutePlugin create(Map<String, Object> config);

    /** 插件元数据描述，供注册表与管理 API 展示。 */
    default PluginMetadata metadata() {
        return PluginMetadata.of(name(), defaultPriority(), "");
    }

    /** 一行代码注册带配置编译逻辑的自定义插件工厂。 */
    static RoutePluginFactory of(
            String name,
            int defaultPriority,
            Function<Map<String, Object>, RoutePlugin> creator) {
        String pluginName = Checks.isNotBlank(name, () -> new IllegalArgumentException("插件名称不能为空"));
        Checks.isNotNull(creator, () -> new IllegalArgumentException("插件构造器不能为空"));
        return new RoutePluginFactory() {
            @Override
            public String name() {
                return pluginName;
            }

            @Override
            public int defaultPriority() {
                return defaultPriority;
            }

            @Override
            public RoutePlugin create(Map<String, Object> config) {
                RoutePlugin plugin = creator.apply(config == null ? Map.of() : config);
                return Checks.isNotNull(
                        plugin,
                        () -> new IllegalArgumentException("插件工厂 '" + pluginName + "' 不能返回 null 实例"));
            }
        };
    }

    /** 一行代码注册无状态自定义插件工厂（所有路由共享同一不可变实例）。 */
    static RoutePluginFactory stateless(String name, int defaultPriority, RoutePlugin plugin) {
        Checks.isNotNull(plugin, () -> new IllegalArgumentException("插件实例不能为空"));
        return of(name, defaultPriority, config -> plugin);
    }
}
