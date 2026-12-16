package com.rover.gateway.core.filter;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.health.InstanceHealthTracker;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.route.WeightedTargetRouter;
import com.rover.gateway.core.trace.TracePhase;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 上游选择器：负责灰度版本路由、实例列表获取、路由级人工隔离、主动健康过滤、熔断过滤与负载均衡选点。
 * 同时被 {@link UpstreamSelectFilter}（首次选点）和 {@link ProxyForwardFilter}（连不上换台重试）复用。
 */
@Slf4j
public class UpstreamSelector {

    /** 仅在过滤器链装配阶段临时传递运行时健康追踪器，构造后固化为 final 字段，热路径零 ThreadLocal 访问。 */
    private static final ThreadLocal<InstanceHealthTracker> SCOPED_HEALTH_TRACKER = new ThreadLocal<>();

    private final DiscoveryType discoveryType;
    private final ServiceDiscovery serviceDiscovery;
    private final LoadBalancer loadBalancer;
    private final InstanceCircuitBreaker circuitBreaker;
    private final RouteInstanceIsolationStore isolationStore;
    private final InstanceHealthTracker healthTracker;

    public UpstreamSelector(
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            InstanceCircuitBreaker circuitBreaker,
            RouteInstanceIsolationStore isolationStore) {
        this(discoveryType, serviceDiscovery, loadBalancer, circuitBreaker, isolationStore,
                SCOPED_HEALTH_TRACKER.get());
    }

    public UpstreamSelector(
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            InstanceCircuitBreaker circuitBreaker,
            RouteInstanceIsolationStore isolationStore,
            InstanceHealthTracker healthTracker) {
        this.discoveryType = discoveryType == null ? DiscoveryType.STATIC : discoveryType;
        this.serviceDiscovery = serviceDiscovery;
        this.loadBalancer = loadBalancer;
        this.circuitBreaker = circuitBreaker;
        this.isolationStore = isolationStore;
        this.healthTracker = healthTracker;
    }

    /** 在当前线程装配作用域内绑定主动健康追踪器，确保通过标准装配器构造的 Selector 自动接入健康过滤。 */
    public static <T> T withHealthTracker(InstanceHealthTracker tracker, Supplier<T> action) {
        InstanceHealthTracker previous = SCOPED_HEALTH_TRACKER.get();
        if (tracker == null) {
            SCOPED_HEALTH_TRACKER.remove();
        } else {
            SCOPED_HEALTH_TRACKER.set(tracker);
        }
        try {
            return action.get();
        } finally {
            if (previous == null) {
                SCOPED_HEALTH_TRACKER.remove();
            } else {
                SCOPED_HEALTH_TRACKER.set(previous);
            }
        }
    }

    /** 动态路由先按权重与粘性键选定版本目标；静态路由没有版本概念，返回 null。 */
    public RouteTarget resolveTarget(RouteConfig route, GatewayRequestContext context) {
        List<RouteTarget> targets = route.getTargets();
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        return WeightedTargetRouter.select(route, stickyKey(route, context));
    }

    /** 在指定路由与版本下选择一台可用上游；{@code exclude} 用于重试时跳过已失败的 host:port。 */
    public ChosenUpstream select(
            RouteConfig route,
            RouteTarget target,
            GatewayRequestContext context,
            Set<String> exclude) {
        long discoveryStart = System.nanoTime();
        List<ServiceInstance> instances = listInstances(route, target);
        String clusterKey = clusterKeyOf(route, target);
        context.markPhase(TracePhase.DISCOVERY.phaseName(), System.nanoTime() - discoveryStart);

        if (instances == null || instances.isEmpty()) {
            log.warn("无可用上游: discovery={}, clusterKey={}", discoveryType, clusterKey);
            return null;
        }

        List<ServiceInstance> candidates = applyIsolation(route, target, instances);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        candidates = applyHealthFilter(candidates, clusterKey);
        if (candidates.isEmpty()) {
            return null;
        }
        candidates = applyCircuitAndExclude(candidates, exclude);
        if (candidates == null) {
            return exclude.isEmpty() ? ChosenUpstream.allOpen(target) : null;
        }
        if (candidates.isEmpty()) {
            return null;
        }

        ServiceInstance chosen = chooseInstance(clusterKey, candidates, context);
        if (chosen == null) {
            return null;
        }
        return ChosenUpstream.of(StaticUpstreamCluster.baseUrlOf(chosen), chosen, target);
    }

    /** 判断同一版本内是否还有另一台可用实例，供重试前置判断（不推进 LB 指针）。 */
    public boolean hasSibling(RouteConfig route, RouteTarget target, ServiceInstance chosen) {
        if (chosen == null) {
            return false;
        }
        List<ServiceInstance> instances = listInstances(route, target);
        if (instances == null || instances.isEmpty()) {
            return false;
        }
        List<ServiceInstance> candidates = applyIsolation(route, target, instances);
        if (candidates == null || candidates.isEmpty()) {
            return false;
        }
        candidates = applyHealthFilter(candidates, clusterKeyOf(route, target));
        if (candidates.isEmpty()) {
            return false;
        }
        candidates = applyCircuitAndExclude(candidates, Set.of(hostPortOf(chosen)));
        return candidates != null && !candidates.isEmpty();
    }

