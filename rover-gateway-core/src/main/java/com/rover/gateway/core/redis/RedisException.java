package com.rover.gateway.core.redis;

/**
 * Redis 客户端异步调用异常：区分服务端错误（含 {@code NOSCRIPT}）、命令超时与传输/协议故障。
 */
public class RedisException extends RuntimeException {

    private static final String NOSCRIPT_PREFIX = "NOSCRIPT";

    private final boolean serverError;
    private final boolean timeout;

    public RedisException(String message) {
        this(message, null, false, false);
    }

    public RedisException(String message, Throwable cause) {
        this(message, cause, false, false);
    }

    private RedisException(String message, Throwable cause, boolean serverError, boolean timeout) {
        super(message, cause);
        this.serverError = serverError;
        this.timeout = timeout;
    }

    /** 构造 Redis 服务端返回的 {@code -ERR} / {@code -NOSCRIPT} 等错误响应异常。 */
    public static RedisException serverError(String message) {
        return new RedisException(message == null ? "Redis server error" : message, null, true, false);
    }

    /** 构造命令或连接超时异常。 */
    public static RedisException timeout(String message) {
        return new RedisException(message, null, false, true);
    }

    /** 是否来自 Redis 服务端错误帧（RESP2 {@code '-'}）。 */
    public boolean isServerError() {
        return serverError;
    }

    /** 是否为超时异常。 */
    public boolean isTimeout() {
        return timeout;
    }

    /** 是否为 Redis {@code NOSCRIPT} 脚本未缓存错误，用于触发 {@code EVALSHA -> EVAL} 自动回退。 */
    public boolean isNoScript() {
        if (!serverError) {
            return false;
        }
        String msg = getMessage();
        return msg != null && msg.startsWith(NOSCRIPT_PREFIX);
    }
}
