package com.rover.gateway.core.plugin;

import com.rover.common.plugin.PluginJarScanner;
import com.rover.common.plugin.PluginSpiLoader;
import com.rover.common.plugin.PluginSpiLoader.PluginLoadResult;
import com.rover.common.spi.plugin.PluginMetadata;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;

/**
 * 路由插件工厂注册表：支持 classpath SPI、{@code plugins/} 外挂 JAR SPI 以及编程式注册。
 */
@Slf4j
public class RoutePluginRegistry implements AutoCloseable {

    private static final Comparator<PluginMetadata> METADATA_ORDER = Comparator
            .comparingInt(PluginMetadata::defaultPriority)
            .thenComparing(PluginMetadata::name);

    private record Entry(RoutePluginFactory factory, PluginMetadata metadata) {
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile URLClassLoader externalClassLoader;

    /** 默认构造：从 classpath 与默认 {@code plugins/} 目录自动发现全部插件工厂。 */
    public RoutePluginRegistry() {
        this(null);
    }

    /** 指定外部插件目录构造并自动发现 classpath + 外部 JAR 插件工厂。 */
    public RoutePluginRegistry(String pluginDir) {
        discover(pluginDir);
    }

    private RoutePluginRegistry(boolean skipDiscovery) {
        if (!skipDiscovery) {
            discover(null);
        }
    }

    /** 创建不执行 SPI 扫描的空注册表，供单测或完全手动装配使用。 */
    public static RoutePluginRegistry empty() {
        return new RoutePluginRegistry(true);
    }

    /** 从 classpath 与指定插件目录发现 {@link RoutePluginFactory} 实现。 */
    public synchronized void discover(String pluginDir) {
        discoverFromClasspath();
        discoverFromDirectory(pluginDir);
    }

    /** 编程式注册插件工厂；同名工厂以本次注册为准（自定义覆盖内置/SPI）。 */
    public void register(RoutePluginFactory factory) {
        Checks.isNotNull(factory, () -> new IllegalArgumentException("插件工厂不能为空"));
        String pluginName = Checks.isNotBlank(factory.name(), () -> new IllegalArgumentException("插件名称不能为空"));
        PluginMetadata metadata = normalizeMetadata(factory, pluginName, RoutePluginConstants.SOURCE_CUSTOM);
        entries.put(pluginName, new Entry(factory, metadata));
        log.info("Registered custom route plugin: name={}, defaultPriority={}, class={}",
                pluginName, metadata.defaultPriority(), factory.getClass().getName());
    }

    /** 编程式注册快捷入口：以名称、默认优先级和配置编译函数注册自定义插件。 */
    public void register(String name, int priority, Function<Map<String, Object>, RoutePlugin> creator) {
        register(RoutePluginFactory.of(name, priority, creator));
    }

    /** 按插件名查找已注册工厂。 */
    public Optional<RoutePluginFactory> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        Entry entry = entries.get(name.strip());
        return entry == null ? Optional.empty() : Optional.of(entry.factory());
    }

    /** 返回所有已注册插件的只读元数据列表，按默认优先级升序、名称字典序排列。 */
    public List<PluginMetadata> listMetadata() {
        List<PluginMetadata> list = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) {
            list.add(entry.metadata());
        }
        list.sort(METADATA_ORDER);
        return List.copyOf(list);
    }

    /** 关闭外挂插件目录对应的 ClassLoader。 */
    @Override
    public synchronized void close() {
        URLClassLoader previous = externalClassLoader;
        externalClassLoader = null;
        PluginJarScanner.closeQuietly(previous);
    }

    private void discoverFromClasspath() {
        ClassLoader loader = RoutePluginRegistry.class.getClassLoader();
        for (RoutePluginFactory factory : ServiceLoader.load(RoutePluginFactory.class, loader)) {
            registerDiscovered(factory, true);
        }
    }

    private void discoverFromDirectory(String pluginDir) {
        PluginLoadResult<RoutePluginFactory> result = PluginSpiLoader.load(RoutePluginFactory.class, pluginDir);
        if (result.directory() == null || result.jarCount() == 0) {
            close();
            return;
        }
        URLClassLoader nextLoader = result.classLoader();
        URLClassLoader previous = externalClassLoader;
        externalClassLoader = nextLoader;
        PluginJarScanner.closeQuietly(previous);

        log.info("Loaded {} route plugin jar(s) from {}",
                result.jarCount(), result.directory().toAbsolutePath());
        for (RoutePluginFactory factory : result.instances()) {
            // URLClassLoader 双亲委派会再次扫出 classpath 上的内置实现，仅将真正来自外挂 JAR 的实现归为 SPI 覆盖。
            if (factory.getClass().getClassLoader() == nextLoader) {
                registerDiscovered(factory, false);
            }
        }
    }

    private void registerDiscovered(RoutePluginFactory factory, boolean fromClasspath) {
        if (factory == null || factory.name() == null || factory.name().isBlank()) {
            log.warn("Skip invalid RoutePluginFactory discovered via SPI: {}",
                    factory == null ? "null" : factory.getClass().getName());
            return;
        }
        String pluginName = factory.name().strip();
        PluginMetadata raw = factory.metadata();
        String resolvedSource = fromClasspath && raw != null
                && RoutePluginConstants.SOURCE_BUILTIN.equals(raw.source())
                ? RoutePluginConstants.SOURCE_BUILTIN
                : RoutePluginConstants.SOURCE_SPI;
        PluginMetadata metadata = normalizeMetadata(factory, pluginName, resolvedSource);
        entries.put(pluginName, new Entry(factory, metadata));
        log.info("Discovered route plugin: name={}, defaultPriority={}, source={}, class={}",
                pluginName, metadata.defaultPriority(), metadata.source(), factory.getClass().getName());
    }

    private static PluginMetadata normalizeMetadata(
            RoutePluginFactory factory,
            String pluginName,
            String defaultSource) {
        PluginMetadata meta = factory.metadata();
        if (meta == null) {
            return PluginMetadata.of(pluginName, factory.defaultPriority(), "", defaultSource);
        }
        return new PluginMetadata(
                pluginName,
                meta.defaultPriority(),
                meta.description(),
                defaultSource);
    }
}
