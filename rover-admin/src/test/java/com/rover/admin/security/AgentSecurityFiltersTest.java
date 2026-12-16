package com.rover.admin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.rover.agent.core.port.AgentAccess.Permission;
import org.junit.jupiter.api.Test;

class AgentSecurityFiltersTest {
    @Test
    void routeIsolationApiAllowsReadsButRestrictsWritesToSystemManagers() {
        assertEquals(Permission.READ, AgentSecurityFilters.permission("/api/routes/instances/isolations", "GET"));
        assertEquals(Permission.MANAGE_SYSTEM, AgentSecurityFilters.permission("/api/routes/instances/isolations", "POST"));
        assertEquals(Permission.MANAGE_SYSTEM, AgentSecurityFilters.permission("/api/agent/routes/instances/isolations", "GET"));
        assertEquals(Permission.MANAGE_SYSTEM, AgentSecurityFilters.permission("/api/agent/routes/instances/isolations", "POST"));
    }

    @Test
    void gatewayConfigProposalAndApprovalHaveSeparatePermissions() {
        assertEquals(Permission.PROPOSE, AgentSecurityFilters.permission("/api/agent/config-actions", "POST"));
        assertEquals(Permission.PROPOSE, AgentSecurityFilters.permission(
                "/api/agent/config-actions/sessions/s1/config-actions", "POST"));
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/config-actions/a1/approve", "POST"));
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/config-actions/a1/reconcile", "POST"));
        assertEquals(Permission.PROPOSE, AgentSecurityFilters.permission(
                "/api/agent/config-actions/a1/compensate", "POST"));
        assertEquals(Permission.READ, AgentSecurityFilters.permission(
                "/api/agent/config-actions/sessions/s1/compensation-eligibility", "GET"));
        assertEquals(Permission.READ, AgentSecurityFilters.permission("/api/agent/incidents/i1/case", "GET"));
        assertEquals(Permission.INVESTIGATE, AgentSecurityFilters.permission("/api/agent/incidents/i1/case", "POST"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/agent/knowledge/documents", "GET"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/agent/knowledge/documents", "POST"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/agent/knowledge/documents/incidents/i1/retrospectives", "POST"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission(
                "/api/agent/knowledge/resource-notes/orders/review", "POST"));
        assertEquals(Permission.READ, AgentSecurityFilters.permission(
                "/api/agent/config-actions/sessions/s1", "GET"));
        assertEquals(Permission.INVESTIGATE, AgentSecurityFilters.permission("/api/agent/sessions/s1", "PATCH"));
        assertEquals(Permission.INVESTIGATE, AgentSecurityFilters.permission("/api/agent/sessions/s1", "DELETE"));
    }

    // ---------------- IKVCMQ：/resolve 不能用 READ 权限放行 ----------------

    @Test
    void resolvingAnUncertainActionRequiresApproveNotRead() {
        // resolve 会把 UNCERTAIN → RECONCILING 并下发一次对账执行，属于写入口
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/actions/a1/resolve", "POST"));
        // 与同类写入口保持一致
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/actions/a1/approve", "POST"));
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/actions/a1/reject", "POST"));
        assertEquals(Permission.APPROVE, AgentSecurityFilters.permission(
                "/api/agent/actions/a1/rollback", "POST"));
        // reconcile 仍要求更高的系统管理权
        assertEquals(Permission.MANAGE_SYSTEM, AgentSecurityFilters.permission(
                "/api/agent/actions/a1/reconcile", "POST"));
    }

    @Test
    void readingActionsStillOnlyNeedsRead() {
        assertEquals(Permission.READ, AgentSecurityFilters.permission("/api/agent/actions/a1", "GET"));
        assertEquals(Permission.READ, AgentSecurityFilters.permission(
                "/api/agent/actions/sessions/s1", "GET"));
    }

    // ---------------- IKVCMR：模型配置守卫必须匹配真实路由 ----------------

    @Test
    void modelConfigRoutesRequirePolicyAdmin() {
        // 真实路由来自 AdminApiPaths.PREFIX + MODEL_CONFIG/TEST/VERIFY
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/model/config", "GET"),
                "只读账号不应读到模型配置与配置文件绝对路径");
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/model/config", "POST"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/model/test", "POST"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/model/verify", "POST"));
    }

    @Test
    void securityUserRoutesStillRequirePolicyAdmin() {
        assertEquals(Permission.MANAGE_SYSTEM, AgentSecurityFilters.permission("/api/agent/security/users", "GET"));
        assertEquals(Permission.POLICY_ADMIN, AgentSecurityFilters.permission("/api/agent/security/keys", "GET"));
    }
}
