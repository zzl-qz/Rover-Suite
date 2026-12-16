package com.rover.admin.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.ActionType;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.AgentMessage;
import com.rover.agent.core.model.ConfigActionIntent;
import com.rover.agent.core.model.ConfigActionStatus;
import com.rover.agent.core.model.GatewayConfigAction;
import com.rover.agent.core.model.MessageRole;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.SessionStatus;
import com.rover.agent.core.model.TaskStatus;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.model.WeightRequestUnit;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.runtime.AgentOrchestrator;
import com.rover.agent.runtime.metrics.AgentMetrics;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.agent.runtime.task.TaskRetirement;
import com.rover.agent.runtime.task.WorkspaceRetention;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

class AgentControllerTest {

    private static final ResourceScope SCOPE = new ResourceScope("local", "operators", "local");
    private static final String NAMESPACE = "default";
    private static final String PLAN_HASH = "a".repeat(64);

    private static final Authentication ALICE = UsernamePasswordAuthenticationToken.authenticated(
            "alice", null, List.of());
    private static final Authentication VIEWER = UsernamePasswordAuthenticationToken.authenticated(
            "viewer", null, List.of());

    @TempDir
    Path tempDir;

    private AgentStore store;
    private AgentOrchestrator orchestrator;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        store = AgentStore.file(tempDir.resolve("agent-controller-test").toString());
        orchestrator = mock(AgentOrchestrator.class);
        AgentAccess access = principal -> "viewer".equals(principal)
                ? Set.of(AgentAccess.Permission.READ)
                : Set.of(AgentAccess.Permission.READ, AgentAccess.Permission.INVESTIGATE);
        TaskRetirement retirement = new TaskRetirement() {
            @Override
            public boolean hasActiveTasksInSession(String sessionId) {
                return store.tasks().findBySessionId(sessionId).stream().anyMatch(t -> t.status().active());
            }

            @Override
            public boolean hasActiveTasksInIncident(String incidentId) {
                return false;
            }

            @Override
            public int retireBySession(String sessionId) {
                return store.tasks().removeBySession(sessionId);
            }

            @Override
            public int retireByIncident(String incidentId) {
                return 0;
            }
        };
        WorkspaceRetention retention = new WorkspaceRetention(
                store.sessions(),
                store.incidents(),
                store.messages(),
                retirement,
                store.actions(),
                store.gatewayConfigActions(),
                200,
                500,
                2000);
        controller = new AgentController(orchestrator, AgentMetrics.NOOP, access, store, retention, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void renameSessionUpdatesTitleAndWritesAuditLog() {
        Session session = saveOwnedSession("s-rename", "alice", "旧标题");

        ResponseEntity<?> response = controller.renameSession(
                session.sessionId(), ALICE, new AgentController.SessionRequest("  新排查标题  "));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Session updated = assertInstanceOf(Session.class, response.getBody());
        assertEquals("新排查标题", updated.title());
        assertEquals("新排查标题", store.sessions().find("s-rename").orElseThrow().title());
        assertTrue(store.durable().audit(NAMESPACE, 0, 50).stream()
                .anyMatch(row -> "SESSION_RENAMED".equals(row.kind())
                        && "s-rename".equals(row.aggregateId())
                        && "alice".equals(row.actor())));
    }

    @Test
    void renameSessionRejectsInvalidTitlesMissingPermissionAndForeignSessions() {
        saveOwnedSession("s-1", "alice", "初始标题");

        assertEquals(HttpStatus.UNAUTHORIZED,
                controller.renameSession("s-1", null, new AgentController.SessionRequest("有效")).getStatusCode());
        assertThrows(AgentAccess.Denied.class, () ->
                controller.renameSession("s-1", VIEWER, new AgentController.SessionRequest("有效")));
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.renameSession("s-1", ALICE, new AgentController.SessionRequest("   ")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.renameSession("s-1", ALICE, new AgentController.SessionRequest("x".repeat(61)))
                        .getStatusCode());

        when(orchestrator.session("s-missing", "alice")).thenReturn(Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND,
                controller.renameSession("s-missing", ALICE, new AgentController.SessionRequest("有效"))
                        .getStatusCode());
    }

    @Test
    void deleteSessionRemovesIdleSessionAndAppendsAuditLog() {
        Session session = saveOwnedSession("s-idle", "alice", "可删除会话");
        store.messages().save(new AgentMessage("m-1", session.sessionId(), MessageRole.USER, "hello", 10L, null));
        store.tasks().save(task("t-done", session.sessionId(), TaskStatus.COMPLETED));
        AgentAction settled = action("a-done", session.sessionId(), ActionStatus.REJECTED);
        store.actions().save(settled);

        ResponseEntity<?> response = controller.deleteSession(session.sessionId(), ALICE);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals(true, body.get("deleted"));
        assertEquals("s-idle", body.get("sessionId"));
        assertTrue(store.sessions().find("s-idle").isEmpty());
        assertTrue(store.messages().bySession("s-idle").isEmpty());
        assertTrue(store.durable().audit(NAMESPACE, 0, 50).stream()
                .anyMatch(row -> "SESSION_DELETED".equals(row.kind())
                        && "s-idle".equals(row.aggregateId())
                        && "alice".equals(row.actor())));
    }

    @Test
    void deleteSessionBlocksWhenTaskIsRunning() {
        Session session = saveOwnedSession("s-running", "alice", "运行中会话");
        store.tasks().save(task("t-run", session.sessionId(), TaskStatus.RUNNING));

        ResponseEntity<?> response = controller.deleteSession(session.sessionId(), ALICE);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("SESSION_TASK_RUNNING", body.get("code"));
        assertEquals("t-run", body.get("taskId"));
        assertTrue(store.sessions().find("s-running").isPresent());
    }

    @Test
    void deleteSessionBlocksWhenRouteActionIsPendingOrUncertain() {
        Session session = saveOwnedSession("s-pending-action", "alice", "待审批动作");
        store.actions().save(action("a-pending", session.sessionId(), ActionStatus.PENDING_APPROVAL));

        ResponseEntity<?> response = controller.deleteSession(session.sessionId(), ALICE);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("SESSION_HAS_PENDING_ACTIONS", body.get("code"));
        assertTrue(store.sessions().find("s-pending-action").isPresent());
    }

    @Test
    void deleteSessionBlocksWhenActionVerificationIsStillObserving() {
        Session session = saveOwnedSession("s-unverified", "alice", "核验中动作");
        AgentAction applied = action("a-applied", session.sessionId(), ActionStatus.SUCCESS);
        store.actions().save(applied);
        long now = System.currentTimeMillis();
        ActionEffectVerification observing = new ActionEffectVerification(
                applied.actionId(),
                ActionEffectVerification.Phase.APPLY,
                1,
                PLAN_HASH,
                ActionEffectVerification.State.OBSERVING,
                ActionEffectVerification.Outcome.PENDING,
                now - 10_000,
                now - 5_000,
                now + 30_000,
                now + 300_000,
                0,
                0,
                Map.of("errorRate", 0.1),
                Map.of(),
                List.of(),
                List.of(),
                0);
        store.effectVerifications().save(observing);

        ResponseEntity<?> response = controller.deleteSession(session.sessionId(), ALICE);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("SESSION_HAS_UNVERIFIED_ACTIONS", body.get("code"));
        assertTrue(store.sessions().find("s-unverified").isPresent());
    }

    @Test
    void deleteSessionBlocksWhenGatewayConfigActionIsNonTerminal() {
        Session session = saveOwnedSession("s-cfg", "alice", "配置变更中");
        long now = System.currentTimeMillis();
        ConfigActionIntent intent = new ConfigActionIntent(
                ConfigActionIntent.ALLOWED_KEY, "0", "1", SCOPE, "gw-1", NAMESPACE);
        GatewayConfigAction pending = new GatewayConfigAction(
                "cfg-1",
                session.sessionId(),
                null,
                null,
                "alice",
                intent,
                intent.intentHash(),
                "policy-v1",
                List.of(),
                "op-cfg-1",
                ConfigActionStatus.PENDING_APPROVAL,
                null,
                now,
                now,
                now + 60_000,
                0);
        store.gatewayConfigActions().save(pending);

        ResponseEntity<?> response = controller.deleteSession(session.sessionId(), ALICE);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        assertEquals("SESSION_HAS_PENDING_CONFIG_ACTIONS", body.get("code"));
        assertTrue(store.sessions().find("s-cfg").isPresent());
    }

    @Test
    void deleteSessionRequiresAuthPermissionAndOwnership() {
        saveOwnedSession("s-own", "alice", "权限测试");

        assertEquals(HttpStatus.UNAUTHORIZED, controller.deleteSession("s-own", null).getStatusCode());
        assertThrows(AgentAccess.Denied.class, () -> controller.deleteSession("s-own", VIEWER));

        when(orchestrator.session("s-other", "alice")).thenReturn(Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND, controller.deleteSession("s-other", ALICE).getStatusCode());
    }

    private Session saveOwnedSession(String id, String userId, String title) {
        long now = System.currentTimeMillis();
        Session session = new Session(
                id, userId, title, null, SessionStatus.ACTIVE, now, now, List.of(), SCOPE, NAMESPACE);
        store.sessions().save(session);
        when(orchestrator.session(id, userId)).thenReturn(Optional.of(session));
        return session;
    }

    private static TaskView task(String taskId, String sessionId, TaskStatus status) {
        return new TaskView(
                taskId, sessionId, null, status, null, "/api/orders",
                ResourceTarget.route("/api/orders"), "why?", 100L, status.terminal() ? 200L : 0L,
                List.of(), null, null, null);
    }

    private static AgentAction action(String actionId, String sessionId, ActionStatus status) {
        long now = System.currentTimeMillis();
        return new AgentAction(
                actionId, sessionId, null, null,
                ActionType.ADJUST_ROUTE_TARGET_WEIGHT, status,
                "orders", "/api/orders", "order-svc", "v2",
                10, 0, 0, WeightRequestUnit.RAW_WEIGHT, 10, 0, 1,
                "op-" + actionId, null, null, "alice", null, 0,
                List.of(), "test", "ok", now, now);
    }
}
