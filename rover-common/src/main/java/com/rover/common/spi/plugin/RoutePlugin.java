package com.rover.common.spi.plugin;

import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.filter.RequestContext;
import java.util.concurrent.CompletableFuture;

/**
 * 路由级插件执行契约（函数式接口）。
 *
 * <p>实例由 {@link RoutePluginFactory#create(java.util.Map)} 在路由编译阶段预编译生成，
 * 应当保持不可变且线程安全，热路径执行期间不得重复解析原始配置 Map。
 */
@FunctionalInterface
public interface RoutePlugin {

    /**
     * 在命中路由的数据面链路中执行插件逻辑。
     *
     * <p>放行时返回 {@code chain.doFilter(context)}；短路拦截时写回响应后直接返回
     * {@code CompletableFuture.completedFuture(null)}。
     *
     * @param context 请求上下文
     * @param chain   后续插件与转发链路
     * @return 异步执行结果
     */
    CompletableFuture<Void> execute(RequestContext context, FilterChain chain);

    /**
     * 插件实例下线或热更新替换后的资源释放钩子（如限流器定时清理、客户端连接等）。
     * 默认无操作。
     */
    default void close() {
    }
}
