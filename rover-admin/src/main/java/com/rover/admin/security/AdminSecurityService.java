package com.rover.admin.security;

import com.rover.common.util.Checks;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * 控制台实时账号授权、实例隔离写许可与停机停写守卫服务。
 */
@Service
public class AdminSecurityService implements AdminAccess {

    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_VIEWER = "VIEWER";
    private static final String ROLE_OPERATOR = "OPERATOR";
    private static final String ROLE_APPROVER = "APPROVER";
    private static final String ROLE_POLICY_ADMIN = "POLICY_ADMIN";

    private final AdminUserStore users;
    private final ReentrantLock writeGate = new ReentrantLock(true);

    private volatile boolean closing;

    public AdminSecurityService(AdminUserStore users) {
        this.users = Checks.isNotNull(users, () -> new IllegalArgumentException("AdminUserStore 不能为空"));
    }

    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void beginClosing() {
        closing = true;
    }

    /** 进程优雅停机期间拒绝新写入，避免控制面半途中断。 */
    public boolean writesStopped() {
        return closing;
    }

    @Override
    public boolean writeAllowed(String principal) {
        return permissions(principal).contains(Permission.APPROVE) && !writesStopped();
    }

    @Override
    public WritePermit acquireWritePermit(String principal) {
        writeGate.lock();
        boolean granted = false;
        try {
            if (writeAllowed(principal)) {
                granted = true;
                return writeGate::unlock;
            }
            return null;
        } finally {
            if (!granted) {
                writeGate.unlock();
            }
        }
    }

    @Override
    public Set<Permission> permissions(String principal) {
        AdminUserStore.Account account = users.account(principal);
        if (account == null || !account.enabled()) {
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

    /** 实例隔离/恢复影响实时流量，仅允许当前启用的系统管理员执行。 */
    public void requireInstanceIsolationManager(String principal) {
        AdminUserStore.Account account = users.account(principal);
        boolean allowed = account != null
                && account.enabled()
                && account.roles().contains(ROLE_ADMIN)
                && permissions(principal).contains(Permission.APPROVE)
                && !writesStopped();
        Checks.isTrue(
                allowed,
                () -> new AdminAccess.Denied("实例隔离和恢复仅允许系统管理员执行"));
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
        return users.saveAccount(username, password, roles, "default", enabled);
    }

    public boolean usingDefaultPassword() {
        return users.usesDefaultPassword();
    }

    public void changeOwnPassword(String username, String currentPassword, String newPassword) {
        users.changeOwnPassword(username, currentPassword, newPassword);
    }

    private static void addPermissionsForRole(String role, EnumSet<Permission> target) {
        switch (role) {
            case ROLE_ADMIN -> target.addAll(Set.of(Permission.values()));
            case ROLE_VIEWER, ROLE_OPERATOR -> target.add(Permission.READ);
            case ROLE_APPROVER -> target.addAll(Set.of(Permission.READ, Permission.APPROVE));
            case ROLE_POLICY_ADMIN -> target.addAll(Set.of(Permission.READ, Permission.POLICY_ADMIN));
            default -> { }
        }
    }
}
