package com.rover.admin.security;

import com.rover.admin.config.AdminProperties;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.common.util.Checks;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * 当前单进程的实时账号授权、生产写停/双人审批恢复控制及机器来源令牌门面。
 * 机器令牌秘密只在创建响应中返回一次。
 */
@Service
public class AgentSecurityService implements AgentAccess {

    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_VIEWER = "VIEWER";
    private static final String ROLE_OPERATOR = "OPERATOR";
    private static final String ROLE_APPROVER = "APPROVER";
    private static final String ROLE_POLICY_ADMIN = "POLICY_ADMIN";

    private final AdminUserStore users;
    private final RouteControlPort control;
    private final String alertOwner;
    private final Clock clock;
    private final AdminProperties properties;
    private final AgentStore store;
    private final SecurityJdbcSupport jdbc;
    private final WriteStopControl writeStopControl;
    private final MachineTokenStore machineTokens;
    private final ReentrantLock writeGate = new ReentrantLock(true);
    private final AtomicInteger admittedWrites = new AtomicInteger();

    @Value("${rover.agent.production-mode:false}")
    private boolean productionMode;

    @Value("${rover.agent.start-writes-stopped:false}")
    private boolean startWritesStopped;

    private volatile boolean closing;

    public record Machine(
            String id,
            String principal,
            String namespace,
            long expiresAtMillis,
            boolean revoked,
            String createdBy,
            String purpose) { }

    public record IssuedToken(String id, String principal, String token, long expiresAtMillis) { }

    public record WriteResumeState(
            boolean stopped,
            long generation,
            int approvals,
            int requiredApprovals,
            List<String> approvers,
            long expiresAtMillis) {
        public WriteResumeState {
            approvers = List.copyOf(approvers);
        }
    }

    @Autowired
    public AgentSecurityService(
            AdminProperties properties,
            AdminUserStore users,
            RouteControlPort control,
            @Value("${rover.agent.alerts.owner-user-id:}") String alertOwner,
            AgentStore store) {
        this(properties, users, control, alertOwner, Clock.systemUTC(), store);
    }

    AgentSecurityService(
            AdminProperties properties,
            AdminUserStore users,
            RouteControlPort control,
            String alertOwner,
            Clock clock) {
        this(properties, users, control, alertOwner, clock, null);
    }

    AgentSecurityService(
            AdminProperties properties,
            AdminUserStore users,
            RouteControlPort control,
            String alertOwner,
            Clock clock,
            AgentStore store) {
        this.users = users;
        this.properties = properties;
        this.control = control;
        this.alertOwner = alertOwner;
        this.clock = clock;
        this.store = store;
        this.jdbc = new SecurityJdbcSupport(properties.toDatabaseConfig(), control, clock);
        this.writeStopControl = new WriteStopControl(jdbc);
        this.machineTokens = new MachineTokenStore(jdbc);
    }

    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void beginClosing() {
        closing = true;
    }

    @PostConstruct
    void validateProduction() {
        if (startWritesStopped) {
            writeStopControl.markWritesStopped("STARTUP_WRITE_STOP", "system:startup", "启动停写失败");
            pausePreauthorizations("system:startup");
        }
        if (!productionMode) {
            return;
        }
        Checks.isTrue(
                !users.usesDefaultPassword(),
                () -> new IllegalStateException(
                        "生产模式禁止默认口令；首次建库请设置 ROVER_ADMIN_BOOTSTRAP_PASSWORD"));
        boolean missingAdminToken = properties.getAdminToken() == null || properties.getAdminToken().isBlank();
        boolean missingControlTarget = properties.getGatewayControlTargetId() == null
                || properties.getGatewayControlTargetId().isBlank();
        boolean localEnv = "local".equals(properties.getAgentEnvironmentId());
        Checks.isTrue(
                !missingAdminToken && !missingControlTarget && !localEnv,
                () -> new IllegalStateException("生产模式必须配置管理口凭证、稳定控制目标 ID 和明确环境"));
    }

    public synchronized boolean writesStopped() {
        if (closing) {
            return true;
        }
        return writeStopControl.isWritesStopped();
    }

