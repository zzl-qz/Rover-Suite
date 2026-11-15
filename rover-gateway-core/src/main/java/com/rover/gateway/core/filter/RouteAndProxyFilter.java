package com.rover.gateway.core.filter;

import com.rover.common.constants.HttpConstants;
import com.rover.common.model.ServiceInstance;
import com.rover.common.spi.filter.Filter;
import com.rover.common.spi.filter.FilterChain;
import com.rover.common.spi.loadbalance.LoadBalanceContext;
import com.rover.common.spi.loadbalance.LoadBalancer;
import com.rover.common.spi.filter.RequestContext;
import com.rover.common.spi.discovery.ServiceDiscovery;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.circuit.InstanceCircuitBreaker;
import com.rover.gateway.core.filter.retry.RetrySettings;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.metrics.MetricsRegistry;
import com.rover.gateway.core.proxy.HttpProxyClient;
import com.rover.gateway.core.proxy.InboundBodyPipe;
import com.rover.gateway.core.proxy.ProxyOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteMatcher;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteTarget;
import com.rover.gateway.core.route.WeightedTargetRouter;
import com.rover.gateway.core.trace.TracePhase;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * Author: Daylight
 * Created: 2026-08-08 16:53:00
 * Description: 终端过滤器：路由匹配 + 选上游 + 真实转发，静态多 IP / 动态发现实例统一走 LoadBalancer
 */
@Slf4j
public class RouteAndProxyFilter implements Filter {

    public static final int ORDER = Integer.MAX_VALUE;

    private final RouteMatcher routeMatcher;
    private final HttpProxyClient proxyClient;
    private final DiscoveryType discoveryType;
    private final ServiceDiscovery serviceDiscovery;
    private final LoadBalancer loadBalancer;
    private final MetricsRegistry metricsRegistry;
    private final InstanceCircuitBreaker circuitBreaker;
    private final RetrySettings retry;
    private final RouteInstanceIsolationStore isolationStore;

    public RouteAndProxyFilter(RouteMatcher routeMatcher, HttpProxyClient proxyClient) {
        this(routeMatcher, proxyClient, DiscoveryType.STATIC, null, null, null, null);
    }

