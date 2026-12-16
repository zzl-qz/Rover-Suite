package com.rover.admin.agent;

import com.rover.admin.security.AgentSecurityService;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AutoExecutionPolicy;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.port.RouteControlTarget;
import com.rover.agent.core.repository.AutoExecutionPolicyRepository;
import com.rover.agent.runtime.action.AgentActionService;
import com.rover.agent.runtime.repository.AgentStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Exact-scope route quarantine authorizations. The caller can select a route, never supply its identity. */
@RestController
@RequestMapping("/api/agent/policies/autonomous")
public class AutoExecutionPolicyController {

    private static final long MAX_LIFETIME = Duration.ofDays(7).toMillis();
    private static final long CUMULATIVE_WINDOW_MILLIS = Duration.ofMinutes(15).toMillis();
    private static final double MAX_TRAFFIC_PERCENT = 10.0;
    private static final int HEALTH_QUERY_LIMIT = 1000;
    private static final Pattern POLICY_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String ROUTE_RESOURCE_KIND = "GATEWAY_ROUTE";
    private static final String PROVENANCE_RULE_EVIDENCE_GATE = "RULE_EVIDENCE_GATE";
    private static final String MODE_PREAUTHORIZED = "PREAUTHORIZED";
    private static final String MODE_REQUIRE_APPROVAL = "REQUIRE_APPROVAL";

    private final AutoExecutionPolicyRepository policies;
    private final RouteControlPort control;
    private final AgentSecurityService security;
    private final AgentStore store;
    private final AgentActionService actions;

    public AutoExecutionPolicyController(
            AutoExecutionPolicyRepository policies,
            RouteControlPort control,
            AgentSecurityService security,
            AgentStore store,
            AgentActionService actions) {
        this.policies = policies;
        this.control = control;
        this.security = security;
        this.store = store;
        this.actions = actions;
    }

    @GetMapping
    public Object list(Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        return policies.list(control.resourceNamespace());
    }

    @GetMapping("/health")
    public Object autonomyHealth(Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        List<AutoExecutionPolicy> enabledPolicies = store.autoExecutionPolicies()
                .list(control.resourceNamespace()).stream()
                .filter(AutoExecutionPolicy::enabled)
                .toList();
        long now = System.currentTimeMillis();
        boolean foundationHealthy = !security.writesStopped()
                && store.persistent()
                && store.durable().healthy()
                && pendingBusinessEffectActionsHealthy();
        boolean healthy = foundationHealthy
                && !enabledPolicies.isEmpty()
                && enabledPolicies.stream().allMatch(policy -> policy.expiresAtMillis() > now);
        String message;
        if (healthy) {
            message = "已认证范围的预授权可用";
        } else if (foundationHealthy && enabledPolicies.isEmpty()) {
            message = "尚未启用自动处置策略，所有计划将按人工审批执行";
        } else {
            message = "自动处置已降级：后续计划须人工审批，直至认证与效果数据恢复健康";
        }
        return Map.of(
                "healthy", healthy,
                "mode", healthy ? MODE_PREAUTHORIZED : MODE_REQUIRE_APPROVAL,
                "message", message);
    }

    @GetMapping("/candidates")
    public Object candidates(Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        return control.state().routes().stream()
                .filter(route -> route.resourceRef() != null)
                .map(route -> new Candidate(
                        route.routeId(), route.businessPrefix(), route.resourceRef(), route.targets()))
                .toList();
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody CreateRequest body, Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        var permit = security.acquirePolicyPermit(actor.getName());
        if (permit == null) {
            return error(HttpStatus.CONFLICT, "系统停写中，不能创建预授权");
        }
        try (permit) {
            return createUnderPermit(body, actor);
        }
    }

