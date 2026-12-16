package com.rover.admin.agent;

import com.rover.admin.config.AdminProperties;
import com.rover.admin.security.AgentSecurityService;
import com.rover.agent.core.model.ActionStatus;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.ConfigActionStatus;
import com.rover.agent.core.model.GatewayConfigAction;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.agent.runtime.task.InvestigationTaskRegistry;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 单 Admin 的运行管理；恢复备份必须停机执行，不能通过在线接口覆盖当前库。 */
@RestController
@RequestMapping("/api/agent/operations")
public class AgentOperationsController {

    private static final int SCOPED_QUERY_LIMIT = 1000;
    private static final int MAX_AUDIT_LIMIT = 1000;
    private static final String DEFAULT_BACKUP_PARENT = "./rover-logs";
    private static final String BACKUP_DIR_NAME = "backups";
    private static final String STORAGE_TYPE_MEMORY = "MEMORY";
    private static final String SCOPE_STATE_UNBOUND_ARCHIVE = "UNBOUND_ARCHIVE";
    private static final String AUDIT_BACKUP_REQUESTED = "BACKUP_REQUESTED";
    private static final String EXT_H2_BACKUP = ".zip";
    private static final String EXT_SQLITE_BACKUP = ".db";
    private static final String CODE_STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE";
    private static final String CODE_BACKUP_UNSUPPORTED = "BACKUP_UNSUPPORTED";

    private static final EnumSet<ActionStatus> OUTSTANDING_ACTION_STATUSES = EnumSet.of(
            ActionStatus.QUEUED,
            ActionStatus.EXECUTING,
            ActionStatus.VERIFYING,
            ActionStatus.UNCERTAIN,
            ActionStatus.RECONCILING,
            ActionStatus.ROLLBACK_QUEUED,
            ActionStatus.ROLLING_BACK);

    private static final EnumSet<ConfigActionStatus> OUTSTANDING_CONFIG_ACTION_STATUSES = EnumSet.of(
            ConfigActionStatus.PENDING_APPROVAL,
            ConfigActionStatus.QUEUED,
            ConfigActionStatus.EXECUTING,
            ConfigActionStatus.UNKNOWN,
            ConfigActionStatus.RECONCILE_QUEUED,
            ConfigActionStatus.RECONCILING);

    private final AgentStore store;
    private final AgentSecurityService security;
    private final RouteControlPort control;
    private final InvestigationTaskRegistry tasks;
    private final Path backups;
    private final DatabaseType databaseType;

    public AgentOperationsController(
            AgentStore store,
            AgentSecurityService security,
            RouteControlPort control,
            InvestigationTaskRegistry tasks,
            AdminProperties properties) {
        this.store = store;
        this.security = security;
        this.control = control;
        this.tasks = tasks;
        DatabaseConfig dbConfig = properties.toDatabaseConfig();
        this.databaseType = dbConfig.type();
        Path embeddedFile = dbConfig.embeddedFile();
        Path parentDir = embeddedFile != null && embeddedFile.toAbsolutePath().getParent() != null
                ? embeddedFile.toAbsolutePath().getParent()
                : Path.of(DEFAULT_BACKUP_PARENT).toAbsolutePath();
        this.backups = parentDir.resolve(BACKUP_DIR_NAME);
    }

    public record OperationStatus(
            boolean persistent,
            String storageType,
            boolean healthy,
            boolean writesStopped,
            boolean draining,
            long uncertainActions,
            int schemaVersion,
            AgentSecurityService.WriteResumeState writeResume,
            boolean canApproveWriteResume) { }

    @GetMapping
    public ResponseEntity<?> health(Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        boolean persistent = store.persistent();
        boolean healthy = persistent && store.durable().healthy();
        long uncertain = scopedActions(Set.of(ActionStatus.UNCERTAIN)).size()
                + scopedConfigActions(Set.of(ConfigActionStatus.UNKNOWN)).size();
        var status = new OperationStatus(
                persistent,
                persistent ? databaseType.name() : STORAGE_TYPE_MEMORY,
                healthy,
                security.writesStopped(),
                tasks.draining(),
                uncertain,
                persistent ? store.durable().schemaVersion() : 0,
                security.writeResumeState(),
                security.writeResumeApproverAllowed(actor.getName()));
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(status);
    }

    @PostMapping("/write-stop")
    public ResponseEntity<?> writeStop(Authentication actor) {
        security.stopWrites(actor.getName(), true);
        return health(actor);
    }

