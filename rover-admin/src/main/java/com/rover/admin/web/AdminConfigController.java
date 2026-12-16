package com.rover.admin.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.rover.admin.security.AgentSecurityService;
import com.rover.admin.service.AdminConfigService;
import com.rover.admin.service.ConfigUpdateResult;
import com.rover.agent.core.port.AgentAccess;
import com.rover.common.constants.ManageApiPaths;
import com.rover.common.util.Checks;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Author: Daylight
 * Created: 2026-08-12 17:10:00
 * Description: Admin 控制台 JSON API：仪表盘聚合、路由管理、实例查看、配置热更新。
 * 页面为静态 SPA（src/main/resources/static），通过同源 /api/* 调用本控制器。
 */
@RestController
@RequestMapping(AdminApiPaths.PREFIX)
@Slf4j
public class AdminConfigController {

    private final AdminConfigService configService;
    private final AgentSecurityService security;

    public AdminConfigController(AdminConfigService configService, AgentSecurityService security) {
        this.configService = configService;
        this.security = security;
    }

    /** 仪表盘聚合：组件状态 + 发现模式 + 自洽校验（不含全量 metrics，减轻 15 秒轮询）。 */
    @GetMapping(AdminApiPaths.OVERVIEW)
    public Map<String, Object> overview() {
        CompletableFuture<Map<String, Object>> status =
                CompletableFuture.supplyAsync(configService::loadStatus);
        CompletableFuture<String> discoveryType =
                CompletableFuture.supplyAsync(configService::discoveryType);
        CompletableFuture<JsonNode> selfcheck =
                CompletableFuture.supplyAsync(() -> safeMetrics(configService::loadSelfcheck));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status.join());
        result.put("discoveryType", discoveryType.join());
        result.put("selfcheck", selfcheck.join());
        return result;
    }

    /** 轻量实时数据：瞬时 QPS / 在途 / JVM / 近窗曲线，给 1 秒轮询。 */
    @GetMapping(AdminApiPaths.LIVE)
    public Map<String, Object> live(
            @RequestParam(name = ManageApiPaths.PARAM_RANGE, required = false) String range) {
        return configService.loadLive(ManageApiPaths.clampLiveRange(range));
    }

    /** 完整 Gateway 快照：使用网关配置的窗口，供低频人工诊断。 */
    @GetMapping(AdminApiPaths.METRICS)
    public JsonNode metrics() {
        return safeMetrics(configService::loadMetrics);
    }

    /** 路由下的实例与版本观测；空 rows 表示没有窗口样本，不是读取失败。 */
    @GetMapping(AdminApiPaths.METRICS_ROUTES)
    public JsonNode routeMetrics(
            @RequestParam(name = ManageApiPaths.PARAM_ROUTE_ID, required = false) String routeId,
            @RequestParam(name = ManageApiPaths.PARAM_RANGE, required = false) String range) {
        Checks.isTrue(
                routeId != null && !routeId.isBlank(),
                () -> new IllegalArgumentException("routeId 不能为空"));
        return safeMetrics(() -> configService.loadRouteUpstreams(
                routeId, ManageApiPaths.clampLiveRange(range)));
    }

    /** 路由表 + 当前版本号；前端提交时必须回传 revision。 */
    @GetMapping(AdminApiPaths.ROUTES)
    public Map<String, Object> routes() {
        return configService.routesState();
    }

    /** 新增/更新一条路由（body 需带读到时的 revision），返回更新后的完整路由表。 */
    @PostMapping(AdminApiPaths.ROUTES)
    public Map<String, Object> saveRoute(@RequestBody Map<String, Object> route) {
        return configService.saveRoute(route);
    }

    /** 预览 routes 候选表的校验结果与差异，不提交变更；请求仍校验 CSRF。 */
    @PostMapping(AdminApiPaths.ROUTES_PREVIEW)
    public Map<String, Object> previewRoutes(@RequestBody Map<String, Object> body) {
        Object routes = body.get("routes");
        if (!(routes instanceof List<?> list)) {
            throw new IllegalArgumentException("请求体需要 routes 数组");
        }
        List<Map<String, Object>> rows = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("routes 元素必须是路由对象");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            map.forEach((key, value) -> row.put(String.valueOf(key), value));
            rows.add(row);
        }
        return configService.previewRoutes(rows);
    }

    /** 按 businessPrefix 删除路由，需要带读到时的 revision。 */
    @DeleteMapping(AdminApiPaths.ROUTES)
    public Map<String, Object> deleteRoute(
            @RequestParam(ManageApiPaths.PARAM_BUSINESS_PREFIX) String businessPrefix,
            @RequestParam(ManageApiPaths.PARAM_REVISION) int revision) {
        return configService.deleteRoute(businessPrefix, revision);
    }

    /** 按 operationId 查询写操作结果，用于确认超时请求是否生效。 */
    @GetMapping(AdminApiPaths.ROUTE_OPERATION)
    public Map<String, Object> routeOperation(@PathVariable String operationId) {
        return configService.routeOperation(operationId);
    }

    /** 调整单个版本目标的权重，入参包含 routeId、serviceName、group、weight 和 revision。 */
    @PostMapping(AdminApiPaths.ROUTES_TARGET_WEIGHT)
    public Map<String, Object> adjustTargetWeight(@RequestBody Map<String, Object> body) {
        return configService.adjustTargetWeight(body);
    }

    /** 列出 Gateway 持久实例隔离状态（到期项目显示为待核验，不自动恢复流量）。 */
    @GetMapping(AdminApiPaths.ROUTE_INSTANCE_ISOLATIONS)
    public Map<String, Object> routeInstanceIsolations() {
        return configService.routeInstanceIsolations();
    }

    /** 隔离或核验后恢复单个路由实例。 */
    @PostMapping(AdminApiPaths.ROUTE_INSTANCE_ISOLATIONS)
    public Map<String, Object> changeRouteInstanceIsolation(
            @RequestBody Map<String, Object> body,
            Authentication actor) {
        return changeRouteInstanceIsolation(body, actor, false);
    }

    @GetMapping(AdminApiPaths.AGENT_ROUTE_INSTANCE_ISOLATIONS)
    public Map<String, Object> agentRouteInstanceIsolations() {
        return configService.routeInstanceIsolations();
    }

    @PostMapping(AdminApiPaths.AGENT_ROUTE_INSTANCE_ISOLATIONS)
    public Map<String, Object> agentChangeRouteInstanceIsolation(
            @RequestBody Map<String, Object> body,
            Authentication actor) {
        return changeRouteInstanceIsolation(body, actor, true);
    }

    private Map<String, Object> changeRouteInstanceIsolation(
            Map<String, Object> body,
            Authentication actor,
            boolean automated) {
        security.requireInstanceIsolationManager(actor.getName());
        var permit = Checks.isNotNull(
                security.acquireWritePermit(actor.getName(), automated),
                () -> new AgentAccess.Denied("生产写入已暂停或持久存储不可用"));
        try (permit) {
            body.put("requestedBy", actor.getName());
            if (automated) {
                body.put("source", "AGENT");
            }
            return configService.changeRouteInstanceIsolation(body);
        }
    }

    /** 按 toRevision 和当前 revision 回滚，生成新版本并返回可回查的 operationId。 */
    @PostMapping(AdminApiPaths.ROUTES_ROLLBACK)
    public Map<String, Object> rollbackRoutes(@RequestBody Map<String, Object> body) {
        return configService.rollbackRoutes(body);
    }

    /** 注册实例列表（Nameserver 管理口）。 */
    @GetMapping(AdminApiPaths.INSTANCES)
    public List<Map<String, Object>> instances() {
        return configService.listInstances();
    }

    /** Nameserver 指标快照（注册概况 + 生命周期计数 + TCP 连接 + JVM）。 */
    @GetMapping(AdminApiPaths.NAMESERVER_METRICS)
    public JsonNode nameserverMetrics() {
        return safeMetrics(configService::loadNameserverMetrics);
    }

    /** Nameserver 最近事件列表。 */
    @GetMapping(AdminApiPaths.EVENTS)
    public List<Map<String, Object>> events() {
        return configService.loadEvents();
    }

    /** 按时间范围查询历史记录，可按 target/type 过滤；limit 默认 200，上限 5000。 */
    @GetMapping(AdminApiPaths.LOGS)
    public List<Map<String, Object>> logs(
            @RequestParam(required = false) String target,
            @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to,
            @RequestParam(required = false) List<String> type,
            @RequestParam(defaultValue = "200") int limit) {
        return configService.queryLogs(target, from, to, type, limit);
    }

    /** Gateway 请求链路时间线，支持 traceId/path/slow 过滤。 */
    @GetMapping(AdminApiPaths.TRACES)
    public JsonNode traces(
            @RequestParam(required = false) String traceId,
            @RequestParam(required = false) String path,
            @RequestParam(required = false) String slow) {
        return safeMetrics(() -> configService.loadTraces(Map.of(
                "traceId", nullToEmpty(traceId),
                "path", nullToEmpty(path),
                "slow", nullToEmpty(slow))));
    }

    /** 配置列表（gateway + nameserver 聚合）。 */
    @GetMapping(AdminApiPaths.CONFIGS)
    public List<Map<String, Object>> configs() {
        return configService.listConfigs();
    }

    /** 更新配置：body 形如 {"component":"gateway","key":"...","value":"..."}。 */
    @PostMapping(AdminApiPaths.CONFIGS)
    public Map<String, Object> updateConfig(@RequestBody Map<String, String> body) {
        String component = body.getOrDefault("component", "");
        String key = body.getOrDefault("key", "");
        String value = body.getOrDefault("value", "");
        ConfigUpdateResult result = configService.updateConfig(component, key, value);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("component", component);
        resp.put("key", key);
        resp.put("message", result.getMessage());
        if (result.getPayload() != null) {
            resp.put("payload", result.getPayload());
        }
        return resp;
    }

    /** 包装指标读取：网关旧版本可能没有 metrics 端点，返回结构化错误而非抛异常。 */
    private JsonNode safeMetrics(Supplier<JsonNode> supplier) {
        try {
            return supplier.get();
        } catch (Exception ex) {
            log.warn("Admin 指标聚合读取失败", ex);
            return JsonNodeFactory.instance.objectNode().put("error", "读取失败");
        }
    }

    /** null 安全转空串。 */
    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