    @PostMapping("/{policyId}/revoke")
    public ResponseEntity<?> revoke(
            @PathVariable String policyId,
            @RequestBody(required = false) RevokeRequest body,
            Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        if (body == null || body.expectedVersion() < 1) {
            return error(HttpStatus.BAD_REQUEST, "expectedVersion 必须是当前策略版本");
        }
        AutoExecutionPolicy current = policies.find(policyId, control.resourceNamespace()).orElse(null);
        if (current == null) {
            return ResponseEntity.notFound().build();
        }
        if (current.version() != body.expectedVersion()) {
            return error(HttpStatus.CONFLICT, "策略版本已变化，请刷新后重试");
        }
        if (!current.enabled()) {
            return ResponseEntity.ok(current);
        }
        try {
            AutoExecutionPolicy revised = current.revise(
                    false,
                    current.maxBeforeTrafficPercent(),
                    current.maxTrafficShiftPercent(),
                    current.expiresAtMillis(),
                    actor.getName(),
                    System.currentTimeMillis());
            return ResponseEntity.ok(policies.save(revised, body.expectedVersion()));
        } catch (IllegalStateException ex) {
            return error(HttpStatus.CONFLICT, "策略版本已变化，请刷新后重试");
        }
    }

    @PostMapping("/{policyId}/enable")
    public ResponseEntity<?> enable(
            @PathVariable String policyId,
            @RequestBody(required = false) RevokeRequest body,
            Authentication actor) {
        security.require(actor.getName(), Permission.POLICY_ADMIN);
        var permit = security.acquirePolicyPermit(actor.getName());
        if (permit == null) {
            return error(HttpStatus.CONFLICT, "系统停写中，不能启用预授权");
        }
        try (permit) {
            if (body == null || body.expectedVersion() < 1) {
                return error(HttpStatus.BAD_REQUEST, "expectedVersion 必须是当前策略版本");
            }
            AutoExecutionPolicy current = policies.find(policyId, control.resourceNamespace()).orElse(null);
            if (current == null) {
                return ResponseEntity.notFound().build();
            }
            if (current.version() != body.expectedVersion()) {
                return error(HttpStatus.CONFLICT, "策略版本已变化，请刷新后重试");
            }
            if (current.expiresAtMillis() <= System.currentTimeMillis()) {
                return error(HttpStatus.CONFLICT, "策略已过期，不能重新启用；请重新创建");
            }
            if (current.enabled()) {
                return ResponseEntity.ok(current);
            }
            try {
                AutoExecutionPolicy revised = current.revise(
                        true,
                        current.maxBeforeTrafficPercent(),
                        current.maxTrafficShiftPercent(),
                        current.expiresAtMillis(),
                        actor.getName(),
                        System.currentTimeMillis());
                return ResponseEntity.ok(policies.save(revised, body.expectedVersion()));
            } catch (IllegalStateException ex) {
                return error(HttpStatus.CONFLICT, "策略版本已变化，请刷新后重试");
            }
        }
    }

    public record CreateRequest(
            String policyId,
            String route,
            String serviceName,
            String group,
            double maxBeforeTrafficPercent,
            double maxTrafficShiftPercent,
            double maxCumulativeTrafficShiftPercent,
            long expiresAtMillis) { }

    public record RevokeRequest(long expectedVersion) { }

    public record Candidate(
            String routeId,
            String businessPrefix,
            ResourceRef resource,
            List<RouteControlTarget> targets) { }

