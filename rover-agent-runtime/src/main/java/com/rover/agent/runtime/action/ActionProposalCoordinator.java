package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.ActionType;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.WeightRequestUnit;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteChangePreview;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.port.RouteControlRoute;
import com.rover.agent.core.port.RouteControlState;
import com.rover.agent.core.port.RouteControlTarget;
import com.rover.agent.core.repository.ActionCommandRepository;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.util.Texts;
import com.rover.agent.runtime.verification.BusinessEffectPolicy;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 变更提议与计划修订协调器：校验参数、换算权重/占比、检查幂等与资源身份、生成不可变处置计划并登记。
 */
final class ActionProposalCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ActionProposalCoordinator.class);

    /** 待批方案的默认新鲜度窗口；过期后须重新读取资源生成版本。 */
    private static final long PLAN_LIFETIME_MILLIS = 10 * 60_000L;
    private static final String EVIDENCE_GATE_SOURCE = "RULE_EVIDENCE_GATE";

    private final Object proposalLock;
    private final AgentActionRepository actions;
    private final AgentSessionRepository sessions;
    private final RouteControlPort control;
    private final AgentAccess access;
    private final RiskBasedApprovalPolicy approvalPolicy;
    private final ActionCommandRepository commands;
    private final boolean asynchronousExecution;
    private final BusinessEffectPolicy businessEffectPolicy;
    private final ActionAccessSupport support;

    ActionProposalCoordinator(Object proposalLock, AgentActionRepository actions,
                              AgentSessionRepository sessions, RouteControlPort control,
                              AgentAccess access, RiskBasedApprovalPolicy approvalPolicy,
                              ActionCommandRepository commands, boolean asynchronousExecution,
                              BusinessEffectPolicy businessEffectPolicy, ActionAccessSupport support) {
        this.proposalLock = proposalLock;
        this.actions = actions;
        this.sessions = sessions;
        this.control = control;
        this.access = access;
        this.approvalPolicy = approvalPolicy;
        this.commands = commands;
        this.asynchronousExecution = asynchronousExecution;
        this.businessEffectPolicy = businessEffectPolicy;
        this.support = support;
    }

    ActionProposal propose(String sessionId, String taskId, String incidentId, String route, String group,
                           Integer requestedValue, WeightRequestUnit unit) {
        synchronized (proposalLock) {
            return propose(sessionId, taskId, incidentId, route, group, requestedValue, unit,
                    null, List.of(), false, false, null);
        }
    }

    ActionProposal proposeEvidenceGatedQuarantine(String sessionId, String taskId, String incidentId,
                                                  String route, String group, List<String> evidenceRefs) {
        synchronized (proposalLock) {
            if (evidenceRefs == null
                    || evidenceRefs.isEmpty()
                    || evidenceRefs.size() > 100
                    || evidenceRefs.stream().anyMatch(ref -> ref == null || ref.isBlank() || ref.length() > 128)) {
                return ActionProposal.rejected("自动候选缺少有效的调查证据引用");
            }
            var provenance = new RemediationPlan.Provenance(
                    null, null, null, "route-weight-evidence-gate-v1", EVIDENCE_GATE_SOURCE);
            ActionProposal duplicate = existingAutomaticProposal(sessionId, incidentId, route, group);
            if (duplicate != null) {
                return duplicate;
            }
            return propose(sessionId, taskId, incidentId, route, group, 0, WeightRequestUnit.RAW_WEIGHT,
                    null, List.copyOf(evidenceRefs), true, true, provenance);
        }
    }

    Optional<List<RemediationPlan>> planVersions(String planId, String userId) {
        return support.find(planId, userId)
                .filter(action -> action.plan() != null && planId.equals(action.plan().planId()))
                .map(action -> actions.planVersions(planId));
    }

    Optional<RemediationPlan> plan(String planId, int version, String userId) {
        return planVersions(planId, userId)
                .flatMap(plans -> plans.stream().filter(plan -> plan.planVersion() == version).findFirst());
    }

    /** 修订只接受用户意图；资源、换算、风险、有效期和摘要均重新由服务端确定。 */
    AgentAction revisePlan(String planId, int expectedVersion, String expectedPlanHash,
                           Integer requestedValue, WeightRequestUnit unit, String userId) {
        access.require(userId, Permission.PROPOSE);
        int maxValue = unit == WeightRequestUnit.RAW_WEIGHT ? AgentAction.MAX_WEIGHT : 100;
        if (expectedVersion < 1
                || expectedPlanHash == null
                || !expectedPlanHash.matches("[0-9a-f]{64}")
                || requestedValue == null
                || unit == null
                || requestedValue < 0
                || requestedValue > maxValue) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST,
                    "需要合法的版本、摘要、数值和明确单位");
        }
        List<RemediationPlan> history = planVersions(planId, userId).orElseThrow(() ->
                new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "找不到处置计划"));
        RemediationPlan latest = history.get(history.size() - 1);
        if (latest.planVersion() != expectedVersion || !latest.planHash().equals(expectedPlanHash)) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "计划已改变，请刷新后再修改");
        }
        AgentAction previous = actions.bySession(latest.sessionId()).stream()
                .filter(action -> action.plan() != null && latest.equals(action.plan()))
                .findFirst()
                .orElseThrow(() -> new ActionRequestException(ActionRequestException.Code.CONFLICT,
                        "计划对应的动作记录不存在"));
        if (!previous.status().awaitingApproval()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "只允许修订尚未批准的最新计划");
        }
        if (previous.requestedValue() == requestedValue
                && previous.requestedUnit() == unit
                && latest.expiresAtMillis() > System.currentTimeMillis()) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST,
                    "参数没有变化，无需创建新版本");
        }
        ActionProposal result;
        synchronized (proposalLock) {
            result = propose(previous.sessionId(), previous.taskId(), previous.incidentId(),
                    previous.routeId(), previous.group(), requestedValue, unit, latest,
                    latest.evidenceRefs(), false, false, latest.provenance());
        }
        if (!result.created()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, result.reason());
        }
        return result.action();
    }

    /** A new investigation task from the same still-open incident must not make another automatic approval card. */
    private ActionProposal existingAutomaticProposal(String sessionId, String incidentId,
                                                     String route, String group) {
        if (sessionId == null || sessionId.isBlank() || route == null || group == null) {
            return null;
        }
        return actions.bySession(sessionId).stream()
                .filter(action -> Objects.equals(incidentId, action.incidentId())
                        && action.plan() != null
                        && EVIDENCE_GATE_SOURCE.equals(action.plan().provenance().source())
                        && route.equals(action.businessPrefix())
                        && group.equals(action.group())
                        && action.status() != ActionStatus.SUPERSEDED)
                .findFirst()
                .map(ActionProposal::created)
                .orElse(null);
    }

    private ActionProposal propose(String sessionId, String taskId, String incidentId, String route, String group,
                                   Integer requestedValue, WeightRequestUnit unit, RemediationPlan previousPlan,
                                   List<String> evidenceRefs, boolean requireAlternativeTarget,
                                   boolean requirePlanResourceIdentity,
                                   RemediationPlan.Provenance provenance) {
        String wantedRoute = Texts.orEmpty(route);
        String wantedGroup = Texts.orEmpty(group);
        ActionProposal inputError = validateInputs(wantedRoute, wantedGroup, requestedValue, unit);
        if (inputError != null) {
            return inputError;
        }
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            return ActionProposal.rejected("找不到这个会话，无法登记变更");
        }
        if (!support.inScope(session)) {
            return ActionProposal.rejected("会话的组织/团队/环境或管理目标已改变，请在当前资产范围新建会话");
        }
        access.require(session.userId(), Permission.PROPOSE);

        RouteControlState state;
        try {
            state = control.state();
        } catch (RuntimeException ex) {
            return ActionProposal.rejected(
                    "读取 Gateway 路由失败，暂时不能生成变更计划：" + ActionAccessSupport.failureText(ex));
        }
        RouteControlRoute matched = RouteLocator.route(state, wantedRoute, null);
        if (matched == null) {
            return ActionProposal.rejected("Gateway 上没有匹配「" + wantedRoute + "」的路由，"
                    + "请先确认请求路径或路由前缀");
        }
        if (matched.targets().isEmpty()) {
            return ActionProposal.rejected(matched.staticUpstream()
                    ? "路由 " + matched.display() + " 是静态上游地址，没有版本权重可以调整"
                    : "路由 " + matched.display() + " 没有配置版本目标，无法调整权重");
        }
        RouteControlTarget target = RouteLocator.target(matched, "", wantedGroup);
        if (target == null) {
            return ActionProposal.rejected("路由 " + matched.display() + " 上没有「" + wantedGroup
                    + "」这个版本（现有：" + RouteLocator.describeTargets(matched) + "）");
        }
        int totalWeight = matched.targets().stream().mapToInt(RouteControlTarget::weight).sum();
        WeightResolution resolved = resolve(target.weight(), totalWeight, requestedValue, unit);
        if (!resolved.passed()) {
            // 占比无法只靠改这一个目标达成时，同样是「问清楚」，而不是挑一个近似值写下去。
            return ActionProposal.clarificationRequired(resolved.message());
        }
        int desiredWeight = resolved.weight();
        ActionProposal guardFailure = validateTargetGuards(
                session, matched, target, desiredWeight, previousPlan,
                requireAlternativeTarget, requirePlanResourceIdentity);
        if (guardFailure != null) {
            return guardFailure;
        }

        ActionProposal duplicate = findExistingTaskProposal(
                sessionId, taskId, previousPlan, matched, target,
                requestedValue, unit, desiredWeight, state.revision(), evidenceRefs);
        if (duplicate != null) {
            return duplicate;
        }
        return persistProposal(session, sessionId, incidentId, taskId, wantedRoute, matched, target,
                totalWeight, desiredWeight, requestedValue, unit, state.revision(),
                previousPlan, evidenceRefs, provenance);
    }

    private ActionProposal validateInputs(String wantedRoute, String wantedGroup,
                                          Integer requestedValue, WeightRequestUnit unit) {
        if (wantedRoute.isBlank()) {
            return ActionProposal.rejected("需要给出要调整的路由：请求路径或路由前缀，例如 /api/order");
        }
        if (wantedGroup.isBlank()) {
            return ActionProposal.rejected("需要给出要调整的版本分组，例如 v2；不确定有哪些版本时，先查一次这条路由");
        }
        if (unit == null) {
            return ActionProposal.clarificationRequired("「" + (requestedValue == null ? "这个数值" : requestedValue)
                    + "」没有说明单位，不能替用户猜：权重值（路由表里的相对值，0~" + AgentAction.MAX_WEIGHT
                    + "）和流量占比（0~100%）是两种量纲，在当前权重分布下算出来的写入值可能相差两个数量级。"
                    + "请先向用户确认是要把【权重】调到这个值，还是把【流量占比】调到这个百分比，确认后再创建变更计划。");
        }
        if (requestedValue == null) {
            return ActionProposal.rejected("需要给出目标数值");
        }
        if (unit == WeightRequestUnit.RAW_WEIGHT
                && (requestedValue < 0 || requestedValue > AgentAction.MAX_WEIGHT)) {
            return ActionProposal.rejected("权重值必须是 0~" + AgentAction.MAX_WEIGHT
                    + " 之间的整数（0 表示这个版本不再接流量）");
        }
        if (unit == WeightRequestUnit.TRAFFIC_PERCENT && (requestedValue < 0 || requestedValue > 100)) {
            return ActionProposal.rejected("流量占比必须是 0~100 之间的整数");
        }
        return null;
    }

    private ActionProposal validateTargetGuards(Session session, RouteControlRoute matched,
                                                RouteControlTarget target, int desiredWeight,
                                                RemediationPlan previousPlan,
                                                boolean requireAlternativeTarget,
                                                boolean requirePlanResourceIdentity) {
        if (requireAlternativeTarget && desiredWeight == 0) {
            boolean hasAlternative = matched.targets().stream()
                    .filter(candidate -> !candidate.serviceName().equals(target.serviceName())
                            || !candidate.group().equals(target.group()))
                    .anyMatch(candidate -> candidate.weight() > 0);
            if (!hasAlternative) {
                return ActionProposal.rejected("该版本之外没有正权重目标；归零会使路由失去承接流量的版本");
            }
        }
        if ((control.requiresResourceIdentity() || requirePlanResourceIdentity) && matched.resourceRef() == null) {
            return ActionProposal.rejected("Gateway 未返回可信资源 UID，不能生成可执行变更；请先升级并核对资产身份");
        }
        if (matched.resourceRef() != null && !matchesManagedIdentity(session, matched)) {
            return ActionProposal.rejected("路由资源身份与当前管理范围不一致，不能生成处置计划");
        }
        if (previousPlan != null && !previousPlan.steps().get(0).resourceRef().equals(matched.resourceRef())) {
            return ActionProposal.rejected("资源身份已改变，请重新调查并创建独立计划");
        }
        if (target.weight() == desiredWeight) {
            return ActionProposal.rejected("「" + target.label() + "」当前权重已经是 " + desiredWeight
                    + "，不需要变更");
        }
        return null;
    }

    private boolean matchesManagedIdentity(Session session, RouteControlRoute matched) {
        var ref = matched.resourceRef();
        if (session.scope() != null && !session.scope().equals(ref.scope())) {
            return false;
        }
        if (control.resourceScope() != null && !control.resourceScope().equals(ref.scope())) {
            return false;
        }
        if (!control.controlTargetId().isBlank() && !control.controlTargetId().equals(ref.controlTargetId())) {
            return false;
        }
        return "GATEWAY_ROUTE".equals(ref.kind()) && matched.routeId().equals(ref.resourceId());
    }

    /** 同一只读 Job 重启续跑时可再次到达 propose；返回已登记的相同意图，不复制审批卡。 */
    private ActionProposal findExistingTaskProposal(String sessionId, String taskId,
                                                    RemediationPlan previousPlan, RouteControlRoute matched,
                                                    RouteControlTarget target, int requestedValue,
                                                    WeightRequestUnit unit, int desiredWeight, int revision,
                                                    List<String> evidenceRefs) {
        if (taskId == null || previousPlan != null) {
            return null;
        }
        AgentAction existing = actions.bySession(sessionId).stream()
                .filter(candidate -> taskId.equals(candidate.taskId())
                        && candidate.status() != ActionStatus.SUPERSEDED
                        && (candidate.plan() == null
                                || candidate.plan().expiresAtMillis() > System.currentTimeMillis())
                        && Objects.equals(candidate.resourceRef(), matched.resourceRef())
                        && candidate.routeId().equals(matched.routeId())
                        && candidate.group().equals(target.group())
                        && candidate.serviceName().equals(target.serviceName())
                        && candidate.requestedValue() == requestedValue
                        && candidate.requestedUnit() == unit
                        && candidate.desiredWeight() == desiredWeight
                        && candidate.expectedRevision() == revision)
                .findFirst()
                .orElse(null);
        if (existing == null) {
            return null;
        }
        if (evidenceRefs.isEmpty()
                || (existing.plan() != null && existing.plan().evidenceRefs().containsAll(evidenceRefs))) {
            return ActionProposal.created(existing);
        }
        return ActionProposal.rejected("同一任务已有相同变更，但计划没有绑定本次证据；未重复创建审批卡");
    }

    private ActionProposal persistProposal(Session session, String sessionId, String incidentId, String taskId,
                                           String wantedRoute, RouteControlRoute matched, RouteControlTarget target,
                                           int totalWeight, int desiredWeight, int requestedValue,
                                           WeightRequestUnit unit, int revision, RemediationPlan previousPlan,
                                           List<String> evidenceRefs, RemediationPlan.Provenance provenance) {
        long now = System.currentTimeMillis();
        double beforePercent = percentOf(target.weight(), totalWeight);
        double desiredPercent = percentOf(desiredWeight, totalWeight - target.weight() + desiredWeight);
        AgentAction action = new AgentAction(UUID.randomUUID().toString(), sessionId, incidentId, taskId,
                ActionType.ADJUST_ROUTE_TARGET_WEIGHT, ActionStatus.PENDING_APPROVAL,
                matched.routeId(), matched.businessPrefix(), target.serviceName(), target.group(),
                target.weight(), desiredWeight,
                requestedValue, unit,
                beforePercent, desiredPercent,
                revision,
                null, null, null,
                session.userId(), null, 0L,
                previewOf(matched, target, desiredWeight), impactOf(target, desiredWeight), null,
                now, now).withResourceRef(matched.resourceRef());
        try {
            if (action.resourceRef() != null) {
                action = attachPlan(action, session, now, previousPlan, evidenceRefs, provenance);
            }
            action = actions.save(action);
            if (action.plan() != null
                    && action.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED
                    && asynchronousExecution
                    && access.automatedWriteAllowed()) {
                action = enqueuePreauthorized(action);
            }
        } catch (RuntimeException ex) {
            log.warn("登记待审批变更失败: session={} route={}", sessionId, wantedRoute, ex);
            return ActionProposal.rejected("变更记录暂时无法登记：" + ActionAccessSupport.failureText(ex));
        }
        log.info("已登记待审批变更 {}：{}（请求：{}，预计流量占比 {}），期望 revision {}（尚未执行）",
                action.actionId(), action.describe(), action.requestText(), action.trafficPercentText(),
                action.expectedRevision());
        return ActionProposal.created(action);
    }

    private AgentAction attachPlan(AgentAction action, Session session, long now,
                                   RemediationPlan previousPlan, List<String> evidenceRefs,
                                   RemediationPlan.Provenance provenance) {
        RemediationPlan.RiskLevel riskLevel = approvalPolicy.classify(action);
        String planId = previousPlan == null ? action.actionId() : previousPlan.planId();
        int planVersion = previousPlan == null ? 1 : Math.addExact(previousPlan.planVersion(), 1);
        RemediationPlan.Provenance effectiveProvenance = provenance == null
                ? new RemediationPlan.Provenance(null, null, null,
                        RemediationPlan.POLICY_VERSION, "SERVER_ACTION_PREVIEW")
                : provenance;
        RemediationPlan plan = RemediationPlan.forRouteWeight(action, planId, planVersion,
                Math.addExact(now, PLAN_LIFETIME_MILLIS), evidenceRefs, effectiveProvenance, riskLevel);
        if (businessEffectPolicy != null) {
            plan = businessEffectPolicy.attach(plan);
        }
        AgentAction candidate = action.withPlan(plan);
        var preauthorization = access.automatedWriteAllowed()
                ? approvalPolicy.preauthorizationFor(candidate, session.targetNamespace(), now)
                : null;
        if (preauthorization != null) {
            plan = plan.withPreauthorization(preauthorization.policyVersion());
        }
        return action.withPlan(plan);
    }

    private AgentAction enqueuePreauthorized(AgentAction action) {
        RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(action);
        String queuedActionId = action.actionId();
        commands.enqueue(support.command(
                action, ActionExecutionCommand.Phase.APPLY, "system:preauthorization", decision));
        return actions.transition(queuedActionId, ActionStatus.PENDING_APPROVAL,
                        current -> new ActionDraft(current)
                                .approvedBy("system:preauthorization", System.currentTimeMillis())
                                .move(ActionStatus.QUEUED, null)
                                .toAction(System.currentTimeMillis()))
                .orElseGet(() -> support.latest(queuedActionId));
    }

    /**
     * 将请求值转换为目标权重：w' = o * p / (100 - p)，o 为其他目标权重合计。
     * 无解或超过权重上限时拒绝，不截断近似。
     */
    private static WeightResolution resolve(int currentWeight, int totalWeight, int requestedValue,
                                            WeightRequestUnit unit) {
        if (unit == WeightRequestUnit.RAW_WEIGHT) {
            return WeightResolution.ok(requestedValue);
        }
        int others = totalWeight - currentWeight;
        if (requestedValue >= 100) {
            return WeightResolution.blocked("要把流量占比提到 " + requestedValue
                    + "%，只调整这一个版本做不到：同路由上其他版本当前合计权重为 " + others
                    + "，必须同时把它们降到 0 才行。请先向用户确认是否要同时调整其他版本的权重，"
                    + "或者改为指定一个小于 100% 的占比。");
        }
        if (requestedValue == 0) {
            return WeightResolution.ok(0);
        }
        if (others == 0) {
            return WeightResolution.blocked("同路由上其他版本当前合计权重为 0，只调整这一个版本无法把流量占比改成 "
                    + requestedValue + "%。请先向用户确认是否要同时调整其他版本。");
        }
        long computed = Math.round((double) others * requestedValue / (100.0 - requestedValue));
        if (computed < 1 || computed > AgentAction.MAX_WEIGHT) {
            return WeightResolution.blocked("要把流量占比调到 " + requestedValue
                    + "%，只调整这一个版本做不到：按其他版本合计权重 " + others
                    + " 计算，需要权重 " + computed + "，单目标允许范围是 1~" + AgentAction.MAX_WEIGHT
                    + "。请改为一个当前权重约束下能达到的占比，或同时调整其他版本。");
        }
        return WeightResolution.ok((int) computed);
    }

    /** 某个目标在给定权重分布下的流量占比；保留一位小数，避免浮点噪音出现在审批卡上。 */
    private static double percentOf(int weight, int totalWeight) {
        if (totalWeight <= 0) {
            return 0.0;
        }
        return Math.round(weight * 1000.0 / totalWeight) / 10.0;
    }

    /** 读取提议阶段的差异预览；失败时保留原因备注，不阻止登记提议。 */
    private List<String> previewOf(RouteControlRoute route, RouteControlTarget target, int desiredWeight) {
        try {
            RouteChangePreview preview = control.preview(route.routeId(), target.serviceName(),
                    target.group(), desiredWeight);
            return preview.changes().isEmpty() ? List.of(preview.message()) : preview.changes();
        } catch (RuntimeException ex) {
            return List.of("预览不可用：" + ActionAccessSupport.failureText(ex));
        }
    }

    /** 影响说明：给人一眼看懂「这一步是放量、缩量还是停推」。 */
    private static String impactOf(RouteControlTarget target, int desiredWeight) {
        if (desiredWeight == 0) {
            return "停推：" + target.label() + " 不再接流量（" + target.weight() + " → 0）";
        }
        if (target.weight() == 0) {
            return "恢复流量：" + target.label() + " 重新接流量（0 → " + desiredWeight + "）";
        }
        return (desiredWeight > target.weight() ? "放量：" : "缩量：") + target.label()
                + " 的灰度流量" + (desiredWeight > target.weight() ? "增加" : "减少")
                + "（" + target.weight() + " → " + desiredWeight + "）";
    }

    /** 请求值到权重的换算结果，包含权重或失败原因。 */
    private record WeightResolution(boolean passed, int weight, String message) {

        static WeightResolution ok(int weight) {
            return new WeightResolution(true, weight, "");
        }

        static WeightResolution blocked(String message) {
            return new WeightResolution(false, 0, message);
        }
    }
}