    /**
     * 主动健康检查过滤：所有实例健康时直接原样返回（零分配、零锁）；
     * 若全部候选实例均被主动健康检查标记为 UNHEALTHY，则与熔断语义保持一致直接返回空列表（上层回 503）并打印告警。
     */
    List<ServiceInstance> applyHealthFilter(List<ServiceInstance> candidates, String clusterKey) {
        if (healthTracker == null || !healthTracker.hasUnhealthy() || candidates == null || candidates.isEmpty()) {
            return candidates;
        }
        List<ServiceInstance> healthy = healthTracker.filterHealthy(candidates);
        if (healthy.isEmpty()) {
            log.warn("所有候选上游实例均处于主动健康检查 UNHEALTHY 状态，拒绝选点: clusterKey={}, total={}",
                    clusterKey, candidates.size());
            return List.of();
        }
        return healthy;
    }

    /** 路由级人工/Agent 实例隔离优先于发现健康状态与熔断恢复；存储不可读时 fail-closed。 */
    List<ServiceInstance> applyIsolation(RouteConfig route, RouteTarget target, List<ServiceInstance> instances) {
        if (isolationStore != null && !isolationStore.isReadable()) {
            return List.of();
        }
        if (isolationStore == null || route.getResourceUid() == null || route.getResourceUid().isBlank()
                || route.getGeneration() <= 0 || instances == null || instances.isEmpty()) {
            return instances;
        }
        String service = target == null ? instances.get(0).getServiceName() : target.serviceName();
        String group = target == null ? instances.get(0).getGroup() : target.group();
        var isolated = isolationStore.active(route.getResourceUid(), route.getGeneration(), route.getId(), service, group);
        if (isolated.isEmpty()) {
            return instances;
        }
        List<ServiceInstance> available = new ArrayList<>(instances.size());
        for (ServiceInstance instance : instances) {
            String id = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                    ? hostPortOf(instance) : instance.getInstanceId();
            String instanceGroup = instance.getGroup() == null ? "" : instance.getGroup();
            RouteInstanceIsolationStore.Key key = new RouteInstanceIsolationStore.Key(
                    route.getResourceUid(), route.getGeneration(), route.getId(),
                    service, instanceGroup, id, instance.getHost(), instance.getPort());
            if (!isolationStore.isolates(key)) {
                available.add(instance);
            }
        }
        return available;
    }

    public static String hostPortOf(ServiceInstance instance) {
        if (instance == null) {
            return null;
        }
        return instance.getHost() + ":" + instance.getPort();
    }

    public static String groupOf(RouteTarget target) {
        return target == null ? null : target.group();
    }

    private ServiceInstance chooseInstance(
            String clusterKey, List<ServiceInstance> candidates, GatewayRequestContext context) {
        if (loadBalancer == null) {
            return candidates.get(0);
        }
        long lbStart = System.nanoTime();
        LoadBalanceContext lbContext = LoadBalanceContext.of(
                clusterKey, candidates, context, resolveClientIp(context));
        ServiceInstance chosen = loadBalancer.choose(lbContext);
        context.markPhase(TracePhase.LOAD_BALANCE.phaseName(), System.nanoTime() - lbStart);
        return chosen;
    }

    /**
     * 读取发现缓存或静态集群，不走 LB。
     * 某版本组无可用实例时直接返回空列表（上层回 503），绝不静默回落到其他版本。
     */
    private List<ServiceInstance> listInstances(RouteConfig route, RouteTarget target) {
        if (target != null && discoveryType.usesServiceDiscovery()) {
            if (serviceDiscovery == null) {
                return null;
            }
            return serviceDiscovery.getInstances(target.serviceName(), target.group());
        }
        return StaticUpstreamCluster.instancesOf(route);
    }

    /** 熔断过滤后再剔除已尝试实例；返回 null 表示全部熔断（仅首次选点转成 CIRCUIT_OPEN）。 */
    private List<ServiceInstance> applyCircuitAndExclude(List<ServiceInstance> instances, Set<String> exclude) {
        List<ServiceInstance> candidates = instances;
        if (circuitBreaker != null) {
            candidates = circuitBreaker.filterAvailable(instances);
            if (candidates == null || candidates.isEmpty()) {
                return null;
            }
        }
        if (exclude == null || exclude.isEmpty()) {
            return candidates;
        }
        List<ServiceInstance> filtered = new ArrayList<>(candidates.size());
        for (ServiceInstance instance : candidates) {
            if (instance != null && !exclude.contains(hostPortOf(instance))) {
                filtered.add(instance);
            }
        }
        return filtered;
    }

    /** 粘性键：配置的请求头优先，缺失时退回客户端直连 IP。 */
    private String stickyKey(RouteConfig route, GatewayRequestContext context) {
        String header = route.getStickyHeader();
        if (header != null && !header.isBlank()) {
            String value = context.getRequest().headers().get(header);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return resolveClientIp(context);
    }

    private static String resolveClientIp(GatewayRequestContext context) {
        SocketAddress remote = context.getChannelContext().channel().remoteAddress();
        if (remote instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return remote == null ? null : remote.toString();
    }

    private static String clusterKeyOf(RouteConfig route, RouteTarget target) {
        return target != null ? target.clusterKey() : StaticUpstreamCluster.clusterKey(route);
    }
}