    private ResponseEntity<?> createUnderPermit(CreateRequest body, Authentication actor) {
        long now = System.currentTimeMillis();
        if (!store.persistent() || !store.durable().healthy()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "预授权要求健康的持久存储");
        }
        if (!isValidCreateRequest(body, now)) {
            return error(HttpStatus.BAD_REQUEST, "范围、目标、流量上限或有效期不符合预授权边界（最多 7 天、单次影响最多 10%）");
        }
        var route = control.state().routes().stream()
                .filter(candidate -> body.route().equals(candidate.routeId())
                        || body.route().equals(candidate.businessPrefix()))
                .findFirst()
                .orElse(null);
        if (route == null) {
            return error(HttpStatus.CONFLICT, "当前 Gateway 找不到指定路由");
        }
        ResourceRef resource = route.resourceRef();
        if (resource == null
                || !Objects.equals(control.resourceScope(), resource.scope())
                || !Objects.equals(control.controlTargetId(), resource.controlTargetId())
                || !ROUTE_RESOURCE_KIND.equals(resource.kind())) {
            return error(HttpStatus.CONFLICT, "Gateway 未返回当前管理范围内的可信路由身份");
        }
        var target = route.targets().stream()
                .filter(item -> body.serviceName().equals(item.serviceName())
                        && body.group().equals(item.group()))
                .findFirst()
                .orElse(null);
        boolean hasOtherPositiveTarget = route.targets().stream()
                .filter(item -> !item.serviceName().equals(body.serviceName())
                        || !item.group().equals(body.group()))
                .anyMatch(item -> item.weight() > 0);
        if (target == null || target.weight() <= 0 || !hasOtherPositiveTarget) {
            return error(HttpStatus.CONFLICT, "目标必须当前承接流量，且路由必须有其他正权重承接版本");
        }
        if (policies.find(body.policyId()).isPresent()) {
            return error(HttpStatus.CONFLICT, "策略 ID 已使用；撤销策略也保留原版本，请使用新 ID 创建");
        }
        try {
            AutoExecutionPolicy policy = AutoExecutionPolicy.create(
                    body.policyId(),
                    control.resourceNamespace(),
                    resource,
                    body.serviceName(),
                    body.group(),
                    body.maxBeforeTrafficPercent(),
                    body.maxTrafficShiftPercent(),
                    body.maxCumulativeTrafficShiftPercent(),
                    CUMULATIVE_WINDOW_MILLIS,
                    body.expiresAtMillis(),
                    actor.getName(),
                    now);
            return ResponseEntity.status(HttpStatus.CREATED).body(policies.save(policy, 0));
        } catch (IllegalStateException ex) {
            return error(HttpStatus.CONFLICT, "策略已被并发修改或无法持久保存");
        }
    }

    private boolean pendingBusinessEffectActionsHealthy() {
        Set<ActionStatus> statuses = Set.of(
                ActionStatus.PENDING_APPROVAL,
                ActionStatus.PRECONDITION_FAILED);
        return store.actions().byStatus(statuses, HEALTH_QUERY_LIMIT).stream()
                .filter(action -> action.plan() != null
                        && PROVENANCE_RULE_EVIDENCE_GATE.equals(action.plan().provenance().source())
                        && action.plan().verificationSpec().mode()
                                == RemediationPlan.VerificationMode.BUSINESS_EFFECT)
                .filter(action -> store.sessions().find(action.sessionId())
                        .map(session -> Objects.equals(control.resourceScope(), session.scope())
                                && Objects.equals(control.resourceNamespace(), session.targetNamespace()))
                        .orElse(false))
                .allMatch(actions::autonomyHealthAllows);
    }

    private static boolean isValidCreateRequest(CreateRequest body, long now) {
        if (body == null
                || body.policyId() == null
                || !POLICY_ID_PATTERN.matcher(body.policyId()).matches()
                || body.route() == null || body.route().isBlank()
                || body.serviceName() == null || body.serviceName().isBlank()
                || body.group() == null || body.group().isBlank()) {
            return false;
        }
        boolean validBefore = Double.isFinite(body.maxBeforeTrafficPercent())
                && body.maxBeforeTrafficPercent() > 0
                && body.maxBeforeTrafficPercent() <= MAX_TRAFFIC_PERCENT;
        boolean validShift = Double.isFinite(body.maxTrafficShiftPercent())
                && body.maxTrafficShiftPercent() > 0
                && body.maxTrafficShiftPercent() <= MAX_TRAFFIC_PERCENT;
        boolean validCumulative = Double.isFinite(body.maxCumulativeTrafficShiftPercent())
                && body.maxCumulativeTrafficShiftPercent() >= body.maxTrafficShiftPercent()
                && body.maxCumulativeTrafficShiftPercent() <= MAX_TRAFFIC_PERCENT;
        boolean validExpiry = body.expiresAtMillis() > now && body.expiresAtMillis() - now <= MAX_LIFETIME;
        return validBefore && validShift && validCumulative && validExpiry;
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("code", status.name(), "message", message));
    }
}