    public void stopWrites(String actor, boolean stopped) {
        require(actor, Permission.MANAGE_SYSTEM);
        Checks.isTrue(
                stopped,
                () -> new IllegalStateException("恢复生产写入必须经过两名不同系统管理员审批"));
        boolean wasStopped = writesStopped();
        writeGate.lock();
        try {
            writeStopControl.markWritesStopped("WRITE_STOP_CHANGED", actor, "保存写停开关失败");
        } finally {
            writeGate.unlock();
        }
        if (!wasStopped) {
            pausePreauthorizations(actor);
        }
    }

    public synchronized boolean writeResumeApproverAllowed(String principal) {
        return isCurrentSystemManager(principal);
    }

    /** Two distinct, currently enabled system managers must approve the same stop generation within 15 minutes. */
    public WriteResumeState approveWriteResume(String actor, long outstandingActions) {
        writeGate.lock();
        try {
            requireCurrentSystemManager(actor);
            Checks.isTrue(
                    admittedWrites.get() <= 0,
                    () -> new IllegalStateException("仍有停写前已获准的 Gateway 请求在途；完成回读或对账后再审批恢复"));
            Checks.isTrue(
                    outstandingActions <= 0,
                    () -> new IllegalStateException(
                            "仍有 " + outstandingActions + " 条排队、执行中或待对账动作；先完成对账后再审批恢复"));
            return writeStopControl.approveResume(actor, this::isCurrentSystemManager);
        } finally {
            writeGate.unlock();
        }
    }

    public synchronized WriteResumeState writeResumeState() {
        return writeStopControl.readCurrentState(this::isCurrentSystemManager);
    }

    @Override
    public boolean writeAllowed(String principal) {
        return permissions(principal).contains(Permission.APPROVE) && !writesStopped();
    }

    @Override
    public boolean automatedWriteAllowed() {
        return !writesStopped() && store != null && store.persistent() && store.durable().healthy();
    }

    @Override
    public WritePermit acquireWritePermit(String principal, boolean automated) {
        return acquirePermit(() -> automated ? automatedWriteAllowed() : writeAllowed(principal));
    }

    public WritePermit acquirePolicyPermit(String principal) {
        return acquirePermit(() -> permissions(principal).contains(Permission.POLICY_ADMIN)
                && !writesStopped()
                && store != null
                && store.persistent()
                && store.durable().healthy());
    }

    @Override
    public Set<Permission> permissions(String principal) {
        AdminUserStore.Account account = users.account(principal);
        if (account == null || !account.enabled()) {
            return Set.of();
        }
        boolean matchesNamespace = Objects.equals(account.namespace(), control.resourceNamespace());
        boolean globalAdmin = account.namespace() == null && account.roles().contains(ROLE_ADMIN);
        if (!matchesNamespace && !globalAdmin) {
            return Set.of();
        }
        EnumSet<Permission> permissions = EnumSet.noneOf(Permission.class);
        for (String role : account.roles()) {
            addPermissionsForRole(role, permissions);
        }
        return Set.copyOf(permissions);
    }

    public AdminUserStore.Account account(String username) {
        return users.account(username);
    }

    /** Instance isolation/restore changes live traffic and is reserved for an enabled system administrator. */
    public void requireInstanceIsolationManager(String principal) {
        AdminUserStore.Account account = users.account(principal);
        boolean allowed = account != null
                && account.enabled()
                && account.roles().contains(ROLE_ADMIN)
                && (account.namespace() == null || Objects.equals(account.namespace(), control.resourceNamespace()))
                && permissions(principal).contains(Permission.APPROVE)
                && !writesStopped();
        Checks.isTrue(
                allowed,
                () -> new AgentAccess.Denied("实例隔离和恢复仅允许当前管理范围内的系统管理员执行"));
    }

    public List<AdminUserStore.Account> accounts(String actor) {
        require(actor, Permission.MANAGE_SYSTEM);
        return users.accounts();
    }

    public AdminUserStore.Account saveAccount(
            String actor,
            String username,
            String password,
            Set<String> roles,
            boolean enabled) {
        require(actor, Permission.MANAGE_SYSTEM);
        return users.saveAccount(username, password, roles, control.resourceNamespace(), enabled);
    }

