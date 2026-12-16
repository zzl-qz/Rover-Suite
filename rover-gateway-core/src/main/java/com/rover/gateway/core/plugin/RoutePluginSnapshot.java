package com.rover.gateway.core.plugin;

import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.gateway.core.route.RouteConfig;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * 路由级插件编译结果的不可变快照。
 *
 * <p>热路径通过 {@link IdentityHashMap} 以 {@link RouteConfig} 引用 O(1) 定位已排序的
 * {@link CompiledPlugin} 数组，未配置插件的路由直接返回共享的 {@link #EMPTY} 数组，实现零分配。
 */
@Slf4j
public final class RoutePluginSnapshot {

    /** 共享空插件数组，无插件路由热路径零分配返回。 */
    public static final CompiledPlugin[] EMPTY = new CompiledPlugin[0];

    private static final RoutePluginSnapshot EMPTY_SNAPSHOT = new RoutePluginSnapshot(
            new IdentityHashMap<>(), Map.of(), Map.of(), Map.of(), List.of());

    private final IdentityHashMap<RouteConfig, CompiledPlugin[]> byIdentity;
    private final Map<String, CompiledPlugin[]> byRouteId;
    private final Map<String, CompiledPlugin[]> byBusinessPrefix;
    private final Map<String, Map<String, Map<String, Object>>> pluginConfigs;
    private final List<RoutePlugin> allInstances;
    private final AtomicBoolean closed = new AtomicBoolean();

    RoutePluginSnapshot(
            IdentityHashMap<RouteConfig, CompiledPlugin[]> byIdentity,
            Map<String, CompiledPlugin[]> byRouteId,
            Map<String, CompiledPlugin[]> byBusinessPrefix,
            Map<String, Map<String, Map<String, Object>>> pluginConfigs,
            List<RoutePlugin> allInstances) {
        this.byIdentity = byIdentity;
        this.byRouteId = byRouteId;
        this.byBusinessPrefix = byBusinessPrefix;
        this.pluginConfigs = pluginConfigs;
        this.allInstances = allInstances;
    }

    /** 返回不含任何插件与模板的共享空快照。 */
    public static RoutePluginSnapshot empty() {
        return EMPTY_SNAPSHOT;
    }

    /** 返回仅包含模板、不含活跃插件实例的快照。 */
    public static RoutePluginSnapshot empty(Map<String, Map<String, Map<String, Object>>> pluginConfigs) {
        if (pluginConfigs == null || pluginConfigs.isEmpty()) {
            return EMPTY_SNAPSHOT;
        }
        return new RoutePluginSnapshot(
                new IdentityHashMap<>(),
                Map.of(),
                Map.of(),
                immutableTemplates(pluginConfigs),
                List.of());
    }

    /** O(1) 获取命中路由的已编译插件数组；无活跃插件时零分配返回 {@link #EMPTY}。 */
    public CompiledPlugin[] pluginsFor(RouteConfig route) {
        if (route == null || allInstances.isEmpty()) {
            return EMPTY;
        }
        CompiledPlugin[] matched = byIdentity.get(route);
        if (matched != null) {
            return matched;
        }
        String id = route.getId();
        if (id != null && !id.isEmpty()) {
            matched = byRouteId.get(id);
            if (matched != null) {
                return matched;
            }
        }
        String prefix = route.getBusinessPrefix();
        if (prefix != null && !prefix.isEmpty()) {
            matched = byBusinessPrefix.get(prefix);
            if (matched != null) {
                return matched;
            }
        }
        return EMPTY;
    }

    /** 判断指定路由是否启用了某个具名插件（数组通常仅 0~5 项，线性扫描极快且零分配）。 */
    public boolean hasActivePlugin(RouteConfig route, String pluginName) {
        if (pluginName == null || pluginName.isEmpty()) {
            return false;
        }
        CompiledPlugin[] plugins = pluginsFor(route);
        for (int i = 0; i < plugins.length; i++) {
            if (pluginName.equals(plugins[i].name())) {
                return true;
            }
        }
        return false;
    }

    /** 当前生效的可复用命名插件组合模板（不可变视图）。 */
    public Map<String, Map<String, Map<String, Object>>> pluginConfigs() {
        return pluginConfigs;
    }

    /** 当前快照中是否存在至少一个活跃的路由插件实例。 */
    public boolean isEmpty() {
        return allInstances.isEmpty();
    }

    /** 幂等释放本快照持有的全部插件实例资源；单个实例关闭异常不影响其余实例释放。 */
    public void closeAll() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (RoutePlugin plugin : allInstances) {
            try {
                plugin.close();
            } catch (Exception ex) {
                log.warn("关闭路由插件实例失败: {}", plugin.getClass().getName(), ex);
            }
        }
    }

    static Map<String, Map<String, Map<String, Object>>> immutableTemplates(
            Map<String, Map<String, Map<String, Object>>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Map<String, Object>>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Map<String, Object>>> entry : source.entrySet()) {
            Map<String, Map<String, Object>> bundle = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, Map<String, Object>> pluginEntry : entry.getValue().entrySet()) {
                    bundle.put(pluginEntry.getKey(),
                            pluginEntry.getValue() == null
                                    ? Map.of()
                                    : Collections.unmodifiableMap(new LinkedHashMap<>(pluginEntry.getValue())));
                }
            }
            copy.put(entry.getKey(), Collections.unmodifiableMap(bundle));
        }
        return Collections.unmodifiableMap(copy);
    }
}
