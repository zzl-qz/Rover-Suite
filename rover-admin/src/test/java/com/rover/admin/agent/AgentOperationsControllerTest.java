package com.rover.admin.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.rover.admin.config.AdminProperties;
import com.rover.admin.security.AgentSecurityService;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.GatewayConfigActionRepository;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.agent.runtime.repository.JdbcAgentStore;
import com.rover.agent.runtime.task.InvestigationTaskRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

class AgentOperationsControllerTest {

    private static final Authentication ADMIN = UsernamePasswordAuthenticationToken.authenticated(
            "ops-admin", null, List.of());

    @TempDir
    Path tempDir;

    @Test
    void healthReportsSqliteStorageTypeWhenPersistent() {
        AdminProperties props = new AdminProperties();
        props.getStorage().setType("sqlite");
        props.getStorage().setPath(tempDir.resolve("ops-sqlite").toString());

        AgentStore store = persistentStoreMock(true, 26);
        AgentOperationsController controller = newController(store, props);

        ResponseEntity<?> response = controller.health(ADMIN);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        AgentOperationsController.OperationStatus status = assertInstanceOf(
                AgentOperationsController.OperationStatus.class, response.getBody());
        assertTrue(status.persistent());
        assertEquals("SQLITE", status.storageType());
        assertTrue(status.healthy());
        assertEquals(26, status.schemaVersion());
    }

    @Test
    void healthReportsMysqlAndPostgresqlStorageTypesAndBlocksEmbeddedBackup() {
        AdminProperties mysqlProps = new AdminProperties();
        mysqlProps.getStorage().setType("mysql");
        mysqlProps.getStorage().setUrl("jdbc:mysql://127.0.0.1:3306/rover");

        AgentStore mysqlStore = persistentStoreMock(true, 26);
        AgentOperationsController mysqlController = newController(mysqlStore, mysqlProps);

        ResponseEntity<?> mysqlHealth = mysqlController.health(ADMIN);
        AgentOperationsController.OperationStatus mysqlStatus = assertInstanceOf(
                AgentOperationsController.OperationStatus.class, mysqlHealth.getBody());
        assertEquals("MYSQL", mysqlStatus.storageType());

        ResponseEntity<?> mysqlBackup = mysqlController.backup(ADMIN);
        assertEquals(HttpStatus.CONFLICT, mysqlBackup.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, mysqlBackup.getBody());
        assertEquals("BACKUP_UNSUPPORTED", body.get("code"));
        verify(mysqlStore.durable(), never()).backup(any());
        verify(mysqlStore.durable(), never()).appendAudit(any(), any(), any(), any(), any());

        AdminProperties pgProps = new AdminProperties();
        pgProps.getStorage().setType("pg");
        pgProps.getStorage().setUrl("jdbc:postgresql://127.0.0.1:5432/rover");

        AgentStore pgStore = persistentStoreMock(true, 26);
        AgentOperationsController pgController = newController(pgStore, pgProps);

        AgentOperationsController.OperationStatus pgStatus = assertInstanceOf(
                AgentOperationsController.OperationStatus.class, pgController.health(ADMIN).getBody());
        assertEquals("POSTGRESQL", pgStatus.storageType());
        assertEquals(HttpStatus.CONFLICT, pgController.backup(ADMIN).getStatusCode());
    }

    @Test
    void healthReportsMemoryStorageTypeAndGuardsResumeAuditBackupWhenNotPersistent() {
        AdminProperties props = new AdminProperties();
        props.getStorage().setType("sqlite");
        props.getStorage().setPath(tempDir.resolve("ops-memory").toString());

        AgentStore memoryStore = AgentStore.memory(10, 10, 10, 10, 10);
        AgentOperationsController controller = newController(memoryStore, props);

        ResponseEntity<?> health = controller.health(ADMIN);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, health.getStatusCode());
        AgentOperationsController.OperationStatus status = assertInstanceOf(
                AgentOperationsController.OperationStatus.class, health.getBody());
        assertFalse(status.persistent());
        assertEquals("MEMORY", status.storageType());
        assertFalse(status.healthy());
        assertEquals(0, status.schemaVersion());

        ResponseEntity<?> resume = assertInstanceOf(ResponseEntity.class, controller.resume(ADMIN));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resume.getStatusCode());

        ResponseEntity<?> audit = controller.audit(0, 50, ADMIN);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, audit.getStatusCode());

        ResponseEntity<?> backup = controller.backup(ADMIN);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, backup.getStatusCode());
    }

    @Test
    void auditClampsAfterAndLimitBounds() {
        AdminProperties props = new AdminProperties();
        props.getStorage().setType("sqlite");
        props.getStorage().setPath(tempDir.resolve("ops-audit").toString());

        AgentStore store = persistentStoreMock(true, 26);
        when(store.durable().audit(eq("default"), anyLong(), anyInt())).thenReturn(List.of());
        AgentOperationsController controller = newController(store, props);

        assertEquals(HttpStatus.OK, controller.audit(-10, 5000, ADMIN).getStatusCode());
        verify(store.durable()).audit("default", 0L, 1000);

        assertEquals(HttpStatus.OK, controller.audit(5, 0, ADMIN).getStatusCode());
        verify(store.durable()).audit("default", 5L, 1);
    }

    @Test
    void legacyH2BackupUsesZipExtension() {
        AdminProperties props = new AdminProperties();
        props.getStorage().setType("h2");
        props.getStorage().setPath(tempDir.resolve("ops-h2").toString());

        AgentStore store = persistentStoreMock(true, 26);
        AgentOperationsController controller = newController(store, props);

        AgentOperationsController.OperationStatus status = assertInstanceOf(
                AgentOperationsController.OperationStatus.class, controller.health(ADMIN).getBody());
        assertEquals("H2", status.storageType());

        ResponseEntity<?> backup = controller.backup(ADMIN);
        assertEquals(HttpStatus.OK, backup.getStatusCode());
        Map<?, ?> body = assertInstanceOf(Map.class, backup.getBody());
        assertTrue(String.valueOf(body.get("backupId")).endsWith(".zip"));
    }

    private AgentOperationsController newController(AgentStore store, AdminProperties props) {
        AgentSecurityService security = mock(AgentSecurityService.class);
        when(security.writeResumeState()).thenReturn(
                new AgentSecurityService.WriteResumeState(false, 0, 0, 2, List.of(), 0));
        when(security.writeResumeApproverAllowed("ops-admin")).thenReturn(true);

        RouteControlPort control = mock(RouteControlPort.class);
        when(control.resourceNamespace()).thenReturn("default");

        InvestigationTaskRegistry tasks = mock(InvestigationTaskRegistry.class);
        return new AgentOperationsController(store, security, control, tasks, props);
    }

    private static AgentStore persistentStoreMock(boolean healthy, int schemaVersion) {
        AgentStore store = mock(AgentStore.class);
        JdbcAgentStore durable = mock(JdbcAgentStore.class);
        AgentActionRepository actions = mock(AgentActionRepository.class);
        GatewayConfigActionRepository configActions = mock(GatewayConfigActionRepository.class);

        when(store.persistent()).thenReturn(true);
        when(store.durable()).thenReturn(durable);
        when(durable.healthy()).thenReturn(healthy);
        when(durable.schemaVersion()).thenReturn(schemaVersion);
        when(store.actions()).thenReturn(actions);
        when(store.gatewayConfigActions()).thenReturn(configActions);
        when(actions.byStatus(any(), anyInt())).thenReturn(List.of());
        when(configActions.byStatus(any(), anyInt())).thenReturn(List.of());
        return store;
    }
}