    @PostMapping("/resume-approval")
    public ResponseEntity<?> approveResume(Authentication actor) {
        if (!security.writeResumeApproverAllowed(actor.getName())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "恢复审批只允许当前有效的系统管理员"));
        }
        if (!isDurableHealthy()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "持久存储未就绪，保持停写"));
        }

        long outstandingRouteActions = store.sessions().listAll().stream()
                .filter(this::sessionInScope)
                .flatMap(session -> store.actions().bySession(session.sessionId()).stream())
                .filter(action -> OUTSTANDING_ACTION_STATUSES.contains(action.status()))
                .count();
        long outstandingConfigActions = scopedConfigActions(OUTSTANDING_CONFIG_ACTION_STATUSES).size();
        long outstanding = outstandingRouteActions + outstandingConfigActions;
        if (outstanding > 0) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "仍有 " + outstanding + " 条待执行或待对账动作；先完成对账后再审批恢复"));
        }

        try {
            security.approveWriteResume(actor.getName(), outstanding);
            return health(actor);
        } catch (IllegalStateException blocked) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", blocked.getMessage()));
        }
    }

    @PostMapping("/drain")
    public Object drain(Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        security.stopWrites(actor.getName(), true);
        tasks.beginDrain();
        return health(actor);
    }

    @PostMapping("/resume")
    public Object resume(Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        if (!isDurableHealthy()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "持久存储未就绪"));
        }
        tasks.resumeAccepting();
        // 恢复接任务与恢复写入分开操作，避免一次点击就重新放开生产变更。
        return health(actor);
    }

    @GetMapping("/audit")
    public ResponseEntity<?> audit(
            @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "100") int limit,
            Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        if (!isDurableHealthy()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("code", CODE_STORAGE_UNAVAILABLE, "message", "持久存储未就绪"));
        }
        long safeAfter = Math.max(0L, after);
        int safeLimit = Math.min(Math.max(limit, 1), MAX_AUDIT_LIMIT);
        return ResponseEntity.ok(store.durable().audit(control.resourceNamespace(), safeAfter, safeLimit));
    }

    @GetMapping("/legacy-sessions")
    public Object legacy(Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        return store.sessions().listAll().stream()
                .filter(session -> session.scope() == null)
                .toList();
    }

    @GetMapping("/legacy-sessions/{id}")
    public ResponseEntity<?> legacyDetail(@PathVariable String id, Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        var session = store.sessions().find(id)
                .filter(value -> value.scope() == null)
                .orElse(null);
        if (session == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of(
                "scopeState", SCOPE_STATE_UNBOUND_ARCHIVE,
                "session", session,
                "messages", store.messages().bySession(id),
                "tasks", store.tasks().findBySessionId(id),
                "actions", store.actions().bySession(id)));
    }

    @PostMapping("/backups")
    public ResponseEntity<?> backup(Authentication actor) {
        security.require(actor.getName(), Permission.MANAGE_SYSTEM);
        if (!isDurableHealthy()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("code", CODE_STORAGE_UNAVAILABLE, "message", "持久存储未就绪，无法执行备份"));
        }
        if (!databaseType.isEmbedded()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "code", CODE_BACKUP_UNSUPPORTED,
                    "message", "外置存储（" + databaseType.name() + "）不支持在线单文件备份，请使用数据库原生备份工具"));
        }
        String ext = databaseType == DatabaseType.H2 ? EXT_H2_BACKUP : EXT_SQLITE_BACKUP;
        String id = "agent-" + System.currentTimeMillis() + "-" + UUID.randomUUID() + ext;
        Path destination = backups.resolve(id);
        store.durable().appendAudit(
                AUDIT_BACKUP_REQUESTED, id, actor.getName(), control.resourceNamespace(), Map.of("id", id));
        store.durable().backup(destination);
        return ResponseEntity.ok(Map.of("backupId", id, "path", destination.toString()));
    }

    private boolean isDurableHealthy() {
        return store.persistent() && store.durable().healthy();
    }

    private List<AgentAction> scopedActions(Set<ActionStatus> statuses) {
        return store.actions().byStatus(statuses, SCOPED_QUERY_LIMIT).stream()
                .filter(action -> sessionIdInScope(action.sessionId()))
                .toList();
    }

    private List<GatewayConfigAction> scopedConfigActions(Set<ConfigActionStatus> statuses) {
        return store.gatewayConfigActions().byStatus(statuses, SCOPED_QUERY_LIMIT).stream()
                .filter(action -> sessionIdInScope(action.sessionId()))
                .toList();
    }

    private boolean sessionIdInScope(String sessionId) {
        return store.sessions().find(sessionId).map(this::sessionInScope).orElse(false);
    }

    private boolean sessionInScope(Session session) {
        return Objects.equals(control.resourceNamespace(), session.targetNamespace())
                && (control.resourceScope() == null
                        || Objects.equals(control.resourceScope(), session.scope()));
    }
}
