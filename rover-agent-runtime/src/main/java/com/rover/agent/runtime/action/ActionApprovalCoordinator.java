package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionApproval;
import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.repository.ActionCommandRepository;
import com.rover.agent.core.repository.ActionUpdateConflictException;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 人工审批、拒绝、回滚审批、对账入队与审批进度查询协调器。
 */
final class ActionApprovalCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ActionApprovalCoordinator.class);

    private final AgentActionRepository actions;
    private final AgentSessionRepository sessions;
    private final RouteControlPort control;
    private final AgentAccess access;
    private final ActionCommandRepository commands;
    private final boolean asynchronousExecution;
    private final ActionAccessSupport support;
    private final ActionExecutionCoordinator execution;

    ActionApprovalCoordinator(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, AgentAccess access,
                              ActionCommandRepository commands, boolean asynchronousExecution,
                              ActionAccessSupport support, ActionExecutionCoordinator execution) {
        this.actions = actions;
        this.sessions = sessions;
        this.control = control;
        this.access = access;
        this.commands = commands;
        this.asynchronousExecution = asynchronousExecution;
        this.support = support;
        this.execution = execution;
    }

    List<AgentAction> pendingApprovals(String userId) {
        access.require(userId, Permission.APPROVE);
        return sessions.listAll().stream()
                .filter(support::inScope)
                .flatMap(session -> actions.bySession(session.sessionId()).stream())
                .filter(action -> action.status().awaitingApproval() && support.ownedBy(action, userId))
                .toList();
    }

    /** System operators need a bounded reconciliation queue across sessions, scoped to this managed target. */
    List<AgentAction> reconciliationQueue(String userId, int limit) {
        access.require(userId, Permission.MANAGE_SYSTEM);
        if (limit < 1 || limit > 1000) {
            throw new ActionRequestException(ActionRequestException.Code.INVALID_REQUEST,
                    "对账队列条数必须在 1 到 1000 之间");
        }
        return actions.byStatus(Set.of(ActionStatus.UNCERTAIN), limit).stream()
                .filter(action -> sessions.find(action.sessionId()).filter(support::inScope).isPresent())
                .toList();
    }

    /** System operator requests reconciliation only; RECONCILE uses the recorded original operationId. */
    AgentAction reconcile(String actionId, String userId) {
        access.require(userId, Permission.MANAGE_SYSTEM);
        AgentAction action = actions.find(actionId)
                .filter(value -> sessions.find(value.sessionId()).filter(support::inScope).isPresent())
                .orElseThrow(() -> new ActionRequestException(ActionRequestException.Code.NOT_FOUND,
                        "找不到当前管理范围内的变更"));
        if (!action.status().resolvable()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, "此变更当前不需要对账");
        }
        if (asynchronousExecution) {
            RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(action);
            commands.enqueue(support.command(action, ActionExecutionCommand.Phase.RECONCILE, userId, decision));
            return actions.transition(actionId, ActionStatus.UNCERTAIN,
                            current -> new ActionDraft(current).move(ActionStatus.RECONCILING, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(actionId));
        }
        return execution.execute(action, userId);
    }

    /** 通过 CAS 批准并立即执行，仅成功迁移状态的请求可提交。 */
    AgentAction approve(String actionId, String userId) {
        AgentAction current = support.require(actionId, userId);
        return approve(actionId, userId,
                current.plan() == null ? null : current.plan().planVersion(),
                current.plan() == null ? null : current.plan().planHash());
    }

    /** HTTP 审批必须提交审批人看过的版本和摘要，不能默认批准服务器最新内容。 */
    AgentAction approve(String actionId, String userId, Integer planVersion, String planHash) {
        access.require(userId, Permission.APPROVE);
        AgentAction pending = support.require(actionId, userId);
        if (!pending.status().awaitingApproval()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更当前是「" + pending.status().label() + "」，不能再次批准");
        }
        requireApprovablePlan(pending, planVersion, planHash);
        RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(pending);
        support.requireCanApprove(pending, userId, decision);
        ActionApproval approval = ActionAccessSupport.approval(
                pending, ActionApproval.Stage.APPLY, decision, userId);
        try {
            actions.recordApproval(approval);
        } catch (ActionUpdateConflictException ex) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "计划已变化或已被处理，审批没有登记");
        }
        List<ActionApproval> validApprovals = support.currentApprovals(
                pending, ActionApproval.Stage.APPLY, decision);
        if (validApprovals.size() < decision.requiredApprovals()) {
            return pending;
        }
        if (asynchronousExecution) {
            commands.enqueue(support.command(pending, ActionExecutionCommand.Phase.APPLY, userId, decision));
        }
        long now = System.currentTimeMillis();
        String approver = ActionAccessSupport.normalize(userId);
        AgentAction claimed = actions.transition(actionId, ActionStatus.PENDING_APPROVAL,
                        current -> {
                            requireApprovablePlan(current, planVersion, planHash);
                            support.requireSamePolicy(current, decision);
                            if (support.currentApprovals(current, ActionApproval.Stage.APPLY, decision).size()
                                    < decision.requiredApprovals()) {
                                throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                                        "审批人数或实时授权已变化，尚不能执行");
                            }
                            return new ActionDraft(current).approvedBy(approver, now)
                                    .move(asynchronousExecution ? ActionStatus.QUEUED : ActionStatus.EXECUTING, null)
                                    .toAction(now);
                        })
                .orElseGet(() -> asynchronousExecution ? support.latest(actionId) : null);
        if (claimed == null) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更已经被处理过了，不会重复执行");
        }
        if (asynchronousExecution) {
            return claimed;
        }
        log.info("变更 {} 已批准，开始执行：{}（批准人 {}）", actionId, claimed.describe(), approver);
        return execution.execute(claimed, userId);
    }

    /** Current risk and approval rules are recomputed at every approval boundary. */
    AgentActionService.ApprovalProgress approvalProgress(String actionId, String userId,
                                                         ActionApproval.Stage stage) {
        access.require(userId, Permission.APPROVE);
        AgentAction action = support.require(actionId, userId);
        boolean invalidStage = (stage == ActionApproval.Stage.APPLY && !action.status().awaitingApproval())
                || (stage == ActionApproval.Stage.ROLLBACK && !action.status().reversible());
        if (invalidStage) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "该变更当前没有此阶段的待审批操作");
        }
        return buildApprovalProgress(action, stage, true);
    }

    List<AgentActionService.ApprovalProgress> approvalProgressBySession(String sessionId, String userId) {
        access.require(userId, Permission.READ);
        List<AgentAction> sessionActions = support.bySession(sessionId, userId).orElseThrow(() ->
                new ActionRequestException(ActionRequestException.Code.NOT_FOUND, "找不到这个会话"));
        boolean maySeeApprovers = access.permissions(userId).contains(Permission.APPROVE);
        return sessionActions.stream()
                .filter(action -> action.status().awaitingApproval() || action.status().reversible())
                .map(action -> buildApprovalProgress(
                        action,
                        action.status().awaitingApproval()
                                ? ActionApproval.Stage.APPLY
                                : ActionApproval.Stage.ROLLBACK,
                        maySeeApprovers))
                .toList();
    }

    /** 拒绝：不执行，也不会执行。 */
    AgentAction reject(String actionId, String userId) {
        access.require(userId, Permission.APPROVE);
        AgentAction pending = support.require(actionId, userId);
        if (!pending.status().awaitingApproval()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更当前是「" + pending.status().label() + "」，不能拒绝");
        }
        long now = System.currentTimeMillis();
        // 拒绝不留错误说明：状态与卡片上的进度行已经说清「没执行」，再加一条像是出了故障的告警反而误导
        return actions.transition(actionId, ActionStatus.PENDING_APPROVAL,
                        current -> new ActionDraft(current).move(ActionStatus.REJECTED, null).toAction(now))
                .orElseThrow(() -> new ActionRequestException(ActionRequestException.Code.CONFLICT,
                        "这条变更已经被处理过了"));
    }

    /** 回滚：把这次改过的那个版本的权重补偿回变更前的值。 */
    AgentAction rollback(String actionId, String userId) {
        AgentAction current = support.require(actionId, userId);
        return rollback(actionId, userId,
                current.plan() == null ? null : current.plan().planVersion(),
                current.plan() == null ? null : current.plan().planHash());
    }

    /** Compensation approval is separately bound to the exact plan and follows the same risk rules. */
    AgentAction rollback(String actionId, String userId, Integer planVersion, String planHash) {
        access.require(userId, Permission.APPROVE);
        AgentAction applied = support.require(actionId, userId);
        if (!applied.status().reversible()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更当前是「" + applied.status().label() + "」，不能回滚");
        }
        Integer currentPlanVersion = applied.plan() == null ? null : applied.plan().planVersion();
        String currentPlanHash = applied.plan() == null ? null : applied.plan().planHash();
        if (!Objects.equals(planVersion, currentPlanVersion)
                || !Objects.equals(planHash, currentPlanHash)) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "回滚审批的计划版本或摘要不一致，请重新查看计划");
        }
        RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(applied);
        support.requireCanApprove(applied, userId, decision);
        try {
            actions.recordApproval(ActionAccessSupport.approval(
                    applied, ActionApproval.Stage.ROLLBACK, decision, userId));
        } catch (ActionUpdateConflictException ex) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "计划已变化或已被处理，回滚审批没有登记");
        }
        if (support.currentApprovals(applied, ActionApproval.Stage.ROLLBACK, decision).size()
                < decision.requiredApprovals()) {
            return applied;
        }
        if (asynchronousExecution) {
            commands.enqueue(support.command(applied, ActionExecutionCommand.Phase.ROLLBACK, userId, decision));
        }
        long now = System.currentTimeMillis();
        AgentAction claimed = actions.transition(actionId, ActionStatus.SUCCESS,
                        current -> {
                            Integer latestVersion = current.plan() == null ? null : current.plan().planVersion();
                            String latestHash = current.plan() == null ? null : current.plan().planHash();
                            if (!Objects.equals(latestVersion, planVersion)
                                    || !Objects.equals(latestHash, planHash)) {
                                throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                                        "回滚计划在审批期间发生变化");
                            }
                            support.requireSamePolicy(current, decision);
                            if (support.currentApprovals(current, ActionApproval.Stage.ROLLBACK, decision).size()
                                    < decision.requiredApprovals()) {
                                throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                                        "回滚审批人数或实时授权已变化，尚不能执行");
                            }
                            return new ActionDraft(current)
                                    .move(asynchronousExecution
                                            ? ActionStatus.ROLLBACK_QUEUED
                                            : ActionStatus.ROLLING_BACK, null)
                                    .toAction(now);
                        })
                .orElseGet(() -> asynchronousExecution ? support.latest(actionId) : null);
        if (claimed == null) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更已经被处理过了，不会重复回滚");
        }
        if (asynchronousExecution) {
            return claimed;
        }
        log.info("变更 {} 开始补偿回滚：{}", actionId, claimed.describe());
        return execution.execute(claimed, userId);
    }

    /** 结果确认：对「结果未知」的变更，用原 operationId 再查一次到底生效了没有。 */
    AgentAction resolve(String actionId, String userId) {
        AgentAction action = support.require(actionId, userId);
        if (!action.status().resolvable()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "这条变更当前是「" + action.status().label() + "」，不需要确认结果");
        }
        if (asynchronousExecution) {
            RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(action);
            commands.enqueue(support.command(action, ActionExecutionCommand.Phase.RECONCILE, userId, decision));
            return actions.transition(actionId, ActionStatus.UNCERTAIN,
                            current -> new ActionDraft(current).move(ActionStatus.RECONCILING, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(actionId));
        }
        // 回查可并行读取；执行器的每次写回均检查行版本，迟到结果不能覆盖执行或回滚的新状态。
        return execution.execute(action, userId);
    }

    private AgentActionService.ApprovalProgress buildApprovalProgress(AgentAction action,
                                                                      ActionApproval.Stage stage,
                                                                      boolean maySeeApprovers) {
        RiskBasedApprovalPolicy.Decision decision = support.currentPolicy(action, stage);
        List<ActionApproval> approvals = support.currentApprovals(action, stage, decision);
        return new AgentActionService.ApprovalProgress(
                action.actionId(),
                stage,
                ActionAccessSupport.bindingVersion(action),
                ActionAccessSupport.bindingHash(action),
                decision.riskLevel(),
                decision.policyVersion(),
                decision.requiredApprovals(),
                approvals.size(),
                Math.max(0, decision.requiredApprovals() - approvals.size()),
                maySeeApprovers ? approvals : List.of());
    }

    private void requireApprovablePlan(AgentAction action, Integer planVersion, String planHash) {
        RemediationPlan plan = action.plan();
        if (plan == null) {
            if (control.requiresResourceIdentity() || access.managed()) {
                throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                        "旧提案没有不可变计划，请重新生成后批准");
            }
            return;
        }
        if (!Objects.equals(planVersion, plan.planVersion()) || !Objects.equals(planHash, plan.planHash())) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "审批版本或摘要不一致，请重新查看计划");
        }
        if (plan.expiresAtMillis() <= System.currentTimeMillis()) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "计划已过期，请刷新资源并生成新版本");
        }
        List<RemediationPlan> history = actions.planVersions(plan.planId());
        if (history.isEmpty() || !history.get(history.size() - 1).equals(plan)) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "只能批准最新的已保存计划版本");
        }
        try {
            plan.requireMatches(action);
            RouteWeightActionExecutor.requireSupportedPlan(action);
        } catch (IllegalArgumentException ex) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, ex.getMessage());
        }
    }
}