    public synchronized IssuedToken issue(String actor, String name, Long expiresAtMillis) {
        return issue(actor, name, expiresAtMillis, MachineTokenStore.PURPOSE_ALERT);
    }

    public synchronized IssuedToken issue(String actor, String name, Long expiresAtMillis, String purpose) {
        require(actor, Permission.POLICY_ADMIN);
        return machineTokens.issue(actor, name, expiresAtMillis, purpose, this::requireHandler);
    }

    public synchronized Machine authenticate(String token) {
        return machineTokens.authenticate(token, this::requireHandler);
    }

    public synchronized List<Machine> machines(String actor) {
        require(actor, Permission.POLICY_ADMIN);
        return machineTokens.listAll();
    }

    public synchronized boolean revoke(String actor, String id) {
        require(actor, Permission.POLICY_ADMIN);
        return machineTokens.revoke(actor, id);
    }

    @PreDestroy
    public synchronized void close() {
        jdbc.close();
    }

    private void pausePreauthorizations(String actor) {
        if (store == null) {
            return;
        }
        long now = clock.millis();
        for (var policy : store.autoExecutionPolicies().list(control.resourceNamespace())) {
            if (!policy.enabled()) {
                continue;
            }
            try {
                var revised = policy.revise(
                        false,
                        policy.maxBeforeTrafficPercent(),
                        policy.maxTrafficShiftPercent(),
                        policy.expiresAtMillis(),
                        actor,
                        now);
                store.autoExecutionPolicies().save(revised, policy.version());
            } catch (RuntimeException failure) {
                throw new IllegalStateException("停写已生效，但暂停预授权失败；恢复该策略前必须人工核验", failure);
            }
        }
    }

    private void requireCurrentSystemManager(String principal) {
        Checks.isTrue(
                isCurrentSystemManager(principal),
                () -> new Denied("恢复写入审批要求当前有效的系统管理员权限"));
    }

    private boolean isCurrentSystemManager(String principal) {
        AdminUserStore.Account account = users.account(principal);
        return account != null
                && account.enabled()
                && account.roles().contains(ROLE_ADMIN)
                && (Objects.equals(account.namespace(), control.resourceNamespace()) || account.namespace() == null);
    }

    private WritePermit acquirePermit(BooleanSupplier allowed) {
        writeGate.lock();
        boolean granted = false;
        try {
            if (allowed.getAsBoolean()) {
                admittedWrites.incrementAndGet();
                granted = true;
                return () -> {
                    admittedWrites.decrementAndGet();
                    writeGate.unlock();
                };
            }
            return null;
        } finally {
            if (!granted) {
                writeGate.unlock();
            }
        }
    }

    public boolean usingDefaultPassword() {
        return users.usesDefaultPassword();
    }

    public void changeOwnPassword(String username, String currentPassword, String newPassword) {
        users.changeOwnPassword(username, currentPassword, newPassword);
    }

    private void requireHandler() {
        boolean validHandler = alertOwner != null
                && !alertOwner.isBlank()
                && permissions(alertOwner).contains(Permission.INVESTIGATE);
        Checks.isTrue(
                validHandler,
                () -> new Denied("机器告警必须配置有效的 rover.agent.alerts.owner-user-id，来源身份不能兼任默认处理账号"));
    }

    private static void addPermissionsForRole(String role, EnumSet<Permission> target) {
        switch (role) {
            case ROLE_ADMIN -> target.addAll(Set.of(Permission.values()));
            case ROLE_VIEWER -> target.add(Permission.READ);
            case ROLE_OPERATOR -> target.addAll(
                    Set.of(Permission.READ, Permission.INVESTIGATE, Permission.PROPOSE, Permission.INGEST));
            case ROLE_APPROVER -> target.addAll(Set.of(Permission.READ, Permission.APPROVE));
            case ROLE_POLICY_ADMIN -> target.addAll(Set.of(Permission.READ, Permission.POLICY_ADMIN));
            default -> { }
        }
    }
}
