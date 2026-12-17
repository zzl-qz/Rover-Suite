package com.rover.gateway.core.filter;

import com.rover.common.plugin.PluginSpiLoader;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.filter.ratelimit.RateLimitFilter;
import com.rover.gateway.core.logging.AsyncAccessLogWriter;
import com.rover.gateway.core.metrics.MetricsFilter;
import com.rover.gateway.core.metrics.MetricsRegistry;
import com.rover.gateway.core.plugin.RoutePluginFilter;
import com.rover.gateway.core.plugin.RoutePluginSnapshot;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 组装清晰四段式网关过滤器链：
 * <pre>
 *   AccessLog (MIN+100) → Metrics (MIN+200)
 *     → 1. RouteMatchFilter (MIN+250)       路由匹配前置，挂上 RouteConfig
 *     → 1.5 RoutePluginFilter (MIN+275)     路由级预编译插件链（无插件路由零分配跳过）
 *     → 2. RateLimit / 外部插件 (MIN+300~)  治理与扩展过滤器（可感知当前路由）
 *     → 3. UpstreamSelectFilter (MAX-100)   灰度版本 + 服务发现 + 隔离/熔断 + LB
 *     → 4. ProxyForwardFilter (MAX)         流式转发 + 失败换台重试
 * </pre>
 */
@Slf4j
public class GatewayFilterAssembler {

    /** 负责从 plugins 目录和 classpath 加载用户扩展 Filter。 */
    private final PluginFilterLoader pluginFilterLoader = new PluginFilterLoader();

    /** 组装过滤器链所需的强类型依赖集合，替代多参数重载。 */
    public record Dependencies(
            RouteMatcher routeMatcher,
            HttpProxyClient proxyClient,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry,
            InstanceCircuitBreaker circuitBreaker,
            RouteInstanceIsolationStore isolationStore,
            Supplier<RoutePluginSnapshot> pluginSnapshotSupplier,
            AsyncAccessLogWriter accessLogWriter) {

        public Dependencies(
                RouteMatcher routeMatcher,
                HttpProxyClient proxyClient,
                DiscoveryType discoveryType,
                ServiceDiscovery serviceDiscovery,
                LoadBalancer loadBalancer,
                MetricsRegistry metricsRegistry,
                InstanceCircuitBreaker circuitBreaker,
                RouteInstanceIsolationStore isolationStore) {
            this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer,
                    metricsRegistry, circuitBreaker, isolationStore, null, null);
        }

        public Dependencies(
                RouteMatcher routeMatcher,
                HttpProxyClient proxyClient,
                DiscoveryType discoveryType,
                ServiceDiscovery serviceDiscovery,
                LoadBalancer loadBalancer,
                MetricsRegistry metricsRegistry,
                InstanceCircuitBreaker circuitBreaker,
                RouteInstanceIsolationStore isolationStore,
                Supplier<RoutePluginSnapshot> pluginSnapshotSupplier) {
            this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer,
                    metricsRegistry, circuitBreaker, isolationStore, pluginSnapshotSupplier, null);
        }
    }

    /** 推荐入口：以强类型依赖对象组装完整过滤器链。 */
    public List<Filter> assemble(FilterSettings settings, Dependencies deps) {
        Map<String, Filter> filters = new LinkedHashMap<>();

        if (settings == null || settings.isAccessLog()) {
            AsyncAccessLogWriter writer = deps.accessLogWriter();
            register(filters, writer != null
                    ? new AccessLogFilter(writer, writer.settings())
                    : new AccessLogFilter());
        } else {
            log.info("访问日志过滤器已关闭 (filters.accessLog=false)");
        }

        if (deps.metricsRegistry() != null) {
            register(filters, new MetricsFilter(deps.metricsRegistry()));
        }

        // 第 1 段：路由匹配前置，让后续路由插件、限流与业务插件都能直接读取命中路由。
        register(filters, new RouteMatchFilter(deps.routeMatcher()));

        // 第 1.5 段：路由级预编译插件编排（未注入快照提供器时不装配）。
        if (deps.pluginSnapshotSupplier() != null) {
            register(filters, new RoutePluginFilter(deps.pluginSnapshotSupplier()));
        }

        // 第 2 段：本地限流与外部插件（路由已启用路由级 rate-limit 插件时自动跳过全局限流）。
        if (settings != null && settings.getRateLimit().isEnabled()) {
            register(filters, new RateLimitFilter(settings.getRateLimit(), deps.pluginSnapshotSupplier()));
        }
        loadExternalFilters(settings, filters);

        // 先按 order 排序，确保前置观察、路由匹配、限流和外部插件有序执行。
        List<Filter> orderedFilters = new ArrayList<>(filters.values());
        orderedFilters.sort(Comparator.comparingInt(Filter::getOrder));

        // 第 3 & 4 段：共享同一个 UpstreamSelector，分别负责选上游与流式转发/重试。
        UpstreamSelector selector = new UpstreamSelector(
                deps.discoveryType(),
                deps.serviceDiscovery(),
                deps.loadBalancer(),
                deps.circuitBreaker(),
                deps.isolationStore());
        orderedFilters.add(new UpstreamSelectFilter(selector, deps.metricsRegistry()));
        orderedFilters.add(new ProxyForwardFilter(
                deps.proxyClient(),
                selector,
                deps.loadBalancer(),
                deps.metricsRegistry(),
                deps.circuitBreaker(),
                settings == null ? null : settings.getRetry()));

        logAssembledChain(orderedFilters);
        return List.copyOf(orderedFilters);
    }

    /** 便捷重载：供静态模式独立组装过滤器链。 */
    public List<Filter> assemble(FilterSettings settings, RouteMatcher routeMatcher, HttpProxyClient proxyClient) {
        return assemble(settings, new Dependencies(
                routeMatcher, proxyClient, DiscoveryType.STATIC, null, null, null, null, null));
    }

    private void loadExternalFilters(FilterSettings settings, Map<String, Filter> filters) {
        if (settings != null && !settings.isEnabled()) {
            pluginFilterLoader.close();
            log.info("External filters disabled by config, only builtin filters will run");
            return;
        }
        String pluginDir = settings == null ? PluginSpiLoader.DEFAULT_DIR : settings.getPluginDir();
        for (Filter pluginFilter : pluginFilterLoader.loadFromDirectory(pluginDir)) {
            filters.putIfAbsent(pluginFilter.getClass().getName(), pluginFilter);
        }
        List<String> classes = settings == null ? List.of() : settings.getClasses();
        if (classes == null) {
            return;
        }
        for (String className : classes) {
            if (className == null || className.isBlank()) {
                continue;
            }
            Filter configuredFilter = pluginFilterLoader.createFilter(className.trim());
            register(filters, configuredFilter);
            log.info("Loaded configured filter: name={}, order={}, class={}",
                    configuredFilter.getName(),
                    configuredFilter.getOrder(),
                    configuredFilter.getClass().getName());
        }
    }

    private static void register(Map<String, Filter> filters, Filter filter) {
        filters.put(filter.getClass().getName(), filter);
    }

    private static void logAssembledChain(List<Filter> orderedFilters) {
        log.info("Gateway filter chain ready, size={}", orderedFilters.size());
        for (Filter filter : orderedFilters) {
            log.info("Filter chain item: order={}, name={}, class={}",
                    filter.getOrder(),
                    filter.getName(),
                    filter.getClass().getName());
        }
    }

    /** Gateway 关闭时释放当前 Filter 插件 loader。 */
    public void close() {
        pluginFilterLoader.close();
    }
}
