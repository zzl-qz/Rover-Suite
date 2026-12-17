package com.rover.admin.security;

import java.util.Set;

/**
 * 控制台实时权限判定抽象：按当前持久化账号角色实时授权，
 * 并在实例隔离等高风险写操作前提供有界写入许可。
 */
public interface AdminAccess {

    enum Permission {
        READ,
        APPROVE,
        POLICY_ADMIN,
        MANAGE_SYSTEM
    }

    Set<Permission> permissions(String principal);

    default void require(String principal, Permission permission) {
        if (!permissions(principal).contains(permission)) {
            throw new Denied("当前身份没有 " + permission + " 权限");
        }
    }

    default boolean writeAllowed(String principal) {
        return permissions(principal).contains(Permission.APPROVE);
    }

    default WritePermit acquireWritePermit(String principal) {
        return writeAllowed(principal) ? () -> { } : null;
    }

    @FunctionalInterface
    interface WritePermit extends AutoCloseable {
        @Override
        void close();
    }

    final class Denied extends RuntimeException {
        public Denied(String message) {
            super(message);
        }
    }
}
