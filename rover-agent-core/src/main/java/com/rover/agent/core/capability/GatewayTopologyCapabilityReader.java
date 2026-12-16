package com.rover.agent.core.capability;

import com.rover.agent.core.investigation.EvidenceNarration;
import com.rover.agent.core.investigation.EvidenceNarrator;
import com.rover.agent.core.investigation.RouteMatcher;
import com.rover.agent.core.model.Evidence;
import com.rover.agent.core.model.EvidenceType;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.TargetType;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.ConfigReadPort;
import com.rover.agent.core.port.EventReadPort;
import com.rover.agent.core.port.InstanceReadPort;
import com.rover.agent.core.port.RouteReadPort;
import com.rover.agent.core.snapshot.ConfigEntrySnapshot;
import com.rover.agent.core.snapshot.DiscoveryMode;
import com.rover.agent.core.snapshot.InstanceSnapshot;
import com.rover.agent.core.snapshot.RegistryEventSnapshot;
import com.rover.agent.core.snapshot.RouteSnapshot;
import com.rover.agent.core.util.Texts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 控制面与拓扑只读能力执行器：路由表、实例注册表、生效配置与注册中心事件。
 */
final class GatewayTopologyCapabilityReader {

    private static final Logger log = LoggerFactory.getLogger(GatewayTopologyCapabilityReader.class);

    private static final String SOURCE_ROUTES = "Gateway 路由表";
    private static final String SOURCE_OVERVIEW = "Gateway 概览";
    private static final String SOURCE_INSTANCES = "Nameserver 实例注册表";
    private static final String SOURCE_CONFIGS = "Gateway / Nameserver 生效配置";
    private static final String SOURCE_EVENTS = "Nameserver 事件流";

    private final RouteReadPort routes;
    private final InstanceReadPort instances;
    private final ConfigReadPort configs;
    private final EventReadPort events;

    GatewayTopologyCapabilityReader(RouteReadPort routes, InstanceReadPort instances,
                                    ConfigReadPort configs, EventReadPort events) {
        this.routes = routes;
        this.instances = instances;
        this.configs = configs;
        this.events = events;
    }

    CapabilityResult readRoute(AgentCapability capability, CapabilityDescriptor descriptor,
                               String path, String taskId) {
        List<Evidence> evidence = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        RouteSnapshot route = null;
        boolean routeRead = false;
        boolean retryable = false;
        long observedAt = System.currentTimeMillis();
        try {
            if (path.isBlank()) {
                // 无路径 = 列全部路由：「一共有几条路由」必须一次拿全。只给按路径查的话，
                // 模型只能靠猜前缀逐个探测，猜不到的前缀会被漏掉，而它并不自知。
                EvidenceNarration narration = EvidenceNarrator.routes(routes.routes());
                evidence.add(Evidence.of(taskId, EvidenceType.ROUTE, SOURCE_ROUTES, "路由清单",
                        narration.detail(), "/api/routes",
                        CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt));
                limitations.addAll(narration.limitations());
            } else {
                route = RouteMatcher.match(routes.routes(), path);
                EvidenceNarration narration = EvidenceNarrator.route(route);
                evidence.add(Evidence.of(taskId, EvidenceType.ROUTE, SOURCE_ROUTES, "路由匹配",
                        narration.detail(), "/api/routes",
                        CapabilityEvidenceSupport.metadata(narration, observedAt,
                                CapabilityEvidenceSupport.KEY_ROUTE_ID,
                                route == null ? "" : Texts.orEmpty(route.routeId())),
                        observedAt));
                limitations.addAll(narration.limitations());
            }
            routeRead = true;
        } catch (Exception ex) {
            log.warn("Agent 读取路由失败", ex);
            limitations.add(EvidenceNarrator.routeUnavailable());
            retryable = CapabilityResult.transientFailure(ex);
        }

        DiscoveryMode discovery = DiscoveryMode.UNKNOWN;
        try {
            discovery = routes.discoveryMode();
        } catch (Exception ex) {
            log.warn("Agent 读取服务发现模式失败", ex);
            retryable |= CapabilityResult.transientFailure(ex);
        }
        EvidenceNarration discoveryNarration = EvidenceNarrator.discoveryMode(discovery);
        evidence.add(Evidence.of(taskId, EvidenceType.ROUTE, SOURCE_OVERVIEW, "服务发现模式",
                discoveryNarration.detail(), "/api/overview",
                CapabilityEvidenceSupport.metadata(discoveryNarration, observedAt), observedAt));
        limitations.addAll(discoveryNarration.limitations());
        return CapabilityResult.success(capability, descriptor, evidence, limitations)
                .withRoute(route, routeRead, discovery)
                .retryable(retryable);
    }

