package com.rover.gateway.core.health;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 主动上游健康检查的不可变配置；默认关闭（{@code enabled = false}），未开启时零线程、零热路径开销。
 */
public record HealthCheckSettings(
        boolean enabled,
        Type type,
        String httpPath,
        long intervalMillis,
        int timeoutMillis,
        int unhealthyThreshold,
        int healthyThreshold,
        Set<Integer> expectedStatuses) {

    /** 主动探活协议类型。 */
    public enum Type {
        TCP,
        HTTP
    }

    public static final boolean DEFAULT_ENABLED = false;
    public static final Type DEFAULT_TYPE = Type.TCP;
    public static final String DEFAULT_HTTP_PATH = "/health";
    public static final long DEFAULT_INTERVAL_MILLIS = 5_000L;
    public static final long MIN_INTERVAL_MILLIS = 100L;
    public static final int DEFAULT_TIMEOUT_MILLIS = 1_500;
    public static final int MIN_TIMEOUT_MILLIS = 50;
    public static final int DEFAULT_UNHEALTHY_THRESHOLD = 3;
    public static final int DEFAULT_HEALTHY_THRESHOLD = 2;

    /** HTTP 探测默认合法状态码集合（200..299）。 */
    public static final Set<Integer> DEFAULT_EXPECTED_STATUSES = IntStream.rangeClosed(200, 299)
            .boxed()
            .collect(Collectors.toUnmodifiableSet());

    public HealthCheckSettings {
        type = type == null ? DEFAULT_TYPE : type;
        httpPath = normalizeHttpPath(httpPath);
        intervalMillis = intervalMillis <= 0L
                ? DEFAULT_INTERVAL_MILLIS
                : Math.max(MIN_INTERVAL_MILLIS, intervalMillis);
        timeoutMillis = timeoutMillis <= 0
                ? DEFAULT_TIMEOUT_MILLIS
                : Math.max(MIN_TIMEOUT_MILLIS, timeoutMillis);
        unhealthyThreshold = unhealthyThreshold <= 0 ? DEFAULT_UNHEALTHY_THRESHOLD : unhealthyThreshold;
        healthyThreshold = healthyThreshold <= 0 ? DEFAULT_HEALTHY_THRESHOLD : healthyThreshold;
        expectedStatuses = expectedStatuses == null || expectedStatuses.isEmpty()
                ? DEFAULT_EXPECTED_STATUSES
                : Set.copyOf(expectedStatuses);
    }

    /** 出厂默认配置（禁用主动健康检查）。 */
    public static HealthCheckSettings defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /** 判断 HTTP 探测响应状态码是否视为健康。 */
    public boolean isExpectedStatus(int statusCode) {
        return expectedStatuses.contains(statusCode);
    }

    private static String normalizeHttpPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_HTTP_PATH;
        }
        String trimmed = raw.trim();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    /** 具名建造器。 */
    public static final class Builder {
        private boolean enabled = DEFAULT_ENABLED;
        private Type type = DEFAULT_TYPE;
        private String httpPath = DEFAULT_HTTP_PATH;
        private long intervalMillis = DEFAULT_INTERVAL_MILLIS;
        private int timeoutMillis = DEFAULT_TIMEOUT_MILLIS;
        private int unhealthyThreshold = DEFAULT_UNHEALTHY_THRESHOLD;
        private int healthyThreshold = DEFAULT_HEALTHY_THRESHOLD;
        private Set<Integer> expectedStatuses = DEFAULT_EXPECTED_STATUSES;

        private Builder() {
        }

        private Builder(HealthCheckSettings source) {
            this.enabled = source.enabled;
            this.type = source.type;
            this.httpPath = source.httpPath;
            this.intervalMillis = source.intervalMillis;
            this.timeoutMillis = source.timeoutMillis;
            this.unhealthyThreshold = source.unhealthyThreshold;
            this.healthyThreshold = source.healthyThreshold;
            this.expectedStatuses = source.expectedStatuses;
        }

        public Builder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        public Builder type(Type value) {
            this.type = value;
            return this;
        }

        public Builder httpPath(String value) {
            this.httpPath = value;
            return this;
        }

        public Builder intervalMillis(long value) {
            this.intervalMillis = value;
            return this;
        }

        public Builder timeoutMillis(int value) {
            this.timeoutMillis = value;
            return this;
        }

        public Builder unhealthyThreshold(int value) {
            this.unhealthyThreshold = value;
            return this;
        }

        public Builder healthyThreshold(int value) {
            this.healthyThreshold = value;
            return this;
        }

        public Builder expectedStatuses(Set<Integer> value) {
            this.expectedStatuses = value;
            return this;
        }

        public HealthCheckSettings build() {
            return new HealthCheckSettings(
                    enabled,
                    type,
                    httpPath,
                    intervalMillis,
                    timeoutMillis,
                    unhealthyThreshold,
                    healthyThreshold,
                    expectedStatuses);
        }
    }
}
