package com.rover.common.spi.plugin;

/**
 * 路由级插件契约常量：元配置键名、默认优先级与插件来源标识。
 */
public final class RoutePluginConstants {

    private RoutePluginConstants() {
    }

    /** 路由插件配置中的保留开关：为 {@code true} 时在编译阶段跳过该插件。 */
    public static final String META_DISABLED = "_disabled";

    /** 路由插件配置中的保留优先级覆盖键：数值越小越先执行。 */
    public static final String META_PRIORITY = "_priority";

    /** 插件未显式声明时的默认执行优先级。 */
    public static final int DEFAULT_PRIORITY = 500;

    /** 网关内置插件来源标识。 */
    public static final String SOURCE_BUILTIN = "BUILTIN";

    /** 通过 Java ServiceLoader 加载的外部 SPI 插件来源标识。 */
    public static final String SOURCE_SPI = "SPI";

    /** 通过编程式 API 注册的自定义插件来源标识。 */
    public static final String SOURCE_CUSTOM = "CUSTOM";
}
