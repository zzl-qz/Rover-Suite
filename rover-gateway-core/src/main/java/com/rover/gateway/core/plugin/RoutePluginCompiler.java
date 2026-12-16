package com.rover.gateway.core.plugin;

import com.rover.common.spi.plugin.PluginConfigReader;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.spi.plugin.RoutePluginConstants;
import com.rover.common.spi.plugin.RoutePluginFactory;
import com.rover.common.util.Checks;
import com.rover.gateway.core.route.RouteConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * 路由插件编译器：合并命名模板（{@code pluginConfigId}）与路由内联 {@code plugins}，
 * 处理 {@code _disabled} / {@code _priority} 元字段，并预编译产出不可变 {@link RoutePluginSnapshot}。
 *
 * <p>任一插件校验或编译失败时，立即关闭本次编译已创建的全部插件实例再抛 {@link IllegalArgumentException}，
 * 保证热更新失败零资源泄漏。
 */
@Slf4j
public class RoutePluginCompiler {

    private static final Comparator<CompiledPlugin> PLUGIN_ORDER = Comparator
            .comparingInt(CompiledPlugin::priority)
            .thenComparing(CompiledPlugin::name);

    private final RoutePluginRegistry registry;

    public RoutePluginCompiler(RoutePluginRegistry registry) {
        this.registry = Checks.isNotNull(registry, () -> new IllegalArgumentException("插件注册表不能为空"));
    }

    /** 编译候选路由列表与可复用插件组合模板为不可变快照。 */
    public RoutePluginSnapshot compile(
            List<RouteConfig> routes,
            Map<String, Map<String, Map<String, Object>>> pluginConfigs) {
        Map<String, Map<String, Map<String, Object>>> normalizedTemplates = normalizeTemplates(pluginConfigs);
        if (routes == null || routes.isEmpty()) {
            return RoutePluginSnapshot.empty(normalizedTemplates);
        }

        IdentityHashMap<RouteConfig, CompiledPlugin[]> byIdentity = new IdentityHashMap<>(routes.size());
        Map<String, CompiledPlugin[]> byRouteId = new HashMap<>();
        Map<String, CompiledPlugin[]> byBusinessPrefix = new HashMap<>();
        List<RoutePlugin> createdInstances = new ArrayList<>();

        try {
            for (RouteConfig route : routes) {
                if (route == null) {
                    continue;
                }
                CompiledPlugin[] compiled = compileRoute(route, normalizedTemplates, createdInstances);
                byIdentity.put(route, compiled);
                if (compiled.length > 0) {
                    if (route.getId() != null && !route.getId().isBlank()) {
                        byRouteId.put(route.getId(), compiled);
                    }
                    if (route.getBusinessPrefix() != null && !route.getBusinessPrefix().isBlank()) {
                        byBusinessPrefix.put(route.getBusinessPrefix(), compiled);
                    }
                }
            }
            return new RoutePluginSnapshot(
                    byIdentity,
                    byRouteId.isEmpty() ? Map.of() : Collections.unmodifiableMap(byRouteId),
                    byBusinessPrefix.isEmpty() ? Map.of() : Collections.unmodifiableMap(byBusinessPrefix),
                    normalizedTemplates,
                    createdInstances.isEmpty() ? List.of() : List.copyOf(createdInstances));
        } catch (IllegalArgumentException ex) {
            closeCreatedQuietly(createdInstances);
            throw ex;
        } catch (RuntimeException ex) {
            closeCreatedQuietly(createdInstances);
            throw new IllegalArgumentException("编译路由插件失败: " + ex.getMessage(), ex);
        } catch (Error err) {
            closeCreatedQuietly(createdInstances);
            throw err;
        }
    }

    private CompiledPlugin[] compileRoute(
            RouteConfig route,
            Map<String, Map<String, Map<String, Object>>> templates,
            List<RoutePlugin> createdInstances) {
        Map<String, Map<String, Object>> merged = mergeRoutePlugins(route, templates);
        if (merged.isEmpty()) {
            return RoutePluginSnapshot.EMPTY;
        }

        List<CompiledPlugin> list = new ArrayList<>(merged.size());
        for (Map.Entry<String, Map<String, Object>> entry : merged.entrySet()) {
            String pluginName = entry.getKey();
            Map<String, Object> rawConfig = entry.getValue() == null ? Map.of() : entry.getValue();

            boolean disabled = PluginConfigReader.boolValue(rawConfig, RoutePluginConstants.META_DISABLED, false);
            if (disabled) {
                continue;
            }

            RoutePluginFactory factory = registry.find(pluginName)
                    .orElseThrow(() -> new IllegalArgumentException("未知路由插件: " + pluginName));

            int priority = PluginConfigReader.intValue(
                    rawConfig, RoutePluginConstants.META_PRIORITY, factory.defaultPriority());
            Map<String, Object> cleanConfig = stripMetaKeys(rawConfig);

            RoutePlugin instance;
            try {
                instance = factory.create(cleanConfig);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel(route) + "' 插件 '" + pluginName + "' 配置非法: " + ex.getMessage(), ex);
            }
            if (instance == null) {
                throw new IllegalArgumentException("插件工厂 '" + pluginName + "' 不能返回 null 实例");
            }
            createdInstances.add(instance);
            list.add(new CompiledPlugin(pluginName, priority, instance));
        }

