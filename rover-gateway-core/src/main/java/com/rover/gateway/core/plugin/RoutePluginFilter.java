package com.rover.gateway.core.plugin;

import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.plugin.RoutePlugin;
import com.rover.common.util.Checks;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.route.RouteConfig;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 路由级插件执行过滤器：紧跟 {@code RouteMatchFilter(MIN+250)} 之后、{@code RateLimitFilter(MIN+300)} 之前执行。
 *
 * <p>热路径零分配设计：
 * <ul>
 *   <li>当命中路由未启用任何插件（{@code plugins.length == 0}）时，直接透传 {@code chain.doFilter(context)}，零对象分配；</li>
 *   <li>当路由存在插件时，仅使用轻量下标链按预编译数组顺序推进，无列表拷贝、无排序、无 Lambda 链开销。</li>
 * </ul>
 */
public class RoutePluginFilter implements Filter {

    /** 紧跟 RouteMatchFilter(MIN+250)，先于全局 RateLimitFilter(MIN+300) 与外挂 Filter。 */
    public static final int ORDER = Integer.MIN_VALUE + 275;

    /** 与全局限流协同识别的路由级限流插件名。 */
    public static final String RATE_LIMIT_PLUGIN_NAME = "rate-limit";

    private final Supplier<RoutePluginSnapshot> snapshotSupplier;

    public RoutePluginFilter(Supplier<RoutePluginSnapshot> snapshotSupplier) {
        this.snapshotSupplier = Checks.isNotNull(
                snapshotSupplier, () -> new IllegalArgumentException("插件快照提供器不能为空"));
    }

    @Override
    public String getName() {
        return "route-plugin";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        if (context.isCompleted()) {
            return CompletableFuture.completedFuture(null);
        }
        if (!(context instanceof GatewayRequestContext gatewayContext)) {
            return chain.doFilter(context);
        }
        RouteConfig route = gatewayContext.getRoute();
        if (route == null) {
            return chain.doFilter(context);
        }
        RoutePluginSnapshot snapshot = snapshotSupplier.get();
        CompiledPlugin[] plugins = snapshot == null ? RoutePluginSnapshot.EMPTY : snapshot.pluginsFor(route);
        if (plugins.length == 0) {
            return chain.doFilter(context);
        }
        return new RoutePluginChain(plugins, chain).doFilter(context);
    }

    /** 基于下标的轻量插件链，顺序推进当前路由的预编译插件数组后无缝交回外层 FilterChain。 */
    private static final class RoutePluginChain implements FilterChain {

        private final CompiledPlugin[] plugins;
        private final FilterChain outerChain;
        private volatile int index;

        RoutePluginChain(CompiledPlugin[] plugins, FilterChain outerChain) {
            this.plugins = plugins;
            this.outerChain = outerChain;
        }

        @Override
        public CompletableFuture<Void> doFilter(RequestContext context) {
            if (context.isCompleted()) {
                return CompletableFuture.completedFuture(null);
            }
            int current = this.index;
            if (current >= plugins.length) {
                return outerChain.doFilter(context);
            }
            this.index = current + 1;
            RoutePlugin plugin = plugins[current].instance();
            try {
                return plugin.execute(context, this);
            } catch (Exception err) {
                return CompletableFuture.failedFuture(err);
            }
        }
    }
}
