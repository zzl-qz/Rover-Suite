package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionApproval;
import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.repository.ActionEffectVerificationRepository;
import com.rover.agent.core.repository.ActionUpdateConflictException;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.repository.AutonomousActionBudgetRepository;
import com.rover.agent.runtime.verification.ActionEffectVerificationService;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 变更执行、持久命令派发、资源预算占锁/释放与业务效果验证调度协调器。
 */
final class ActionExecutionCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ActionExecutionCoordinator.class);

    private static final Set<ActionStatus> CLAIMABLE_STATUSES = Set.of(
            ActionStatus.PENDING_APPROVAL,
            ActionStatus.QUEUED,
            ActionStatus.UNCERTAIN,
            ActionStatus.RECONCILING,
            ActionStatus.SUCCESS,
            ActionStatus.ROLLBACK_QUEUED,
            ActionStatus.ROLLING_BACK);

    private final AgentActionRepository actions;
    private final AgentSessionRepository sessions;
    private final ActionExecutorRegistry executors;
    private final AgentAccess access;
    private final RiskBasedApprovalPolicy approvalPolicy;
    private final ActionEffectVerificationService effectVerification;
    private final AutonomousActionBudgetRepository autonomousBudget;
    private final ActionAccessSupport support;
    private final Predicate<AgentAction> autonomyHealthGate;

    ActionExecutionCoordinator(AgentActionRepository actions, AgentSessionRepository sessions,
                               ActionExecutorRegistry executors, AgentAccess access,
                               RiskBasedApprovalPolicy approvalPolicy,
                               ActionEffectVerificationService effectVerification,
                               AutonomousActionBudgetRepository autonomousBudget,
                               ActionAccessSupport support,
                               Predicate<AgentAction> autonomyHealthGate) {
        this.actions = actions;
        this.sessions = sessions;
        this.executors = executors;
        this.access = access;
        this.approvalPolicy = approvalPolicy;
        this.effectVerification = effectVerification;
        this.autonomousBudget = autonomousBudget;
        this.support = support;
        this.autonomyHealthGate = autonomyHealthGate;
    }

    /** Runs one persisted command. The command envelope is checked against the immutable action before dispatch. */
    AgentAction executeCommand(ActionExecutionCommand command) {
        AgentAction action = support.latest(command.actionId());
        if (!matchesCommandEnvelope(action, command)) {
            return stopMismatchedCommand(action, "持久动作命令与动作的管理目标或计划版本不一致");
        }

        BudgetClaim budgetClaim = claimResource(action, command.phase());
        if (budgetClaim.rejected()) {
            return rejectBudget(action, command.phase(), budgetClaim.message());
        }
        if (budgetClaim.temporary()) {
            throw new ActionResourceBusyException(budgetClaim.message());
        }
        AgentAction result;
        try {
            result = switch (command.phase()) {
                case APPLY -> runApplyCommand(action, command);
                case ROLLBACK -> runRollbackCommand(action, command);
                case RECONCILE -> runReconcileCommand(action, command);
            };
        } catch (RuntimeException failure) {
            // An unclassified failure may have reached Gateway; keep the durable resource lock.
            throw failure;
        }
        if (command.phase() == ActionExecutionCommand.Phase.RECONCILE) {
            completeReconciliation(action, result);
        } else {
            completeResource(action, command.phase(), result);
        }
        if (command.phase() == ActionExecutionCommand.Phase.APPLY && result.status() == ActionStatus.SUCCESS) {
            scheduleEffectVerification(result, ActionEffectVerification.Phase.APPLY);
        } else if (command.phase() == ActionExecutionCommand.Phase.ROLLBACK
                && result.status() == ActionStatus.ROLLED_BACK) {
            scheduleEffectVerification(result, ActionEffectVerification.Phase.COMPENSATION);
        }
        return result;
    }

    /** 按变更类型选择执行器，不支持的类型直接拒绝。 */
    AgentAction execute(AgentAction action, String actor) {
        ActionExecutionCommand.Phase phase = action.status() == ActionStatus.ROLLING_BACK
                ? ActionExecutionCommand.Phase.ROLLBACK
                : action.status() == ActionStatus.UNCERTAIN
                        ? ActionExecutionCommand.Phase.RECONCILE
                        : ActionExecutionCommand.Phase.APPLY;
        BudgetClaim claim = claimResource(action, phase);
        if (claim.rejected()) {
            return rejectBudget(action, phase, claim.message());
        }
        if (claim.temporary()) {
            throw new ActionResourceBusyException(claim.message());
        }
        ActionExecutor executor;
        try {
            executor = executors.require(action.type());
        } catch (IllegalArgumentException ex) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "没有可以执行「" + action.type().label() + "」的执行器");
        }
        try {
            AgentAction result = switch (action.status()) {
                case EXECUTING -> executor.execute(action, actor);
                case ROLLING_BACK -> executor.rollback(action, actor);
                default -> executor.resolve(action);
            };
            if (effectVerification != null && result.status() != action.status()) {
                if (result.status() == ActionStatus.SUCCESS) {
                    scheduleEffectVerification(result, ActionEffectVerification.Phase.APPLY);
                } else if (result.status() == ActionStatus.ROLLED_BACK) {
                    scheduleEffectVerification(result, ActionEffectVerification.Phase.COMPENSATION);
                }
            }
            if (phase == ActionExecutionCommand.Phase.RECONCILE) {
                completeReconciliation(action, result);
            } else {
                completeResource(action, phase, result);
            }
            return result;
        } catch (ActionUpdateConflictException ex) {
            return support.latest(action.actionId());
        } catch (RuntimeException ex) {
            return markUnexpectedExecutionFailure(action, ex);
        }
    }

    void scheduleEffectVerification(AgentAction action, ActionEffectVerification.Phase phase) {
        if (effectVerification != null) {
            effectVerification.schedule(action, phase, System.currentTimeMillis());
        }
    }

    void scheduleEffectVerification(String actionId, ActionEffectVerification.Phase phase) {
        if (effectVerification != null) {
            AgentAction action = actions.find(actionId).orElseThrow(() ->
                    new IllegalStateException("action disappeared before verification scheduling"));
            effectVerification.schedule(action, phase, System.currentTimeMillis());
        }
    }

    Optional<ActionEffectVerification> effectVerification(String actionId, String userId,
                                                          ActionEffectVerification.Phase phase) {
        AgentAction action = support.require(actionId, userId);
        ActionEffectVerificationRepository repository =
                effectVerification == null ? null : effectVerification.repository();
        return repository == null ? Optional.empty() : repository.find(action.actionId(), phase);
    }

    List<ActionEffectVerification> effectVerifications(String sessionId, String userId) {
        if (support.bySession(sessionId, userId).isEmpty()) {
            return List.of();
        }
        ActionEffectVerificationRepository repository =
                effectVerification == null ? null : effectVerification.repository();
        if (repository == null) {
            return List.of();
        }
        return actions.bySession(sessionId).stream()
                .flatMap(action -> Arrays.stream(ActionEffectVerification.Phase.values())
                        .map(phase -> repository.find(action.actionId(), phase).orElse(null)))
                .filter(Objects::nonNull)
                .toList();
    }

    private boolean matchesCommandEnvelope(AgentAction action, ActionExecutionCommand command) {
        ResourceRef ref = action.resourceRef();
        String expectedControlTargetId = ref == null ? "" : ref.controlTargetId();
        String expectedNamespace = sessions.find(action.sessionId()).map(Session::targetNamespace).orElse("");
        return command.actionType() == action.type()
                && command.planVersion() == ActionAccessSupport.bindingVersion(action)
                && command.planHash().equals(ActionAccessSupport.bindingHash(action))
                && Objects.equals(command.scope(), ref == null ? null : ref.scope())
                && Objects.equals(command.controlTargetId(), expectedControlTargetId)
                && Objects.equals(command.targetNamespace(), expectedNamespace);
    }

    private BudgetClaim claimResource(AgentAction action, ActionExecutionCommand.Phase phase) {
        if (autonomousBudget == null
                || phase == ActionExecutionCommand.Phase.RECONCILE
                || action.resourceRef() == null
                || action.plan() == null
                || !CLAIMABLE_STATUSES.contains(action.status())) {
            return BudgetClaim.none();
        }
        if (phase == ActionExecutionCommand.Phase.APPLY
                && action.status() != ActionStatus.PENDING_APPROVAL
                && action.status() != ActionStatus.QUEUED
                && action.status() != ActionStatus.UNCERTAIN
                && action.status() != ActionStatus.RECONCILING) {
            return BudgetClaim.none();
        }
        if (phase == ActionExecutionCommand.Phase.ROLLBACK
                && action.status() != ActionStatus.SUCCESS
                && action.status() != ActionStatus.ROLLBACK_QUEUED
                && action.status() != ActionStatus.ROLLING_BACK
                && action.status() != ActionStatus.UNCERTAIN
                && action.status() != ActionStatus.RECONCILING) {
            return BudgetClaim.none();
        }
        boolean autonomous = phase == ActionExecutionCommand.Phase.APPLY
                && action.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED;
        var policy = autonomous ? approvalPolicy.boundPreauthorization(action, System.currentTimeMillis()) : null;
        if (autonomous && policy == null) {
            return BudgetClaim.rejected("预授权无效；已在 Gateway 写入前停止");
        }
        double impact = Math.abs(action.desiredTrafficPercent() - action.beforeTrafficPercent());
        int direction = Double.compare(action.desiredTrafficPercent(), action.beforeTrafficPercent());
        if (phase == ActionExecutionCommand.Phase.ROLLBACK) {
            direction = -direction;
        }
        String resourceKey = resourceKey(action.resourceRef());
        var reservation = autonomousBudget.reserve(
                resourceKey,
                action.actionId(),
                reservationId(action.actionId(), phase),
                impact,
                autonomous ? policy.maxCumulativeTrafficShiftPercent() : 100,
                autonomous ? policy.budgetWindowMillis() : Duration.ofHours(24).toMillis(),
                autonomous ? policy.cooldownMillis() : 0,
                direction,
                autonomous,
                System.currentTimeMillis());
        return switch (reservation) {
            case RESERVED, ALREADY_RESERVED -> BudgetClaim.acquired(direction);
            case RESOURCE_BUSY -> BudgetClaim.temporary("同一路由已有处置正在执行或等待结果确认");
            case COOLDOWN_ACTIVE -> BudgetClaim.rejected("该路由仍处于自动处置冷却期");
            case BUDGET_EXCEEDED -> BudgetClaim.rejected("该路由 24 小时累计自动影响预算已用尽，不能通过拆分动作绕过");
            case OSCILLATION_DETECTED -> BudgetClaim.rejected("检测到该路由权重调整方向反复振荡，自动处置已停止");
        };
    }

    private void completeResource(AgentAction action, ActionExecutionCommand.Phase phase, AgentAction result) {
        if (autonomousBudget == null
                || action.resourceRef() == null
                || action.plan() == null
                || phase == ActionExecutionCommand.Phase.RECONCILE) {
            return;
        }
        boolean automatic = phase == ActionExecutionCommand.Phase.APPLY
                && action.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED;
        if (phase == ActionExecutionCommand.Phase.ROLLBACK) {
            if (!isInFlight(result.status())) {
                autonomousBudget.complete(
                        reservationId(action.actionId(), phase),
                        AutonomousActionBudgetRepository.Outcome.NOT_APPLIED,
                        Integer.signum(action.desiredWeight() - action.beforeWeight()),
                        System.currentTimeMillis());
            }
            return;
        }
        AutonomousActionBudgetRepository.Outcome outcome;
        if (result.status() == ActionStatus.SUCCESS
                || (result.status() == ActionStatus.FAILED && result.appliedRevision() != null)) {
            outcome = AutonomousActionBudgetRepository.Outcome.APPLIED;
        } else if (isInFlight(result.status())) {
            outcome = AutonomousActionBudgetRepository.Outcome.UNKNOWN;
        } else {
            outcome = AutonomousActionBudgetRepository.Outcome.NOT_APPLIED;
        }
        int direction = Double.compare(action.desiredTrafficPercent(), action.beforeTrafficPercent());
        AutonomousActionBudgetRepository.Outcome recorded =
                (automatic || outcome == AutonomousActionBudgetRepository.Outcome.UNKNOWN)
                        ? outcome
                        : AutonomousActionBudgetRepository.Outcome.NOT_APPLIED;
        autonomousBudget.complete(reservationId(action.actionId(), phase), recorded, direction,
                System.currentTimeMillis());
    }

    private void completeReconciliation(AgentAction before, AgentAction after) {
        if (autonomousBudget == null
                || before.resourceRef() == null
                || before.plan() == null
                || after.status() == ActionStatus.UNCERTAIN
                || after.status() == ActionStatus.RECONCILING
                || after.status() == ActionStatus.VERIFYING
                || after.status() == ActionStatus.ROLLING_BACK) {
            return;
        }
        boolean rollback = before.rollbackOperationId() != null;
        int direction = Double.compare(before.desiredTrafficPercent(), before.beforeTrafficPercent());
        ActionExecutionCommand.Phase phase = rollback
                ? ActionExecutionCommand.Phase.ROLLBACK
                : ActionExecutionCommand.Phase.APPLY;
        if (phase == ActionExecutionCommand.Phase.ROLLBACK) {
            direction = -direction;
        }
        boolean applied = after.status() == ActionStatus.SUCCESS
                || after.status() == ActionStatus.ROLLED_BACK
                || (after.status() == ActionStatus.FAILED && after.appliedRevision() != null);
        boolean automatic = !rollback
                && before.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED;
        AutonomousActionBudgetRepository.Outcome outcome = applied && automatic
                ? AutonomousActionBudgetRepository.Outcome.APPLIED
                : AutonomousActionBudgetRepository.Outcome.NOT_APPLIED;
        autonomousBudget.complete(
                reservationId(before.actionId(), phase), outcome, direction, System.currentTimeMillis());
    }

    private AgentAction rejectBudget(AgentAction action, ActionExecutionCommand.Phase phase, String message) {
        ActionStatus expected = action.status();
        ActionStatus next = phase == ActionExecutionCommand.Phase.APPLY
                ? ActionStatus.PRECONDITION_FAILED
                : ActionStatus.SUCCESS;
        return actions.transition(action.actionId(), expected,
                        current -> new ActionDraft(current).move(next, message).toAction(System.currentTimeMillis()))
                .orElseGet(() -> support.latest(action.actionId()));
    }

    private AgentAction runApplyCommand(AgentAction action, ActionExecutionCommand command) {
        if (action.status() == ActionStatus.PENDING_APPROVAL) {
            if (!executionAuthorized(action, command, ActionApproval.Stage.APPLY)) {
                if (isPreauthorized(action)) {
                    return actions.transition(action.actionId(), ActionStatus.PENDING_APPROVAL,
                                    current -> new ActionDraft(current).move(ActionStatus.PRECONDITION_FAILED,
                                            "预授权已撤销、过期或自动化健康门未通过，未提交 Gateway 写请求")
                                            .toAction(System.currentTimeMillis()))
                            .orElseGet(() -> support.latest(command.actionId()));
                }
                return action;
            }
            long now = System.currentTimeMillis();
            action = actions.transition(action.actionId(), ActionStatus.PENDING_APPROVAL,
                            current -> new ActionDraft(current).approvedBy(command.actor(), now)
                                    .move(ActionStatus.QUEUED, null).toAction(now))
                    .orElseGet(() -> support.latest(command.actionId()));
        }
        if (action.status() == ActionStatus.QUEUED) {
            if (!executionAuthorized(action, command, ActionApproval.Stage.APPLY)) {
                if (isPreauthorized(action)) {
                    return actions.transition(action.actionId(), ActionStatus.QUEUED,
                                    current -> new ActionDraft(current).move(ActionStatus.PRECONDITION_FAILED,
                                            "预授权已撤销、过期或自动化健康门未通过，未提交 Gateway 写请求")
                                            .toAction(System.currentTimeMillis()))
                            .orElseGet(() -> support.latest(command.actionId()));
                }
                return actions.transition(action.actionId(), ActionStatus.QUEUED,
                                current -> new ActionDraft(current).move(ActionStatus.PENDING_APPROVAL,
                                        "排队期间审批权限或策略发生变化，请重新检查并批准")
                                        .toAction(System.currentTimeMillis()))
                        .orElseGet(() -> support.latest(command.actionId()));
            }
            action = actions.transition(action.actionId(), ActionStatus.QUEUED,
                            current -> new ActionDraft(current).move(ActionStatus.EXECUTING, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(command.actionId()));
        }
        if (action.status() != ActionStatus.EXECUTING) {
            return action;
        }
        ActionExecutor executor = executors.require(action.type());
        return action.applyOperationId() == null ? executor.execute(action, command.actor()) : executor.resolve(action);
    }

    private AgentAction runRollbackCommand(AgentAction action, ActionExecutionCommand command) {
        if (action.status() == ActionStatus.SUCCESS) {
            if (!executionAuthorized(action, command, ActionApproval.Stage.ROLLBACK)) {
                return action;
            }
            action = actions.transition(action.actionId(), ActionStatus.SUCCESS,
                            current -> new ActionDraft(current).move(ActionStatus.ROLLBACK_QUEUED, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(command.actionId()));
        }
        if (action.status() == ActionStatus.ROLLBACK_QUEUED) {
            if (!executionAuthorized(action, command, ActionApproval.Stage.ROLLBACK)) {
                return actions.transition(action.actionId(), ActionStatus.ROLLBACK_QUEUED,
                                current -> new ActionDraft(current).move(ActionStatus.SUCCESS,
                                        "排队期间回滚审批权限或策略发生变化，请重新检查并批准回滚")
                                        .toAction(System.currentTimeMillis()))
                        .orElseGet(() -> support.latest(command.actionId()));
            }
            action = actions.transition(action.actionId(), ActionStatus.ROLLBACK_QUEUED,
                            current -> new ActionDraft(current).move(ActionStatus.ROLLING_BACK, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(command.actionId()));
        }
        if (action.status() != ActionStatus.ROLLING_BACK) {
            return action;
        }
        ActionExecutor executor = executors.require(action.type());
        return action.rollbackOperationId() == null
                ? executor.rollback(action, command.actor())
                : executor.resolve(action);
    }

    private AgentAction runReconcileCommand(AgentAction action, ActionExecutionCommand command) {
        String operationId = action.rollbackOperationId() == null
                ? action.applyOperationId()
                : action.rollbackOperationId();
        if (!Objects.equals(command.operationId(), operationId)) {
            return action;
        }
        if (action.status() == ActionStatus.UNCERTAIN) {
            action = actions.transition(action.actionId(), ActionStatus.UNCERTAIN,
                            current -> new ActionDraft(current).move(ActionStatus.RECONCILING, null)
                                    .toAction(System.currentTimeMillis()))
                    .orElseGet(() -> support.latest(command.actionId()));
        }
        if (action.status() != ActionStatus.RECONCILING) {
            return action;
        }
        ActionStatus phase = action.rollbackOperationId() == null
                ? ActionStatus.VERIFYING
                : ActionStatus.ROLLING_BACK;
        action = actions.transition(action.actionId(), ActionStatus.RECONCILING,
                        current -> new ActionDraft(current).move(phase, null)
                                .toAction(System.currentTimeMillis()))
                .orElseGet(() -> support.latest(command.actionId()));
        return executors.require(action.type()).resolve(action);
    }

    private boolean executionAuthorized(AgentAction action, ActionExecutionCommand command,
                                        ActionApproval.Stage stage) {
        if (command.actor() == null) {
            return false;
        }
        boolean preauthorized = stage == ActionApproval.Stage.APPLY
                && approvalPolicy.matchesPreauthorization(
                        action, command.targetNamespace(), System.currentTimeMillis());
        if (preauthorized
                ? (!access.automatedWriteAllowed() || !autonomyHealthGate.test(action))
                : !access.writeAllowed(command.actor())) {
            return false;
        }
        RiskBasedApprovalPolicy.Decision decision;
        try {
            decision = approvalPolicy.decisionFor(action, stage);
        } catch (RiskBasedApprovalPolicy.PolicyChangedException ex) {
            return false;
        }
        return decision.policyVersion().equals(command.policyVersion())
                && (preauthorized
                        || support.currentApprovals(action, stage, decision).size() >= decision.requiredApprovals());
    }

    private AgentAction stopMismatchedCommand(AgentAction action, String reason) {
        ActionStatus status;
        ActionStatus expected = action.status();
        if (expected == ActionStatus.EXECUTING || expected == ActionStatus.QUEUED) {
            status = action.applyOperationId() == null ? ActionStatus.PRECONDITION_FAILED : ActionStatus.UNCERTAIN;
        } else if (expected == ActionStatus.ROLLING_BACK || expected == ActionStatus.ROLLBACK_QUEUED) {
            status = action.rollbackOperationId() == null ? ActionStatus.SUCCESS : ActionStatus.UNCERTAIN;
        } else if (expected == ActionStatus.RECONCILING) {
            status = ActionStatus.UNCERTAIN;
        } else {
            return action;
        }
        return actions.transition(action.actionId(), expected,
                        current -> new ActionDraft(current).move(status, reason).toAction(System.currentTimeMillis()))
                .orElseGet(() -> support.latest(action.actionId()));
    }

    private AgentAction markUnexpectedExecutionFailure(AgentAction action, RuntimeException ex) {
        // 记录未预期的执行异常，避免状态停留在执行中。
        log.error("执行变更 {} 时出现未预期的异常", action.actionId(), ex);
        long now = System.currentTimeMillis();
        AgentAction current = support.latest(action.actionId());
        // 旧执行/回查的异常不得影响已经开始的补偿阶段。
        boolean rollbackAdvanced = action.status() != ActionStatus.ROLLING_BACK
                && (current.status() == ActionStatus.ROLLING_BACK
                        || !Objects.equals(action.rollbackOperationId(), current.rollbackOperationId()));
        if (current.status().settled() || rollbackAdvanced) {
            return current;
        }
        AgentAction failed = new ActionDraft(current)
                .move(ActionStatus.UNCERTAIN,
                        "执行过程中出现未预期的异常，结果未知：" + ActionAccessSupport.failureText(ex))
                .toAction(now);
        try {
            return actions.save(failed);
        } catch (ActionUpdateConflictException conflict) {
            return support.latest(action.actionId());
        }
    }

    private static boolean isPreauthorized(AgentAction action) {
        return action.plan() != null
                && action.plan().riskAssessment().approvalMode() == RemediationPlan.ApprovalMode.PREAUTHORIZED;
    }

    private static boolean isInFlight(ActionStatus status) {
        return status == ActionStatus.EXECUTING
                || status == ActionStatus.VERIFYING
                || status == ActionStatus.UNCERTAIN
                || status == ActionStatus.RECONCILING
                || status == ActionStatus.ROLLBACK_QUEUED
                || status == ActionStatus.ROLLING_BACK;
    }

    private static String reservationId(String actionId, ActionExecutionCommand.Phase phase) {
        return actionId + (phase == ActionExecutionCommand.Phase.ROLLBACK ? "R" : "A");
    }

    private static String resourceKey(ResourceRef ref) {
        return ref.scope().organizationId() + "/" + ref.scope().teamId() + "/" + ref.scope().environmentId()
                + "/" + ref.controlTargetId() + "/" + ref.kind() + "/" + ref.resourceId()
                + "/" + ref.resourceUid() + "/" + ref.generation();
    }

    private record BudgetClaim(boolean rejected, boolean temporary, int direction, String message) {

        static BudgetClaim none() {
            return new BudgetClaim(false, false, 0, "");
        }

        static BudgetClaim acquired(int direction) {
            return new BudgetClaim(false, false, direction, "");
        }

        static BudgetClaim rejected(String message) {
            return new BudgetClaim(true, false, 0, message);
        }

        static BudgetClaim temporary(String message) {
            return new BudgetClaim(false, true, 0, message);
        }
    }
}
