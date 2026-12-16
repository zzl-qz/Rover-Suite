package com.rover.agent.runtime.llm;

import com.rover.agent.runtime.task.AgentRunBudget;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/** 只检查异常类型和结构化状态码；不解析或公开供应商响应正文。 */
public final class ModelFailures {

    private static final int MAX_RETRY_AFTER_SECONDS = 3600;

    private ModelFailures() {
    }

    public static String kind(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof ProviderIsolation.Rejected rejected) {
                return rejected.kind();
            }
            if (cause instanceof AgentRunBudget.LimitExceeded || cause instanceof CancellationException) {
                return "CANCELLED";
            }
            if (cause instanceof HttpTimeoutException
                    || cause instanceof InterruptedIOException
                    || cause instanceof TimeoutException) {
                return "TIMEOUT";
            }
            if (cause instanceof ConnectException
                    || cause instanceof UnknownHostException
                    || cause instanceof NoRouteToHostException
                    || cause instanceof IOException) {
                return "UNAVAILABLE";
            }
            Integer status = status(cause);
            if (status != null) {
                if (status == 401 || status == 403) {
                    return "AUTHENTICATION";
                }
                if (status == 429) {
                    return "RATE_LIMITED";
                }
                if (status >= 500) {
                    return "SERVER_ERROR";
                }
                if (status >= 400) {
                    return "INVALID_REQUEST";
                }
            }
            if (cause.getClass().getName().endsWith(".TransientAiException")) {
                return "UNAVAILABLE";
            }
        }
        return "ERROR";
    }

    private static Integer status(Throwable failure) {
        if (failure instanceof ModelProviderFailure typed) {
            return typed.status();
        }
        String name = failure.getClass().getName();
        if (!(name.startsWith("com.openai.errors.") || name.startsWith("org.springframework.web."))) {
            return null;
        }
        // SDK 版本不同但结构化状态接口稳定；运行层不依赖某个供应商 SDK 类型。
        for (String method : new String[]{"statusCode", "getStatusCode"}) {
            try {
                Object status = failure.getClass().getMethod(method).invoke(failure);
                if (status instanceof Number value) {
                    return value.intValue();
                }
                if (status != null) {
                    return ((Number) status.getClass().getMethod("value").invoke(status)).intValue();
                }
            } catch (ReflectiveOperationException | ClassCastException ignored) {
                // Try the next candidate accessor on the provider exception.
            }
        }
        return null;
    }

    public static int retryAfterSeconds(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof ModelProviderFailure typed) {
                return typed.retryAfterSeconds();
            }
            String name = cause.getClass().getName();
            if (!(name.startsWith("org.springframework.web.") || name.startsWith("com.openai.errors."))) {
                continue;
            }
            for (String getter : new String[]{"getHeaders", "headers"}) {
                try {
                    Object headers = cause.getClass().getMethod(getter).invoke(cause);
                    for (String method : new String[]{"getFirst", "values"}) {
                        try {
                            String headerName = method.equals("values") ? "retry-after" : "Retry-After";
                            Object value = headers.getClass().getMethod(method, String.class)
                                    .invoke(headers, headerName);
                            if (value instanceof List<?> values) {
                                value = values.isEmpty() ? null : values.get(0);
                            }
                            if (value instanceof String header) {
                                return parseRetryAfter(header);
                            }
                        } catch (ReflectiveOperationException ignored) {
                            // Try the next header accessor variant.
                        }
                    }
                } catch (ReflectiveOperationException | NullPointerException ignored) {
                    // Try the next headers getter variant.
                }
            }
        }
        return 0;
    }

    public static int parseRetryAfter(String header) {
        if (header == null) {
            return 0;
        }
        try {
            return (int) Math.min(MAX_RETRY_AFTER_SECONDS, Math.max(0, Long.parseLong(header.trim())));
        } catch (NumberFormatException ignored) {
            try {
                Instant target = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                long seconds = Duration.between(Instant.now(), target).getSeconds();
                return (int) Math.min(MAX_RETRY_AFTER_SECONDS, Math.max(0, seconds));
            } catch (DateTimeParseException invalid) {
                return 0;
            }
        }
    }
}
