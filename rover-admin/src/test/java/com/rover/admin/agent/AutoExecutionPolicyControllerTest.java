package com.rover.admin.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.rover.admin.security.AgentSecurityService;
import com.rover.agent.core.model.AutoExecutionPolicy;
import com.rover.agent.core.model.ResourceRef;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.port.RouteControlRoute;
import com.rover.agent.core.port.RouteControlState;
import com.rover.agent.core.port.RouteControlTarget;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AutoExecutionPolicyRepository;
import com.rover.agent.runtime.action.AgentActionService;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.agent.runtime.repository.JdbcAgentStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

class AutoExecutionPolicyControllerTest {

    private static final Authentication POLICY_ADMIN = UsernamePasswordAuthenticationToken.authenticated(
            "policy-admin", null, List.of());

    @Test
    void createWhenWritesStoppedReturnsSimplifiedChineseConflictMessage() {
        AutoExecutionPolicyRepository policies = mock(AutoExecutionPolicyRepository.class);
        RouteControlPort control = mock(RouteControlPort.class);
        AgentSecurityService security = mock(AgentSecurityService.class);
        AgentStore store = mock(AgentStore.class);
        AgentActionService actions = mock(AgentActionService.class);
        when(security.acquirePolicyPermit("policy-admin")).thenReturn(null);

        AutoExecutionPolicyController controller = new AutoExecutionPolicyController(
                policies, control, security, store, actions);

        ResponseEntity<?> response = controller.create(sampleRequest(), POLICY_ADMIN);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("CONFLICT", body.get("code"));
        assertEquals("系统停写中，不能创建预授权", body.get("message"));
    }

    @Test
    void createRejectsRouteWhenControlScopeIsNullWithoutNpe() {
        AutoExecutionPolicyRepository policies = mock(AutoExecutionPolicyRepository.class);
        RouteControlPort control = mock(RouteControlPort.class);
        AgentSecurityService security = mock(AgentSecurityService.class);
        AgentStore store = persistentHealthyStore(policies);
        AgentActionService actions = mock(AgentActionService.class);

        when(security.acquirePolicyPermit("policy-admin")).thenReturn((AgentAccess.WritePermit) () -> { });
        ResourceRef ref = new ResourceRef(
                new ResourceScope("org", "team", "prod"), "gw-1", "GATEWAY_ROUTE", "orders", "uid-1", 1);
        RouteControlRoute route = new RouteControlRoute(
                "orders",
                "/api/orders",
                "",
                List.of(
                        new RouteControlTarget("order-svc", "v1", 90),
                        new RouteControlTarget("order-svc", "v2", 10)),
                ref);
        when(control.state()).thenReturn(new RouteControlState(1, "", List.of(route)));
        when(control.resourceScope()).thenReturn(null);
        when(control.controlTargetId()).thenReturn("gw-1");

        AutoExecutionPolicyController controller = new AutoExecutionPolicyController(
                policies, control, security, store, actions);

        ResponseEntity<?> response = controller.create(sampleRequest(), POLICY_ADMIN);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("Gateway 未返回当前管理范围内的可信路由身份", body.get("message"));
    }

    @Test
    void autonomyHealthReportsPreauthorizedAndDegradedModes() {
        AutoExecutionPolicyRepository policies = mock(AutoExecutionPolicyRepository.class);
        RouteControlPort control = mock(RouteControlPort.class);
        when(control.resourceNamespace()).thenReturn("default");
        AgentSecurityService security = mock(AgentSecurityService.class);
        AgentStore store = persistentHealthyStore(policies);
        AgentActionService actions = mock(AgentActionService.class);

        long now = System.currentTimeMillis();
        ResourceRef ref = new ResourceRef(
                new ResourceScope("org", "team", "prod"), "gw-1", "GATEWAY_ROUTE", "orders", "uid-1", 1);
        AutoExecutionPolicy draft = AutoExecutionPolicy.create(
                "p-1", "default", ref, "order-svc", "v2", 5, 5, 10,
                Duration.ofMinutes(15).toMillis(), now + Duration.ofHours(1).toMillis(), "policy-admin", now);
        AutoExecutionPolicy enabled = draft.revise(true, 5, 5, draft.expiresAtMillis(), "policy-admin", now + 1);
        when(policies.list("default")).thenReturn(List.of(enabled));
        when(security.writesStopped()).thenReturn(false);

        AutoExecutionPolicyController controller = new AutoExecutionPolicyController(
                policies, control, security, store, actions);

        Map<?, ?> healthyBody = assertInstanceOf(Map.class, controller.autonomyHealth(POLICY_ADMIN));
        assertEquals(true, healthyBody.get("healthy"));
        assertEquals("PREAUTHORIZED", healthyBody.get("mode"));

        when(security.writesStopped()).thenReturn(true);
        Map<?, ?> degradedBody = assertInstanceOf(Map.class, controller.autonomyHealth(POLICY_ADMIN));
        assertEquals(false, degradedBody.get("healthy"));
        assertEquals("REQUIRE_APPROVAL", degradedBody.get("mode"));
        assertEquals("自动处置已降级：后续计划须人工审批，直至认证与效果数据恢复健康", degradedBody.get("message"));
    }

    @Test
    void autonomyHealthDistinguishesFreshClusterWithoutPoliciesFromDegradation() {
        AutoExecutionPolicyRepository policies = mock(AutoExecutionPolicyRepository.class);
        RouteControlPort control = mock(RouteControlPort.class);
        when(control.resourceNamespace()).thenReturn("default");
        AgentSecurityService security = mock(AgentSecurityService.class);
        AgentStore store = persistentHealthyStore(policies);
        AgentActionService actions = mock(AgentActionService.class);

        when(policies.list("default")).thenReturn(List.of());
        when(security.writesStopped()).thenReturn(false);

        AutoExecutionPolicyController controller = new AutoExecutionPolicyController(
                policies, control, security, store, actions);

        Map<?, ?> freshBody = assertInstanceOf(Map.class, controller.autonomyHealth(POLICY_ADMIN));
        assertEquals(false, freshBody.get("healthy"));
        assertEquals("REQUIRE_APPROVAL", freshBody.get("mode"));
        assertEquals("尚未启用自动处置策略，所有计划将按人工审批执行", freshBody.get("message"));
    }

    private static AgentStore persistentHealthyStore(AutoExecutionPolicyRepository policies) {
        AgentStore store = mock(AgentStore.class);
        JdbcAgentStore durable = mock(JdbcAgentStore.class);
        AgentActionRepository actionRepo = mock(AgentActionRepository.class);
        when(store.persistent()).thenReturn(true);
        when(store.durable()).thenReturn(durable);
        when(durable.healthy()).thenReturn(true);
        when(store.autoExecutionPolicies()).thenReturn(policies);
        when(store.actions()).thenReturn(actionRepo);
        when(actionRepo.byStatus(any(), anyInt())).thenReturn(List.of());
        return store;
    }

    private static AutoExecutionPolicyController.CreateRequest sampleRequest() {
        return new AutoExecutionPolicyController.CreateRequest(
                "policy-1",
                "orders",
                "order-svc",
                "v2",
                5.0,
                5.0,
                10.0,
                System.currentTimeMillis() + Duration.ofHours(1).toMillis());
    }
}