        if (list.isEmpty()) {
            return RoutePluginSnapshot.EMPTY;
        }
        list.sort(PLUGIN_ORDER);
        return list.toArray(new CompiledPlugin[0]);
    }

    private Map<String, Map<String, Object>> mergeRoutePlugins(
            RouteConfig route,
            Map<String, Map<String, Map<String, Object>>> templates) {
        String templateId = route.getPluginConfigId();
        Map<String, Map<String, Object>> routePlugins = route.getPlugins();
        boolean hasTemplate = templateId != null && !templateId.isBlank();
        boolean hasRoutePlugins = routePlugins != null && !routePlugins.isEmpty();
        if (!hasTemplate && !hasRoutePlugins) {
            return Map.of();
        }

        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        if (hasTemplate) {
            String normalizedId = templateId.strip();
            Map<String, Map<String, Object>> bundle = templates.get(normalizedId);
            if (bundle == null) {
                throw new IllegalArgumentException(
                        "路由 '" + routeLabel(route) + "' 引用了未知插件组合 pluginConfigId: " + normalizedId);
            }
            merged.putAll(bundle);
        }
        if (hasRoutePlugins) {
            for (Map.Entry<String, Map<String, Object>> entry : routePlugins.entrySet()) {
                String pluginName = Checks.isNotBlank(
                        entry.getKey(),
                        () -> new IllegalArgumentException("路由 '" + routeLabel(route) + "' 存在空插件名"));
                // 路由内联配置直接覆盖同名模板插件配置（支持单独调参或 _disabled: true 关闭）。
                merged.put(pluginName, entry.getValue() == null ? Map.of() : entry.getValue());
            }
        }
        return merged;
    }

    private static Map<String, Object> stripMetaKeys(Map<String, Object> rawConfig) {
        if (rawConfig == null || rawConfig.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(rawConfig.size());
        for (Map.Entry<String, Object> entry : rawConfig.entrySet()) {
            String key = entry.getKey();
            if (RoutePluginConstants.META_DISABLED.equals(key)
                    || RoutePluginConstants.META_PRIORITY.equals(key)) {
                continue;
            }
            copy.put(key, deepCopyValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    static Map<String, Map<String, Map<String, Object>>> normalizeTemplates(
            Map<String, Map<String, Map<String, Object>>> pluginConfigs) {
        if (pluginConfigs == null || pluginConfigs.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Map<String, Object>>> normalized = new LinkedHashMap<>(pluginConfigs.size());
        for (Map.Entry<String, Map<String, Map<String, Object>>> entry : pluginConfigs.entrySet()) {
            String templateId = Checks.isNotBlank(
                    entry.getKey(), () -> new IllegalArgumentException("pluginConfigs 模板 ID 不能为空"));
            Map<String, Map<String, Object>> rawBundle = entry.getValue();
            if (rawBundle == null || rawBundle.isEmpty()) {
                normalized.put(templateId, Map.of());
                continue;
            }
            Map<String, Map<String, Object>> copiedBundle = new LinkedHashMap<>(rawBundle.size());
            for (Map.Entry<String, Map<String, Object>> pluginEntry : rawBundle.entrySet()) {
                String pluginName = Checks.isNotBlank(
                        pluginEntry.getKey(),
                        () -> new IllegalArgumentException("pluginConfigs 模板 '" + templateId + "' 存在空插件名"));
                copiedBundle.put(pluginName, copyPluginConfig(pluginEntry.getValue()));
            }
            normalized.put(templateId, Collections.unmodifiableMap(copiedBundle));
        }
        return Collections.unmodifiableMap(normalized);
    }

    private static Map<String, Object> copyPluginConfig(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private static String routeLabel(RouteConfig route) {
        if (route.getId() != null && !route.getId().isBlank()) {
            return route.getId();
        }
        return route.getBusinessPrefix() == null ? "<unknown>" : route.getBusinessPrefix();
    }

    private static void closeCreatedQuietly(List<RoutePlugin> instances) {
        for (int i = instances.size() - 1; i >= 0; i--) {
            RoutePlugin plugin = instances.get(i);
            try {
                plugin.close();
            } catch (Exception ex) {
                log.warn("编译回滚释放插件实例失败: {}", plugin.getClass().getName(), ex);
            }
        }
    }
}
