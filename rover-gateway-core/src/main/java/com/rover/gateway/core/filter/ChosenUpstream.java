package com.rover.gateway.core.filter;

import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.route.RouteTarget;

/**
 * 上游选择结果：携带目标基础地址、选中实例与版本目标；
 * {@code target} 为空表示静态路由（无版本概念），{@code circuitOpen} 为 true 表示候选实例已全部熔断。
 */
public record ChosenUpstream(String baseUrl, ServiceInstance instance, RouteTarget target, boolean circuitOpen) {

    public static ChosenUpstream of(String baseUrl, ServiceInstance instance, RouteTarget target) {
        return new ChosenUpstream(baseUrl, instance, target, false);
    }

    public static ChosenUpstream allOpen(RouteTarget target) {
        return new ChosenUpstream(null, null, target, true);
    }
}