    public RouteAndProxyFilter(
            RouteMatcher routeMatcher,
            HttpProxyClient proxyClient,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer) {
        this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer, null, null);
    }

    public RouteAndProxyFilter(
            RouteMatcher routeMatcher,
            HttpProxyClient proxyClient,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry) {
        this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer, metricsRegistry, null);
    }

    public RouteAndProxyFilter(
            RouteMatcher routeMatcher,
            HttpProxyClient proxyClient,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry,
            InstanceCircuitBreaker circuitBreaker) {
        this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer, metricsRegistry,
                circuitBreaker, null, null);
    }

    public RouteAndProxyFilter(
            RouteMatcher routeMatcher,
            HttpProxyClient proxyClient,
            DiscoveryType discoveryType,
            ServiceDiscovery serviceDiscovery,
            LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry,
            InstanceCircuitBreaker circuitBreaker,
            RetrySettings retry) {
        this(routeMatcher, proxyClient, discoveryType, serviceDiscovery, loadBalancer, metricsRegistry,
                circuitBreaker, retry, null);
    }

    public RouteAndProxyFilter(RouteMatcher routeMatcher, HttpProxyClient proxyClient,
            DiscoveryType discoveryType, ServiceDiscovery serviceDiscovery, LoadBalancer loadBalancer,
            MetricsRegistry metricsRegistry, InstanceCircuitBreaker circuitBreaker, RetrySettings retry,
            RouteInstanceIsolationStore isolationStore) {
        this.routeMatcher = routeMatcher;
        this.proxyClient = proxyClient;
        this.discoveryType = discoveryType == null ? DiscoveryType.STATIC : discoveryType;
        this.serviceDiscovery = serviceDiscovery;
        this.loadBalancer = loadBalancer;
        this.metricsRegistry = metricsRegistry;
        this.circuitBreaker = circuitBreaker;
        this.retry = retry;
        this.isolationStore = isolationStore;
    }

    @Override
    public String getName() {
        return "route-and-proxy";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public CompletableFuture<Void> doFilter(RequestContext context, FilterChain chain) {
        GatewayRequestContext gatewayContext = (GatewayRequestContext) context;
        if (gatewayContext.isCompleted()) {
            return CompletableFuture.completedFuture(null);
        }

        // Filter 链（前置）：从请求开始到本终端过滤器执行，扣除已标记阶段（receive）
        long filterStartNanos = System.nanoTime();
        long filterCostNanos = filterStartNanos - gatewayContext.getStartNanos() - gatewayContext.phaseCostSumNanos();
        gatewayContext.markPhase(TracePhase.FILTER.phaseName(), Math.max(0, filterCostNanos));

        String requestPath = gatewayContext.getRequestPath();
        long routeStartNanos = System.nanoTime();
        RouteConfig route = routeMatcher.match(requestPath);
        gatewayContext.markPhase(TracePhase.ROUTE.phaseName(), System.nanoTime() - routeStartNanos);
        if (route == null) {
            gatewayContext.writeText(HttpResponseStatus.NOT_FOUND, "No route matched: " + requestPath, "ROUTE_UNMATCHED");
            return CompletableFuture.completedFuture(null);
        }

        // 路由一旦匹配上就先挂到上下文，再谈选上游。
        // 后面两条拒绝路径（熔断打开、没有可用上游）也会回 503，而指标要靠这里的 routeId 与版本
        // 归因；挂晚了它们会被记成「未匹配路由」，现象是「某条路由没有可用上游」，
        // 在指标上却表现为「路由表配错了」。
        gatewayContext.setRoute(route);

        // 分级选上游：动态路由先按权重+粘性选版本，再在版本内选实例
        RouteTarget target = resolveTarget(route, gatewayContext);
        gatewayContext.setRouteTarget(target);
        ChosenUpstream chosen = resolveUpstream(route, target, gatewayContext, Set.of());
        // 都熔断了，就直接会503就行
        if (chosen != null && chosen.circuitOpen()) {
            if (metricsRegistry != null) {
                metricsRegistry.recordReject(
                        HttpConstants.REJECT_CIRCUIT_OPEN, route.getId(), groupOf(target));
            }
            log.warn("All upstreams circuit-open, routeId={}, path={}, reason={}",
                    route.getId(), requestPath, HttpConstants.REJECT_CIRCUIT_OPEN);
            gatewayContext.writeText(
                    HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "Circuit open for route: " + route.getId(),
                    HttpConstants.REJECT_CIRCUIT_OPEN);
            return CompletableFuture.completedFuture(null);
        }
        // 没有后台
        if (chosen == null || chosen.baseUrl() == null) {
            if (metricsRegistry != null) {
                metricsRegistry.recordReject(
                        HttpConstants.REJECT_NO_UPSTREAM, route.getId(), groupOf(target));
            }
            log.warn("No available upstream, routeId={}, path={}, reason={}",
                    route.getId(), requestPath, HttpConstants.REJECT_NO_UPSTREAM);
            gatewayContext.writeText(
                    HttpResponseStatus.SERVICE_UNAVAILABLE,
                    "No available upstream for route: " + route.getId(),
                    HttpConstants.REJECT_NO_UPSTREAM);
            return CompletableFuture.completedFuture(null);
        }

        boolean mayRetry = retry != null && retry.isEnabled() && hasSibling(route, target, chosen.instance());
        long proxyStartNanos = System.nanoTime();
        return forwardOnce(gatewayContext, route, requestPath, chosen, !mayRetry)
                .thenCompose(first -> retryOrFinish(gatewayContext, route, target, requestPath, chosen, first, mayRetry))
                .thenApply(attempt -> {
                    gatewayContext.markPhase(TracePhase.PROXY.phaseName(), System.nanoTime() - proxyStartNanos);
                    // Final status and origin are committed together below.
                    gatewayContext.setUpstreamHostPort(hostPortOf(attempt.instance()));
                    gatewayContext.setUpstreamCostMillis(attempt.result().upstreamCostMillis());
                    gatewayContext.setUpstreamConnectFail(attempt.result().connectFail());
                    gatewayContext.setUpstreamTimeout(attempt.result().timeout());
                    gatewayContext.completeProxy(attempt.result());
                    return null;
                });
    }

    private CompletableFuture<Attempt> retryOrFinish(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            RouteTarget target,
            String requestPath,
            ChosenUpstream firstChosen,
            Attempt first,
            boolean mayRetry) {
        if (!shouldRetry(mayRetry, first.result(), gatewayContext.getBodyPipe())) {
            // 补写错误包只应由「首枪确实失败」驱动：正常响应（200/4xx/5xx）已经完整写出，
            // 再补一个 502 会污染 keep-alive 连接，让客户端把它当成下一个请求的响应。
            if (mayRetry && isRetryableFailure(first.result())) {
                proxyClient.writeDeferredError(gatewayContext.getChannelContext(), first.result());
                if (gatewayContext.getBodyPipe().canReplay()) {
                    gatewayContext.getBodyPipe().abort();
                }
            }
            return CompletableFuture.completedFuture(first);
        }
        // 换台只在同一版本内换：跨版本重试会污染灰度比例的观测口径
        ChosenUpstream next = resolveUpstream(
                route, target, gatewayContext, Set.of(hostPortOf(firstChosen.instance())));
        if (next == null || next.circuitOpen() || next.baseUrl() == null) {
            if (isRetryableFailure(first.result())) {
                proxyClient.writeDeferredError(gatewayContext.getChannelContext(), first.result());
            }
            if (gatewayContext.getBodyPipe().canReplay()) {
                gatewayContext.getBodyPipe().abort();
            }
            return CompletableFuture.completedFuture(first);
        }
        if (metricsRegistry != null) {
            metricsRegistry.recordRetryConnect();
        }
        log.info(
                "连不上换台: from={}, to={}, routeId={}",
                hostPortOf(firstChosen.instance()),
                hostPortOf(next.instance()),
                route.getId());
        return forwardOnce(gatewayContext, route, requestPath, next, true);
    }

    private CompletableFuture<Attempt> forwardOnce(
            GatewayRequestContext gatewayContext,
            RouteConfig route,
            String requestPath,
            ChosenUpstream chosen,
            boolean writeClientError) {
        String targetUrl = joinUrl(
                chosen.baseUrl(),
                gatewayContext.getRequest().uri(),
                requestPath,
                route.getStripPrefix());
        gatewayContext.setTargetUrl(targetUrl);
        log.debug(
                "Gateway route matched: routeId={}, businessPrefix={}, version={}, targetUrl={}, lb={}",
                route.getId(),
                route.getBusinessPrefix(),
                chosen.target() == null ? "static" : chosen.target().label(),
                HttpProxyClient.redactTargetUrl(targetUrl),
                loadBalancer == null ? "none" : loadBalancer.name());

        ServiceInstance instance = chosen.instance();
        if (loadBalancer != null && instance != null) {
            loadBalancer.onStart(instance);
        }
        // 熔断结果只报一次。长连接的请求要几小时才「完成」，握手成功那一刻就该报健康：
        // 否则半开探测恰好是一条 SSE 时，实例会在整条流存活期间一直卡在半开。
        AtomicBoolean breakerReported = new AtomicBoolean();
        Runnable established = () -> {
            if (circuitBreaker != null && instance != null && breakerReported.compareAndSet(false, true)) {
                circuitBreaker.onResult(instance, true);
            }
        };
        return proxyClient
                .forwardAsync(
                        gatewayContext.getChannelContext(),
                        gatewayContext.getRequest(),
                        targetUrl,
                        gatewayContext.getBodyPipe(),
                        writeClientError,
                        proxyOptions(route, chosen.target(), instance, established))
                .whenComplete((result, err) -> {
                    if (loadBalancer != null && instance != null) {
                        loadBalancer.onComplete(instance);
                    }
                    if (circuitBreaker != null && instance != null && breakerReported.compareAndSet(false, true)) {
                        if (err == null && result != null && result.admissionRejected()) {
                            // 网关自己的准入拒绝不是上游的错，也不是上游健康的证据
                            circuitBreaker.onAbandoned(instance);
                        } else {
                            circuitBreaker.onResult(instance, isUpstreamAlive(result, err));
                        }
                    }
                })
                .thenApply(result -> {
                    gatewayContext.recordAttempt(hostPortOf(instance), chosen.target(), result);
                    return new Attempt(result, instance);
                });
    }

    /** 路由级超时覆盖，以及这条请求若变成长连接时的归属（用于实例下线、路由变更时定向排空）。 */
    private static ProxyOptions proxyOptions(RouteConfig route, RouteTarget target, ServiceInstance instance,
                                             Runnable onEstablished) {
        RouteInstanceIsolationStore.Key isolationKey = null;
        // routeId 在普通路由中可省略，但管理端实例隔离要求完整身份。
        if (instance != null && route.getResourceUid() != null && !route.getResourceUid().isBlank()
                && route.getId() != null && !route.getId().isBlank() && route.getGeneration() > 0) {
            String instanceId = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                    ? instance.getHost() + ":" + instance.getPort() : instance.getInstanceId();
            isolationKey = new RouteInstanceIsolationStore.Key(route.getResourceUid(), route.getGeneration(),
                    route.getId(), target == null ? instance.getServiceName() : target.serviceName(),
                    instance.getGroup(), instanceId, instance.getHost(), instance.getPort());
        }
        return new ProxyOptions(
                route.getRequestTimeoutMillis(),
                route.getStreamIdleTimeoutSeconds(),
                new ProxyOptions.StreamOwner(
                        route.getResourceUid(), route.getId(), route.getGeneration(),
                        target == null ? null : target.serviceName(),
                        target == null ? null : target.group(), isolationKey),
                onEstablished);
    }

    /** 只救连不上，而且 body 还在。请求超时、5xx、已经发出去的都不换台。 */
    static boolean shouldRetry(boolean enabled, HttpProxyClient.ProxyResult result, InboundBodyPipe body) {
        if (!enabled || result == null || !result.deferredError() || !result.connectFail() || result.timeout()) {
            return false;
        }
        return body != null && body.canReplay();
    }

    /**
     * 这一枪是不是「真出了错、需要给客户端补一个错误响应」。
     *
     * <p>{@code writeClientError=false} 时错误回写被推到上层，所以这里的判断是唯一的闸门：
     * 只要有状态码就说明响应已经交给客户端（2xx/3xx/4xx/5xx 都是），不能再补第二个。
     * 只有拿不到任何状态码（连接失败、超时、上游中途断开）才算真失败。
     */
    static boolean isRetryableFailure(HttpProxyClient.ProxyResult result) {
        if (result == null) {
            return false;
        }
        if (result.connectFail() || result.timeout()) {
            return true;
        }
        // 0 表示还没有拿到任何上游状态码；其余任何状态码都说明响应已交给客户端。
        return result.statusCode() <= 0;
    }

    /** 动态路由先选版本：按权重把粘性键映射到某一个 target；静态路由没有版本，返回 null。 */
    private RouteTarget resolveTarget(RouteConfig route, GatewayRequestContext gatewayContext) {
        List<RouteTarget> targets = route.getTargets();
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        return WeightedTargetRouter.select(route, stickyKey(route, gatewayContext));
    }

    /** 粘性键：配置的请求头优先，缺失时退到客户端 IP。 */
    private String stickyKey(RouteConfig route, GatewayRequestContext gatewayContext) {
        String header = route.getStickyHeader();
        if (header != null && !header.isBlank()) {
            String value = gatewayContext.getRequest().headers().get(header);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return resolveClientIp(gatewayContext);
    }

    // 选出一台节点
    private ChosenUpstream resolveUpstream(
            RouteConfig route, RouteTarget target, GatewayRequestContext gatewayContext, Set<String> exclude) {
        if (loadBalancer == null) {
            // 极端兜底：无 LB 时取第一台。写了静态地址也能走。
            long discoveryStart = System.nanoTime();
            List<ServiceInstance> instances = listInstances(route, target);
            gatewayContext.markPhase(TracePhase.DISCOVERY.phaseName(), System.nanoTime() - discoveryStart);
            if (instances == null || instances.isEmpty()) {
                return null;
            }
            List<ServiceInstance> candidates = applyIsolation(route, target, instances);
            candidates = applyCircuitAndExclude(candidates, exclude);
            if (candidates == null) {
                return exclude.isEmpty() ? ChosenUpstream.allOpen(target) : null;
            }
            if (candidates.isEmpty()) {
                return null;
            }
            ServiceInstance first = candidates.get(0);
            return ChosenUpstream.of(StaticUpstreamCluster.baseUrlOf(first), first, target);
        }

        // 服务发现查询：从注册中心缓存/静态配置拉取候选实例列表
        long discoveryStart = System.nanoTime();
        List<ServiceInstance> instances = listInstances(route, target);
        String clusterKey = clusterKeyOf(route, target);
        gatewayContext.markPhase(TracePhase.DISCOVERY.phaseName(), System.nanoTime() - discoveryStart);
        if (instances == null || instances.isEmpty()) {
            log.warn("无可用上游: discovery={}, clusterKey={}", discoveryType, clusterKey);
            return null;
        }

        List<ServiceInstance> candidates = applyIsolation(route, target, instances);
        candidates = applyCircuitAndExclude(candidates, exclude);
        if (candidates == null) {
            return exclude.isEmpty() ? ChosenUpstream.allOpen(target) : null;
        }
        if (candidates.isEmpty()) {
            return null;
        }

        // 负载均衡选实例
        long lbStart = System.nanoTime();
        LoadBalanceContext lbContext = LoadBalanceContext.of(
                clusterKey,
                candidates,
                gatewayContext,
                resolveClientIp(gatewayContext));
        ServiceInstance chosen = loadBalancer.choose(lbContext);
        gatewayContext.markPhase(TracePhase.LOAD_BALANCE.phaseName(), System.nanoTime() - lbStart);
        if (chosen == null) {
            return null;
        }
        return ChosenUpstream.of(StaticUpstreamCluster.baseUrlOf(chosen), chosen, target);
    }

    /**
     * 读快照/缓存，不走 LB。
     *
     * 动态路由按选中的版本去注册中心取该 group 的实例；某个版本组没有可接流实例时
     * 返回空列表，上层明确 503，绝不改投另一个版本——否则灰度实验的 5xx 会被静默掩盖。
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

    /** Manual and Agent isolation overlays dominate discovery health and circuit recovery. */
    List<ServiceInstance> applyIsolation(RouteConfig route, RouteTarget target, List<ServiceInstance> instances) {
        if (isolationStore != null && !isolationStore.isReadable()) { return List.of(); }
        if (isolationStore == null || route.getResourceUid() == null || route.getResourceUid().isBlank()
                || route.getGeneration() <= 0 || instances == null || instances.isEmpty()) { return instances; }
        String service = target == null ? instances.get(0).getServiceName() : target.serviceName();
        String group = target == null ? instances.get(0).getGroup() : target.group();
        var isolated = isolationStore.active(route.getResourceUid(), route.getGeneration(), route.getId(), service, group);
        if (isolated.isEmpty()) { return instances; }
        List<ServiceInstance> available = new ArrayList<>(instances.size());
        for (ServiceInstance instance : instances) {
            String id = instance.getInstanceId() == null || instance.getInstanceId().isBlank()
                    ? instance.getHost() + ":" + instance.getPort() : instance.getInstanceId();
            String instanceGroup = instance.getGroup() == null ? "" : instance.getGroup();
            RouteInstanceIsolationStore.Key key = new RouteInstanceIsolationStore.Key(route.getResourceUid(),
                    route.getGeneration(), route.getId(), service, instanceGroup, id, instance.getHost(), instance.getPort());
            if (!isolationStore.isolates(key)) { available.add(instance); }
        }
        return available;
    }

    /** LB 计数键：动态路由按版本隔离（service@group），静态路由沿用路由级键。 */
    private String clusterKeyOf(RouteConfig route, RouteTarget target) {
        if (target != null) {
            return target.clusterKey();
        }
        return StaticUpstreamCluster.clusterKey(route);
    }

    /** 版本归因用的分组名；静态路由（target 为空）返回 null。 */
    private static String groupOf(RouteTarget target) {
        return target == null ? null : target.group();
    }

    /** 还有没有另一台能打。只看列表，不走 LB，避免预检查把轮询指针推走。 */
    private boolean hasSibling(RouteConfig route, RouteTarget target, ServiceInstance chosen) {
        if (chosen == null) {
            return false;
        }
        List<ServiceInstance> instances = listInstances(route, target);
        if (instances == null || instances.isEmpty()) {
            return false;
        }
        List<ServiceInstance> candidates = applyCircuitAndExclude(instances, Set.of(hostPortOf(chosen)));
        return candidates != null && !candidates.isEmpty();
    }

    /**
     * 熔断过滤后再去掉已试过的实例。
     * 返回 null 表示全开（仅首次选点时变成 CIRCUIT_OPEN）。
     */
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

    /** 2xx/4xx 算活着；连接失败、超时、5xx、异常算失败。给单测用。 */
    static boolean isUpstreamAlive(HttpProxyClient.ProxyResult result, Throwable err) {
        if (err != null || result == null) {
            return false;
        }
        return !result.connectFail() && !result.timeout() && result.statusCode() < 500;
    }

    private static String hostPortOf(ServiceInstance instance) {
        if (instance == null) {
            return null;
        }
        return instance.getHost() + ":" + instance.getPort();
    }

    private static String resolveClientIp(GatewayRequestContext context) {
        // 未配置可信代理列表前，只信任直连地址；客户端可自行伪造 X-Forwarded-For。
        SocketAddress remote = context.getChannelContext().channel().remoteAddress();
        if (remote instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return remote == null ? null : remote.toString();
    }

    private String joinUrl(String baseUrl, String requestUri, String requestPath, String stripPrefix) {
        String query = extractQuery(requestUri);
        String forwardPath = requestPath;
        String normalizedStripPrefix = RouteConfig.normalizePrefix(stripPrefix);
        if (shouldStripPrefix(normalizedStripPrefix, requestPath)) {
            forwardPath = requestPath.substring(normalizedStripPrefix.length());
            if (forwardPath.isBlank()) {
                forwardPath = "/";
            }
        }
        return trimTrailingSlash(baseUrl) + normalizeForwardPath(forwardPath) + query;
    }

    private boolean shouldStripPrefix(String stripPrefix, String requestPath) {
        if (stripPrefix == null || stripPrefix.isBlank()) {
            return false;
        }
        return requestPath.equals(stripPrefix) || requestPath.startsWith(stripPrefix + "/");
    }

    private String extractQuery(String requestUri) {
        int queryIndex = requestUri.indexOf('?');
        if (queryIndex < 0) {
            return "";
        }
        return requestUri.substring(queryIndex);
    }

    private String trimTrailingSlash(String targetUrl) {
        if (targetUrl.endsWith("/")) {
            return targetUrl.substring(0, targetUrl.length() - 1);
        }
        return targetUrl;
    }

    private String normalizeForwardPath(String forwardPath) {
        if (forwardPath.startsWith("/")) {
            return forwardPath;
        }
        return "/" + forwardPath;
    }

    private record Attempt(HttpProxyClient.ProxyResult result, ServiceInstance instance) {
    }

    /** 选中的上游；{@code target} 为空表示这是一条静态路由（没有版本概念）。 */
    private record ChosenUpstream(String baseUrl, ServiceInstance instance, RouteTarget target,
                                 boolean circuitOpen) {
        static ChosenUpstream of(String baseUrl, ServiceInstance instance, RouteTarget target) {
            return new ChosenUpstream(baseUrl, instance, target, false);
        }

        static ChosenUpstream allOpen(RouteTarget target) {
            return new ChosenUpstream(null, null, target, true);
        }
    }
}
