package com.rover.agent.runtime.action;

import com.rover.agent.core.model.ActionApproval;
import com.rover.agent.core.model.ActionExecutionCommand;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 变更服务的共用归属、范围、审批策略与命令构建支持。
 */
final class ActionAccessSupport {

    private final AgentActionRepository actions;
    private final AgentSessionRepository sessions;
    private final RouteControlPort control;
    private final AgentAccess access;
    private final RiskBasedApprovalPolicy approvalPolicy;

    ActionAccessSupport(AgentActionRepository actions, AgentSessionRepository sessions,
                        RouteControlPort control, AgentAccess access,
                        RiskBasedApprovalPolicy approvalPolicy) {
        this.actions = actions;
        this.sessions = sessions;
        this.control = control;
        this.access = access;
        this.approvalPolicy = approvalPolicy;
    }

    Optional<List<AgentAction>> bySession(String sessionId, String userId) {
        access.require(userId, Permission.READ);
        return session(sessionId, userId).map(owned -> actions.bySession(sessionId));
    }

    Optional<AgentAction> find(String actionId, String userId) {
        access.require(userId, Permission.READ);
        return actions.find(actionId).filter(action -> ownedBy(action, userId));
    }

    AgentAction require(String actionId, String userId) {
        return find(actionId, userId).orElseThrow(() -> new ActionRequestException(
                ActionRequestException.Code.NOT_FOUND, "找不到这条变更，或它不属于当前用户"));
    }

    AgentAction latest(String actionId) {
        return actions.find(actionId).orElseThrow(() -> new ActionRequestException(
                ActionRequestException.Code.NOT_FOUND, "变更记录已删除，已停止写回"));
    }

    Optional<Session> session(String sessionId, String userId) {
        return sessions.find(sessionId)
                .filter(this::inScope)
                .filter(found -> Objects.equals(found.userId(), normalize(userId)) || teamApprover(userId));
    }

    /** 变更的归属就是提议会话的归属；未启用登录时双方都为空，视为同一主体。 */
    boolean ownedBy(AgentAction action, String userId) {
        return (Objects.equals(action.requestedBy(), normalize(userId)) || teamApprover(userId))
                && sessions.find(action.sessionId()).filter(this::inScope).isPresent();
    }

    boolean teamApprover(String userId) {
        return access.managed() && access.permissions(userId).contains(Permission.APPROVE);
    }

    boolean inScope(Session session) {
        return control.resourceScope() == null
                || (control.resourceScope().equals(session.scope())
                        && control.resourceNamespace().equals(session.targetNamespace()));
    }

    RiskBasedApprovalPolicy.Decision currentPolicy(AgentAction action) {
        return currentPolicy(action, ActionApproval.Stage.APPLY);
    }

    RiskBasedApprovalPolicy.Decision currentPolicy(AgentAction action, ActionApproval.Stage stage) {
        try {
            return approvalPolicy.decisionFor(action, stage);
        } catch (RiskBasedApprovalPolicy.PolicyChangedException ex) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT, ex.getMessage());
        }
    }

    void requireSamePolicy(AgentAction action, RiskBasedApprovalPolicy.Decision expected) {
        RiskBasedApprovalPolicy.Decision current = currentPolicy(action);
        if (!expected.equals(current)) {
            throw new ActionRequestException(ActionRequestException.Code.CONFLICT,
                    "风险或审批策略在审批期间发生变化，请重新检查计划");
        }
    }

    void requireCanApprove(AgentAction action, String userId, RiskBasedApprovalPolicy.Decision decision) {
        String principal = normalize(userId);
        if (!decision.requesterMayApprove() && Objects.equals(principal, action.requestedBy())) {
            throw new AgentAccess.Denied("高风险计划要求审批人与提议人分离");
        }
        if (!access.writeAllowed(principal)) {
            throw new AgentAccess.Denied("当前审批身份已撤权，或系统处于停写状态");
        }
    }

    List<ActionApproval> currentApprovals(AgentAction action, ActionApproval.Stage stage,
                                          RiskBasedApprovalPolicy.Decision decision) {
        List<ActionApproval> stored = actions.approvals(action.actionId(), stage, bindingVersion(action),
                bindingHash(action), decision.policyVersion());
        return stored.stream()
                .filter(approval -> (decision.requesterMayApprove()
                        || !Objects.equals(approval.approver(), action.requestedBy()))
                        && access.permissions(approval.approver()).contains(Permission.APPROVE)
                        && access.writeAllowed(approval.approver()))
                .toList();
    }

    ActionExecutionCommand command(AgentAction action, ActionExecutionCommand.Phase phase,
                                   String actor, RiskBasedApprovalPolicy.Decision decision) {
        String targetNamespace = sessions.find(action.sessionId()).map(Session::targetNamespace).orElse("");
        return ActionExecutionCommand.from(action, phase, actor, targetNamespace, decision.policyVersion());
    }

    static ActionApproval approval(AgentAction action, ActionApproval.Stage stage,
                                   RiskBasedApprovalPolicy.Decision decision, String userId) {
        return new ActionApproval(action.actionId(), stage, bindingVersion(action), bindingHash(action),
                decision.policyVersion(), normalize(userId), System.currentTimeMillis());
    }

    static int bindingVersion(AgentAction action) {
        return action.plan() == null ? ActionApproval.LEGACY_PLAN_VERSION : action.plan().planVersion();
    }

    static String bindingHash(AgentAction action) {
        return action.plan() == null ? ActionApproval.LEGACY_PLAN_HASH : action.plan().planHash();
    }

    static String normalize(String userId) {
        return userId == null || userId.isBlank() ? null : userId.trim();
    }

    static String failureText(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
