package com.rover.gateway.core.runtime;

import com.rover.common.concurrent.PeriodicTask;
import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.LongLivedRegistry;
import com.rover.gateway.core.proxy.ProxyOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteMatcher;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * 长连接（SSE / WebSocket）生命周期协调器：负责路由变更/实例隔离后的定向排空、
 * 与服务发现的周期性对账以及停机排空。
 */
@Slf4j
final class StreamLifecycleCoordinator {

    private final HttpProxyClient proxyClient;
    private final Supplier<RouteMatcher> routeMatcherSupplier;
    private final RouteInstanceIsolationStore instanceIsolationStore;
    private final DiscoveryType discoveryType;
    private final ServiceDiscovery serviceDiscovery;
    private final long drainJitterMillis;
    private final long reconcileIntervalMillis;
    private final PeriodicTask reconcileTask = new PeriodicTask("gateway-stream-reconcile");

    StreamLifecycleCoordinator(
            HttpProxyClient proxyClient,
            Supplier<RouteMatcher> routeMatcherSupplier,
            RouteInstanceIsolationStore instanceIsolationStore,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            long drainJitterMillis,
            long reconcileIntervalMillis) {
        this.proxyClient = proxyClient;
        this.routeMatcherSupplier = routeMatcherSupplier;
        this.instanceIsolationStore = instanceIsolationStore;
        this.discoveryType = discoveryType;
        this.serviceDiscovery = serviceDiscovery;
        this.drainJitterMillis = drainJitterMillis;
        this.reconcileIntervalMillis = reconcileIntervalMillis;
    }

    void start() {
        if (reconcileIntervalMillis > 0) {
            reconcileTask.start(this::reconcileWithDiscovery, reconcileIntervalMillis, reconcileIntervalMillis);
        }
    }

    void stop() {
        reconcileTask.stop();
    }

    void drainAll(long timeoutMillis) {
        proxyClient.drainAllStreams(timeoutMillis);
    }

    List<LongLivedRegistry.Entry> entries() {
        return proxyClient.streamEntries();
    }

    int drain(String reason, Predicate<LongLivedRegistry.Entry> filter) {
        int matched = proxyClient.drainStreams(filter, drainJitterMillis);
        if (matched > 0) {
            log.info("排空长连接: reason={}, count={}, jitterMillis={}", reason, matched, drainJitterMillis);
        }
        return matched;
    }

    /** 实例被隔离时，立即排空该路由代次下连在该 host:port 上的存量长连接。 */
    int drainIsolatedInstance(String routeUid, long generation, String host, int port) {
        String hostPort = host + ":" + port;
        return drain("实例被隔离 " + hostPort, entry -> {
            ProxyOptions.StreamOwner owner = entry.owner();
            return owner != null
                    && routeUid != null
                    && routeUid.equals(owner.routeUid())
                    && owner.generation() == generation
                    && hostPort.equals(entry.hostPort());
        });
    }

    /** 建立与排空共用同一套路由有效性判定；仅修改超时或前缀时仍保留指向同一目标的流。 */
    boolean isRouteCurrent(LongLivedRegistry.Entry entry) {
        ProxyOptions.StreamOwner owner = entry.owner();
        if (owner == null || owner.routeUid() == null) {
            return true;
        }
        // 隔离发生时请求可能还在等待上游握手，登记前按原始实例身份复查。
        if (owner.isolationKey() != null && instanceIsolationStore.isolates(owner.isolationKey())) {
            return false;
        }
        RouteConfig route = routeMatcherSupplier.get().findByUid(owner.routeUid());
        if (route == null) {
            return false;
        }
        if (owner.serviceName() != null) {
            return route.getTargets() != null && route.getTargets().stream().anyMatch(target ->
                    owner.serviceName().equals(target.serviceName())
                            && Objects.equals(owner.group(), target.group())
                            && target.weight() > 0);
        }
        return StaticUpstreamCluster.resolve(route).stream()
                .anyMatch(instance -> entry.hostPort().equals(instance.getHost() + ":" + instance.getPort()));
    }

    /**
     * 对账服务发现：长连接所连实例已从注册中心下线时优雅结束连接。
     * 发现结果为空时不动手（更可能是注册中心故障，避免误杀全量流）。
     */
    private void reconcileWithDiscovery() {
        if (!discoveryType.usesServiceDiscovery() || serviceDiscovery == null) {
            return;
        }
        Map<String, Set<String>> liveByCluster = new HashMap<>();
        drain("实例已从服务发现下线", entry -> {
            ProxyOptions.StreamOwner owner = entry.owner();
            if (owner == null || owner.serviceName() == null) {
                return false;
            }
            String cluster = owner.serviceName() + "@" + (owner.group() == null ? "" : owner.group());
            Set<String> live = liveByCluster.computeIfAbsent(cluster, key -> {
                List<ServiceInstance> instances = serviceDiscovery.getInstances(owner.serviceName(), owner.group());
                Set<String> hostPorts = new HashSet<>();
                if (instances != null) {
                    for (ServiceInstance instance : instances) {
                        hostPorts.add(instance.getHost() + ":" + instance.getPort());
                    }
                }
                return hostPorts;
            });
            return !live.isEmpty() && !live.contains(entry.hostPort());
        });
    }
}