    CapabilityResult readInstances(AgentCapability capability, CapabilityDescriptor descriptor,
                                   ResourceTarget target, RouteSnapshot route, String taskId) {
        try {
            List<InstanceSnapshot> snapshot = instances.instances();
            // 口径优先级：已读到的路由事实 > 目标本身是服务 > 全部注册实例（全局能力）。
            EvidenceNarration narration = route != null
                    ? EvidenceNarrator.instances(snapshot, route)
                    : EvidenceNarrator.instances(snapshot,
                            target.type() == TargetType.SERVICE ? target.value() : "", "");
            long observedAt = System.currentTimeMillis();
            Evidence evidence = Evidence.of(taskId, EvidenceType.INSTANCE, SOURCE_INSTANCES, "实例健康",
                    narration.detail(), "/api/instances",
                    CapabilityEvidenceSupport.metadata(narration, observedAt,
                            CapabilityEvidenceSupport.KEY_ROUTE_ID,
                            route == null ? "" : Texts.orEmpty(route.routeId())),
                    observedAt);
            return CapabilityResult.success(capability, descriptor, List.of(evidence), narration.limitations())
                    .withInstances(snapshot);
        } catch (Exception ex) {
            log.warn("Agent 读取实例失败", ex);
            return CapabilityResult.failed(capability, descriptor, EvidenceNarrator.instancesUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
    }

    /** 按组件生成配置证据，窗口为 0，样本量为配置项数；读取失败不降级。 */
    CapabilityResult readConfigs(AgentCapability capability, CapabilityDescriptor descriptor, String taskId) {
        List<ConfigEntrySnapshot> snapshot;
        try {
            snapshot = configs.configs();
        } catch (Exception ex) {
            log.warn("Agent 读取配置失败", ex);
            return CapabilityResult.failed(capability, descriptor, EvidenceNarrator.configsUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
        List<ConfigEntrySnapshot> rows = snapshot == null ? List.of() : snapshot;
        long observedAt = System.currentTimeMillis();
        List<Evidence> evidence = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        Map<String, List<ConfigEntrySnapshot>> grouped = new LinkedHashMap<>();
        for (ConfigEntrySnapshot entry : rows) {
            if (entry == null) {
                continue;
            }
            grouped.computeIfAbsent(Texts.orEmpty(entry.component()), key -> new ArrayList<>()).add(entry);
        }
        if (grouped.isEmpty()) {
            limitations.add("当前没有读取到任何配置项，无法确认生效配置。");
        }
        grouped.forEach((component, entries) -> {
            EvidenceNarration narration = EvidenceNarrator.configs(component, entries);
            evidence.add(Evidence.of(taskId, EvidenceType.CONFIG, SOURCE_CONFIGS, "生效配置",
                    narration.detail(), "/api/configs",
                    CapabilityEvidenceSupport.metadata(narration, observedAt,
                            CapabilityEvidenceSupport.KEY_COMPONENT, component),
                    observedAt));
            limitations.addAll(narration.limitations());
        });
        return CapabilityResult.success(capability, descriptor, evidence, limitations).withConfigs(rows);
    }

    /** 读取注册中心事件，仅使用当前窗口内事件判定。 */
    CapabilityResult readEvents(AgentCapability capability, CapabilityDescriptor descriptor,
                                String taskId, TimeRange range) {
        List<RegistryEventSnapshot> snapshot;
        try {
            snapshot = events.events();
        } catch (Exception ex) {
            log.warn("Agent 读取注册事件失败", ex);
            return CapabilityResult.failed(capability, descriptor, EvidenceNarrator.eventsUnavailable())
                    .retryable(CapabilityResult.transientFailure(ex));
        }
        List<RegistryEventSnapshot> rows = snapshot == null ? List.of() : snapshot;
        if (!range.isUnspecified()) {
            rows = rows.stream()
                    .filter(row -> row != null && range.contains(row.timestampMillis()))
                    .toList();
        }
        long observedAt = System.currentTimeMillis();
        EvidenceNarration narration = EvidenceNarrator.events(rows, observedAt, range);
        Evidence evidence = Evidence.of(taskId, EvidenceType.EVENT, SOURCE_EVENTS, "注册中心事件",
                narration.detail(), "/api/events",
                CapabilityEvidenceSupport.metadata(narration, observedAt), observedAt);
        return CapabilityResult.success(capability, descriptor, List.of(evidence), narration.limitations())
                .withEvents(rows);
    }
}
