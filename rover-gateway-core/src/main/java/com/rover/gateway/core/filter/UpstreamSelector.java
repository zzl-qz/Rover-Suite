package com.rover.gateway.core.filter;

import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.health.InstanceHealthTracker;
import com.rover.gateway.core.loadbalance.LeastConnectionsLoadBalancer;
import com.rover.gateway.core.loadbalance.RandomLoadBalancer;
import com.rover.gateway.core.loadbalance.RoundRobinLoadBalancer;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.loadbalance.WeightedRoundRobinLoadBalancer;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.route.WeightedTargetRouter;
import com.rover.gateway.core.trace.TracePhase;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    private static final int HOST_PORT_CACHE_SIZE = 256;
    private static final int HOST_PORT_CACHE_MASK = HOST_PORT_CACHE_SIZE - 1;
    private static final int STATIC_ROUTE_CACHE_SIZE = 64;
    private static final int STATIC_ROUTE_CACHE_MASK = STATIC_ROUTE_CACHE_SIZE - 1;
    private static final String METADATA_BASE_URL = "baseUrl";
    private static final String METADATA_SCHEME = "scheme";
    private static final String METADATA_PROTOCOL = "protocol";
    private static final ChosenUpstream[] EMPTY_CHOSEN = new ChosenUpstream[0];

    /** 实例到 host:port 与协议基址（含静态/动态 metadata.scheme|protocol）的有界直接映射缓存，避免每请求重复拼接。 */
    private static final HostPortEntry[] HOST_PORT_CACHE = new HostPortEntry[HOST_PORT_CACHE_SIZE];

    private final DiscoveryType discoveryType;
    private final ServiceDiscovery serviceDiscovery;
    private final LoadBalancer loadBalancer;
    private final boolean needsClientIpForLoadBalance;
    private final InstanceCircuitBreaker circuitBreaker;
    private final RouteInstanceIsolationStore isolationStore;
    private final InstanceHealthTracker healthTracker;
    private final StaticRouteEntry[] staticRouteCache = new StaticRouteEntry[STATIC_ROUTE_CACHE_SIZE];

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
        this.needsClientIpForLoadBalance = loadBalancer != null
                && !(loadBalancer instanceof RoundRobinLoadBalancer)
                && !(loadBalancer instanceof RandomLoadBalancer)
                && !(loadBalancer instanceof WeightedRoundRobinLoadBalancer)
                && !(loadBalancer instanceof LeastConnectionsLoadBalancer);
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
        // 单目标版本无需计算粘性键（跳过客户端 IP 解析与哈希），保持与 WeightedTargetRouter 严格等价。
        if (targets.size() == 1) {
            RouteTarget only = targets.get(0);
            return only != null && only.weight() > 0 ? only : null;
        }
        return WeightedTargetRouter.select(route, stickyKey(route, context));
    }

    /** 在指定路由与版本下选择一台可用上游；{@code exclude} 用于重试时跳过已失败的 host:port。 */
    public ChosenUpstream select(
            RouteConfig route,
            RouteTarget target,
            GatewayRequestContext context,
            Set<String> exclude) {
        boolean traceEnabled = context != null && context.isTraceEnabled();
        long discoveryStart = traceEnabled ? System.nanoTime() : 0L;
        boolean useDiscovery = target != null && discoveryType.usesServiceDiscovery();
        StaticRouteEntry staticEntry = useDiscovery ? null : resolveStaticRoute(route);
        List<ServiceInstance> instances = useDiscovery
                ? (serviceDiscovery == null ? null : serviceDiscovery.getInstances(target.serviceName(), target.group()))
                : staticEntry.instances;
        String clusterKey = useDiscovery ? target.clusterKey() : staticEntry.clusterKey;
        if (traceEnabled) {
            context.markPhase(TracePhase.DISCOVERY.phaseName(), System.nanoTime() - discoveryStart);
        }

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
        if (staticEntry != null && target == null) {
            ChosenUpstream cachedChosen = staticEntry.chosenFor(chosen);
            if (cachedChosen != null) {
                return cachedChosen;
            }
        }
        return ChosenUpstream.of(cachedBaseUrlOf(chosen), chosen, target);
    }

    /** 判断同一版本内是否还有另一台可用实例，供重试前置判断（不推进 LB 指针）。 */
    public boolean hasSibling(RouteConfig route, RouteTarget target, ServiceInstance chosen) {
        if (chosen == null) {
            return false;
        }
        boolean useDiscovery = target != null && discoveryType.usesServiceDiscovery();
        StaticRouteEntry staticEntry = useDiscovery ? null : resolveStaticRoute(route);
        List<ServiceInstance> instances = useDiscovery
                ? (serviceDiscovery == null ? null : serviceDiscovery.getInstances(target.serviceName(), target.group()))
                : staticEntry.instances;
        if (instances == null || instances.size() <= 1) {
            return false;
        }
        List<ServiceInstance> candidates = applyIsolation(route, target, instances);
        if (candidates == null || candidates.size() <= 1) {
            return false;
        }
        String clusterKey = useDiscovery ? target.clusterKey() : staticEntry.clusterKey;
        candidates = applyHealthFilter(candidates, clusterKey);
        if (candidates.size() <= 1) {
            return false;
        }
        return hasAvailableSibling(candidates, chosen);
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
        return hostPortEntryOf(instance).hostPort;
    }

    public static String groupOf(RouteTarget target) {
        return target == null ? null : target.group();
    }

    private ServiceInstance chooseInstance(
            String clusterKey, List<ServiceInstance> candidates, GatewayRequestContext context) {
        // 单候选实例直接短路：跳过客户端 IP 字符串分配、LoadBalanceContext 分配与 LB 计数器访问。
        if (loadBalancer == null || candidates.size() == 1) {
            return candidates.get(0);
        }
        boolean traceEnabled = context != null && context.isTraceEnabled();
        long lbStart = traceEnabled ? System.nanoTime() : 0L;
        String clientIp = needsClientIpForLoadBalance ? resolveClientIp(context) : null;
        LoadBalanceContext lbContext = LoadBalanceContext.of(clusterKey, candidates, context, clientIp);
        ServiceInstance chosen = loadBalancer.choose(lbContext);
        if (traceEnabled) {
            context.markPhase(TracePhase.LOAD_BALANCE.phaseName(), System.nanoTime() - lbStart);
        }
        return chosen;
    }

    private boolean hasAvailableSibling(List<ServiceInstance> candidates, ServiceInstance chosen) {
        List<ServiceInstance> available = candidates;
        if (circuitBreaker != null) {
            available = circuitBreaker.filterAvailable(candidates);
            if (available == null || available.isEmpty()) {
                return false;
            }
        }
        String chosenHostPort = hostPortOf(chosen);
        for (int i = 0; i < available.size(); i++) {
            ServiceInstance candidate = available.get(i);
            if (candidate != null && !Objects.equals(chosenHostPort, hostPortOf(candidate))) {
                return true;
            }
        }
        return false;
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
        if (context == null || context.getChannelContext() == null || context.getChannelContext().channel() == null) {
            return null;
        }
        SocketAddress remote = context.getChannelContext().channel().remoteAddress();
        if (remote instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return remote == null ? null : remote.toString();
    }

    private StaticRouteEntry resolveStaticRoute(RouteConfig route) {
        if (route == null) {
            return StaticRouteEntry.EMPTY;
        }
        int slot = mixHash(System.identityHashCode(route)) & STATIC_ROUTE_CACHE_MASK;
        StaticRouteEntry cached = staticRouteCache[slot];
        if (cached != null && cached.matches(route)) {
            return cached;
        }
        String clusterKey = StaticUpstreamCluster.clusterKey(route);
        List<ServiceInstance> instances = StaticUpstreamCluster.instancesOf(route);
        ChosenUpstream[] chosenInstances = EMPTY_CHOSEN;
        if (instances != null && !instances.isEmpty()) {
            chosenInstances = new ChosenUpstream[instances.size()];
            for (int i = 0; i < instances.size(); i++) {
                ServiceInstance inst = instances.get(i);
                chosenInstances[i] = inst == null ? null : ChosenUpstream.of(cachedBaseUrlOf(inst), inst, null);
            }
        }
        StaticRouteEntry entry = StaticRouteEntry.of(route, clusterKey, instances, chosenInstances);
        staticRouteCache[slot] = entry;
        return entry;
    }

    static String cachedBaseUrlOf(ServiceInstance instance) {
        if (instance == null) {
            return null;
        }
        Map<String, String> metadata = instance.getMetadata();
        if (metadata == null || metadata.isEmpty()) {
            return hostPortEntryOf(instance).httpBaseUrl;
        }
        String base = metadata.get(METADATA_BASE_URL);
        if (base != null && !base.isBlank()) {
            return base;
        }
        String metaScheme = metadata.get(METADATA_SCHEME);
        String metaProtocol = metadata.get(METADATA_PROTOCOL);
        if ((metaScheme == null || metaScheme.isBlank())
                && (metaProtocol == null || metaProtocol.isBlank())) {
            return hostPortEntryOf(instance).httpBaseUrl;
        }
        return hostPortEntryWithScheme(instance, metaScheme, metaProtocol).metadataBaseUrl;
    }

    private static HostPortEntry hostPortEntryOf(ServiceInstance instance) {
        int slot = mixHash(System.identityHashCode(instance)) & HOST_PORT_CACHE_MASK;
        HostPortEntry cached = HOST_PORT_CACHE[slot];
        String host = instance.getHost();
        int port = instance.getPort();
        if (cached != null && cached.instance == instance
                && cached.port == port && Objects.equals(cached.host, host)) {
            return cached;
        }
        String hostPort = host + ":" + port;
        String formattedHost = formatHost(host);
        String httpBaseUrl = "http://" + formattedHost + ":" + port;
        HostPortEntry entry = new HostPortEntry(instance, host, port, hostPort, httpBaseUrl, null, null, httpBaseUrl);
        HOST_PORT_CACHE[slot] = entry;
        return entry;
    }

    private static HostPortEntry hostPortEntryWithScheme(
            ServiceInstance instance, String metaScheme, String metaProtocol) {
        int slot = mixHash(System.identityHashCode(instance)) & HOST_PORT_CACHE_MASK;
        HostPortEntry cached = HOST_PORT_CACHE[slot];
        String host = instance.getHost();
        int port = instance.getPort();
        if (cached != null
                && cached.instance == instance
                && cached.port == port
                && Objects.equals(cached.host, host)
                && Objects.equals(cached.metaScheme, metaScheme)
                && Objects.equals(cached.metaProtocol, metaProtocol)) {
            return cached;
        }
        String hostPort = (cached != null && cached.instance == instance
                && cached.port == port && Objects.equals(cached.host, host))
                ? cached.hostPort
                : host + ":" + port;
        String httpBaseUrl = (cached != null && cached.instance == instance
                && cached.port == port && Objects.equals(cached.host, host))
                ? cached.httpBaseUrl
                : "http://" + formatHost(host) + ":" + port;
        String resolvedBaseUrl = StaticUpstreamCluster.baseUrlOf(instance);
        HostPortEntry entry = new HostPortEntry(
                instance, host, port, hostPort, httpBaseUrl, metaScheme, metaProtocol, resolvedBaseUrl);
        HOST_PORT_CACHE[slot] = entry;
        return entry;
    }

    private static String formatHost(String host) {
        if (host == null) {
            return "";
        }
        return host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    private static int mixHash(int h) {
        return h ^ (h >>> 16);
    }

    private static final class HostPortEntry {
        final ServiceInstance instance;
        final String host;
        final int port;
        final String hostPort;
        final String httpBaseUrl;
        final String metaScheme;
        final String metaProtocol;
        final String metadataBaseUrl;

        HostPortEntry(
                ServiceInstance instance,
                String host,
                int port,
                String hostPort,
                String httpBaseUrl,
                String metaScheme,
                String metaProtocol,
                String metadataBaseUrl) {
            this.instance = instance;
            this.host = host;
            this.port = port;
            this.hostPort = hostPort;
            this.httpBaseUrl = httpBaseUrl;
            this.metaScheme = metaScheme;
            this.metaProtocol = metaProtocol;
            this.metadataBaseUrl = metadataBaseUrl;
        }
    }

    private static final class StaticRouteEntry {
        static final StaticRouteEntry EMPTY = new StaticRouteEntry(
                null, null, null, null, List.of(), "static:unknown", List.of(), EMPTY_CHOSEN);

        final RouteConfig route;
        final String id;
        final String businessPrefix;
        final String targetUrl;
        final List<String> targetUrlsSnapshot;
        final String clusterKey;
        final List<ServiceInstance> instances;
        final ChosenUpstream[] chosenInstances;

        private StaticRouteEntry(
                RouteConfig route,
                String id,
                String businessPrefix,
                String targetUrl,
                List<String> targetUrlsSnapshot,
                String clusterKey,
                List<ServiceInstance> instances,
                ChosenUpstream[] chosenInstances) {
            this.route = route;
            this.id = id;
            this.businessPrefix = businessPrefix;
            this.targetUrl = targetUrl;
            this.targetUrlsSnapshot = targetUrlsSnapshot;
            this.clusterKey = clusterKey;
            this.instances = instances;
            this.chosenInstances = chosenInstances;
        }

        static StaticRouteEntry of(
                RouteConfig route,
                String clusterKey,
                List<ServiceInstance> instances,
                ChosenUpstream[] chosenInstances) {
            List<String> rawUrls = route.getTargetUrls();
            List<String> snapshot = rawUrls == null || rawUrls.isEmpty() ? List.of() : List.copyOf(rawUrls);
            return new StaticRouteEntry(
                    route,
                    route.getId(),
                    route.getBusinessPrefix(),
                    route.getTargetUrl(),
                    snapshot,
                    clusterKey,
                    instances == null ? List.of() : instances,
                    chosenInstances == null ? EMPTY_CHOSEN : chosenInstances);
        }

        ChosenUpstream chosenFor(ServiceInstance candidate) {
            if (chosenInstances.length == 1) {
                ChosenUpstream single = chosenInstances[0];
                return single != null && single.instance() == candidate ? single : null;
            }
            for (int i = 0; i < chosenInstances.length; i++) {
                ChosenUpstream entry = chosenInstances[i];
                if (entry != null && entry.instance() == candidate) {
                    return entry;
                }
            }
            return null;
        }

        boolean matches(RouteConfig candidate) {
            if (route != candidate) {
                return false;
            }
            if (!Objects.equals(id, candidate.getId())
                    || !Objects.equals(businessPrefix, candidate.getBusinessPrefix())
                    || !Objects.equals(targetUrl, candidate.getTargetUrl())) {
                return false;
            }
            List<String> currentUrls = candidate.getTargetUrls();
            if (targetUrlsSnapshot.isEmpty()) {
                return currentUrls == null || currentUrls.isEmpty();
            }
            return currentUrls != null && targetUrlsSnapshot.equals(currentUrls);
        }
    }
}
