package com.rover.admin.security;

/**
 * 由认证过滤器设置的当前请求审计主体，供账号变更与口令修改审计记录读取。
 */
public final class AuditActor implements AutoCloseable {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private final String previous;

    private AuditActor(String actor) {
        this.previous = CURRENT.get();
        CURRENT.set(actor);
    }

    public static AuditActor enter(String actor) {
        return new AuditActor(actor);
    }

    public static String current(String fallback) {
        return CURRENT.get() == null ? fallback : CURRENT.get();
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
