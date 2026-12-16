package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionApproval;
import com.rover.agent.core.model.ActionCertification;
import com.rover.agent.core.model.ActionCertificationSubject;
import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.ActionShadowCandidate;
import com.rover.agent.core.model.ActionShadowRun;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.RemediationPlan;
import com.rover.agent.core.model.WeightRequestUnit;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.repository.ActionCertificationRepository;
import com.rover.agent.core.repository.ActionCommandRepository;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.repository.AutonomousActionBudgetRepository;
import com.rover.agent.runtime.verification.ActionEffectVerificationService;
import com.rover.agent.runtime.verification.BusinessEffectPolicy;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * 管理变更提议、审批、拒绝、回滚、结果确认、影子评估与自动执行认证。
 * 提议仅登记；批准和回滚通过 CAS 迁移状态后委托 {@link ActionExecutor}。
 * 非当前用户的变更按不存在处理。
 */
public final class AgentActionService {

    private final ActionAccessSupport accessSupport;
    private final ActionProposalCoordinator proposals;
    private final ActionApprovalCoordinator approvals;
    private final ActionExecutionCoordinator execution;
    private final ActionCertificationCoordinator certifications;

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutor executor) {
        this(actions, sessions, control, executor, AgentAccess.local());
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutor executor, AgentAccess access) {
        this(actions, sessions, control, executor, access, RiskBasedApprovalPolicy.defaults());
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutor executor, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy) {
        this(actions, sessions, control, new ActionExecutorRegistry(List.of(executor)), access, approvalPolicy,
                null, false, null);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution) {
        this(actions, sessions, control, executors, access, approvalPolicy, commands, asynchronousExecution, null);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution, ActionEffectVerificationService effectVerification) {
        this(actions, sessions, control, executors, access, approvalPolicy, commands, asynchronousExecution,
                effectVerification, null);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution, ActionEffectVerificationService effectVerification,
                              BusinessEffectPolicy businessEffectPolicy) {
        this(actions, sessions, control, executors, access, approvalPolicy, commands, asynchronousExecution,
                effectVerification, businessEffectPolicy, null);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution, ActionEffectVerificationService effectVerification,
                              BusinessEffectPolicy businessEffectPolicy,
                              AutonomousActionBudgetRepository autonomousBudget) {
        this(actions, sessions, control, executors, access, approvalPolicy, commands, asynchronousExecution,
                effectVerification, businessEffectPolicy, autonomousBudget, null, null, () -> true);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution, ActionEffectVerificationService effectVerification,
                              BusinessEffectPolicy businessEffectPolicy,
                              AutonomousActionBudgetRepository autonomousBudget,
                              ActionCertificationRepository certifications,
                              ActionShadowAssessmentService shadowAssessments) {
        this(actions, sessions, control, executors, access, approvalPolicy, commands, asynchronousExecution,
                effectVerification, businessEffectPolicy, autonomousBudget, certifications, shadowAssessments,
                () -> true);
    }

    public AgentActionService(AgentActionRepository actions, AgentSessionRepository sessions,
                              RouteControlPort control, ActionExecutorRegistry executors, AgentAccess access,
                              RiskBasedApprovalPolicy approvalPolicy, ActionCommandRepository commands,
                              boolean asynchronousExecution, ActionEffectVerificationService effectVerification,
                              BusinessEffectPolicy businessEffectPolicy,
                              AutonomousActionBudgetRepository autonomousBudget,
                              ActionCertificationRepository certifications,
                              ActionShadowAssessmentService shadowAssessments, BooleanSupplier durableReady) {
        if (asynchronousExecution && commands == null) {
            throw new IllegalArgumentException("asynchronous action execution requires a command repository");
        }
        BooleanSupplier storageReady = durableReady == null ? () -> false : durableReady;
        this.accessSupport = new ActionAccessSupport(actions, sessions, control, access, approvalPolicy);
        this.certifications = new ActionCertificationCoordinator(
                actions, sessions, control, access, effectVerification,
                certifications, shadowAssessments, storageReady, accessSupport);
        this.execution = new ActionExecutionCoordinator(
                actions, sessions, executors, access, approvalPolicy,
                effectVerification, autonomousBudget, accessSupport, this.certifications::autonomyHealthAllows);
        this.proposals = new ActionProposalCoordinator(
                this, actions, sessions, control, access, approvalPolicy,
                commands, asynchronousExecution, businessEffectPolicy, accessSupport);
        this.approvals = new ActionApprovalCoordinator(
                actions, sessions, control, access, commands, asynchronousExecution, accessSupport, execution);
    }

    // ---------------------------------------------------------------- 提议与修订

    /**
     * 读取路由与目标，换算请求值并登记待审批变更，不提交网关。
     * 单位须显式提供；缺失时要求澄清，百分比按整条路由权重换算。
     */
    public synchronized ActionProposal propose(String sessionId, String taskId, String incidentId,
                                               String route, String group, Integer requestedValue,
                                               WeightRequestUnit unit) {
        return proposals.propose(sessionId, taskId, incidentId, route, group, requestedValue, unit);
    }

    /**
     * 从通过运行时证据门槛的诊断登记人工审批的版本隔离候选。
     * 此入口只允许把目标版本权重降为 0，并要求留下可审计证据引用与正权重替代目标。
     */
    public synchronized ActionProposal proposeEvidenceGatedQuarantine(String sessionId, String taskId,
                                                                      String incidentId, String route,
                                                                      String group, List<String> evidenceRefs) {
        return proposals.proposeEvidenceGatedQuarantine(sessionId, taskId, incidentId, route, group, evidenceRefs);
    }

    /** 历史内容由仓储保留，外部读取仍须通过原会话的当前权限和范围。 */
    public Optional<List<RemediationPlan>> planVersions(String planId, String userId) {
        return proposals.planVersions(planId, userId);
    }

    public Optional<RemediationPlan> plan(String planId, int version, String userId) {
        return proposals.plan(planId, version, userId);
    }

    /** 修订只接受用户意图；资源、换算、风险、有效期和摘要均重新由服务端确定。 */
    public AgentAction revisePlan(String planId, int expectedVersion, String expectedPlanHash,
                                  Integer requestedValue, WeightRequestUnit unit, String userId) {
        return proposals.revisePlan(planId, expectedVersion, expectedPlanHash, requestedValue, unit, userId);
    }

    // ---------------------------------------------------------------- 查询与人工动作

    /** 某个会话的变更记录（新的在前）；会话不存在或不属于当前用户时为空。 */
    public Optional<List<AgentAction>> bySession(String sessionId, String userId) {
        return accessSupport.bySession(sessionId, userId);
    }

    /** 按 ID 取一条变更记录；不存在或不属于当前用户时为空。 */
    public Optional<AgentAction> find(String actionId, String userId) {
        return accessSupport.find(actionId, userId);
    }

    public List<AgentAction> pendingApprovals(String userId) {
        return approvals.pendingApprovals(userId);
    }

    /** System operators need a bounded reconciliation queue across sessions, scoped to this managed target. */
    public List<AgentAction> reconciliationQueue(String userId, int limit) {
        return approvals.reconciliationQueue(userId, limit);
    }

    /** System operator requests reconciliation only; RECONCILE uses the recorded original operationId. */
    public AgentAction reconcile(String actionId, String userId) {
        return approvals.reconcile(actionId, userId);
    }

    /** 通过 CAS 批准并立即执行，仅成功迁移状态的请求可提交。 */
    public AgentAction approve(String actionId, String userId) {
        return approvals.approve(actionId, userId);
    }

    /** HTTP 审批必须提交审批人看过的版本和摘要，不能默认批准服务器最新内容。 */
    public AgentAction approve(String actionId, String userId, Integer planVersion, String planHash) {
        return approvals.approve(actionId, userId, planVersion, planHash);
    }

    /** Current risk and approval rules are recomputed at every approval boundary. */
    public ApprovalProgress approvalProgress(String actionId, String userId, ActionApproval.Stage stage) {
        return approvals.approvalProgress(actionId, userId, stage);
    }

    public List<ApprovalProgress> approvalProgressBySession(String sessionId, String userId) {
        return approvals.approvalProgressBySession(sessionId, userId);
    }

    /** 拒绝：不执行，也不会执行。 */
    public AgentAction reject(String actionId, String userId) {
        return approvals.reject(actionId, userId);
    }

    /** 回滚：把这次改过的那个版本的权重补偿回变更前的值。 */
    public AgentAction rollback(String actionId, String userId) {
        return approvals.rollback(actionId, userId);
    }

    /** Compensation approval is separately bound to the exact plan and follows the same risk rules. */
    public AgentAction rollback(String actionId, String userId, Integer planVersion, String planHash) {
        return approvals.rollback(actionId, userId, planVersion, planHash);
    }

    /** 结果确认：对「结果未知」的变更，用原 operationId 再查一次到底生效了没有。 */
    public AgentAction resolve(String actionId, String userId) {
        return approvals.resolve(actionId, userId);
    }

    public record ApprovalProgress(String actionId, ActionApproval.Stage stage, int planVersion, String planHash,
                                   RemediationPlan.RiskLevel riskLevel, String policyVersion,
                                   int requiredApprovals, int currentApprovals, int remainingApprovals,
                                   List<ActionApproval> approvals) {
        public ApprovalProgress {
            approvals = List.copyOf(approvals);
        }
    }

    // ---------------------------------------------------------------- 执行与效果验证

    /** Runs one persisted command. The command envelope is checked against the immutable action before dispatch. */
    public AgentAction executeCommand(ActionExecutionCommand command) {
        return execution.executeCommand(command);
    }

    public void scheduleEffectVerification(AgentAction action, ActionEffectVerification.Phase phase) {
        execution.scheduleEffectVerification(action, phase);
    }

    public void scheduleEffectVerification(String actionId, ActionEffectVerification.Phase phase) {
        execution.scheduleEffectVerification(actionId, phase);
    }

    public Optional<ActionEffectVerification> effectVerification(String actionId, String userId,
                                                                 ActionEffectVerification.Phase phase) {
        return execution.effectVerification(actionId, userId, phase);
    }

    public List<ActionEffectVerification> effectVerifications(String sessionId, String userId) {
        return execution.effectVerifications(sessionId, userId);
    }

    // ---------------------------------------------------------------- 影子评估与自动执行认证

    public ActionShadowRun assessShadow(String actionId, String actor) {
        return certifications.assessShadow(actionId, actor);
    }

    public List<ActionShadowCandidate> shadowCandidates(String actor) {
        return certifications.shadowCandidates(actor);
    }

    public List<ActionCertification> certifications(String actor) {
        return certifications.certifications(actor);
    }

    /**
     * Fail closed when the live effect result for this exact certified combination is bad or unavailable.
     * Shadow-only evidence is still the certification basis; once actions run, their outcomes add a runtime gate.
     */
    public boolean autonomyHealthAllows(AgentAction action) {
        return certifications.autonomyHealthAllows(action);
    }

    public List<ActionShadowRun> shadowRuns(String fingerprint, String actor) {
        return certifications.shadowRuns(fingerprint, actor);
    }

    public ActionCertification currentCertification(ActionCertificationSubject subject, String actor) {
        return certifications.currentCertification(subject, actor);
    }

    public ActionCertification certify(String fingerprint, int requiredRuns, long lifetimeMillis,
                                       long expectedVersion, String actor) {
        return certifications.certify(fingerprint, requiredRuns, lifetimeMillis, expectedVersion, actor);
    }

    public ActionCertification renewCertification(String fingerprint, long expectedVersion, int requiredRuns,
                                                  long lifetimeMillis, String actor) {
        return certifications.renewCertification(fingerprint, expectedVersion, requiredRuns, lifetimeMillis, actor);
    }

    public ActionCertification revokeCertification(String fingerprint, long expectedVersion, String actor) {
        return certifications.revokeCertification(fingerprint, expectedVersion, actor);
    }
}
