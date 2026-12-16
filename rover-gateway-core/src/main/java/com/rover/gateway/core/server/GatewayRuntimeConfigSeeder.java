package com.rover.gateway.core.server;

import com.rover.gateway.core.config.GatewayRuntimeConfigKeys;
import com.rover.gateway.core.config.GatewayRuntimeConfigManager;
import com.rover.gateway.core.filter.FilterSettings;
import com.rover.gateway.core.filter.circuit.CircuitBreakerSettings;
import com.rover.gateway.core.filter.ratelimit.RateLimitSettings;

/** 将启动配置（超时、过滤、限流、熔断、观测开关）灌入运行时配置管理器。 */
final class GatewayRuntimeConfigSeeder {

    private GatewayRuntimeConfigSeeder() {
    }

    static GatewayRuntimeConfigManager seed(
            FilterSettings filterSettings,
            int requestTimeoutMillis,
            String loadBalanceStrategy,
            boolean metricsEnabled,
            int metricsWindowSeconds,
            boolean traceEnabled,
            long traceSlowThresholdMillis,
            double traceSampleRate) {
        GatewayRuntimeConfigManager configManager = new GatewayRuntimeConfigManager();
        configManager.seed(GatewayRuntimeConfigKeys.FILTER_ENABLED,
                String.valueOf(filterSettings == null || filterSettings.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.REQUEST_TIMEOUT_MILLIS,
                String.valueOf(requestTimeoutMillis));
        configManager.seed(GatewayRuntimeConfigKeys.LOAD_BALANCE_STRATEGY, loadBalanceStrategy);

        RateLimitSettings rateLimit = filterSettings == null
                ? new RateLimitSettings()
                : filterSettings.getRateLimit();
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_ENABLED,
                String.valueOf(rateLimit.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_ALGORITHM, rateLimit.getAlgorithm());
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_KEY, rateLimit.getKey());
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_PERMITS_PER_SECOND,
                String.valueOf(rateLimit.getPermitsPerSecond()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_BURST,
                String.valueOf(rateLimit.getBurst()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_LIMIT,
                String.valueOf(rateLimit.getLimit()));
        configManager.seed(GatewayRuntimeConfigKeys.RATE_LIMIT_WINDOW_SECONDS,
                String.valueOf(rateLimit.getWindowSeconds()));

        CircuitBreakerSettings circuitBreaker = filterSettings == null
                ? new CircuitBreakerSettings()
                : filterSettings.getCircuitBreaker();
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_ENABLED,
                String.valueOf(circuitBreaker.isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_FAILURE_THRESHOLD,
                String.valueOf(circuitBreaker.getFailureThreshold()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_OPEN_SECONDS,
                String.valueOf(circuitBreaker.getOpenSeconds()));
        configManager.seed(GatewayRuntimeConfigKeys.CIRCUIT_BREAKER_RECOVERY,
                circuitBreaker.getRecovery());

        configManager.seed(GatewayRuntimeConfigKeys.RETRY_ENABLED,
                String.valueOf(filterSettings != null && filterSettings.getRetry().isEnabled()));
        configManager.seed(GatewayRuntimeConfigKeys.METRICS_ENABLED,
                String.valueOf(metricsEnabled));
        configManager.seed(GatewayRuntimeConfigKeys.METRICS_WINDOW_SECONDS,
                String.valueOf(metricsWindowSeconds));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_ENABLED,
                String.valueOf(traceEnabled));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_SLOW_THRESHOLD_MILLIS,
                String.valueOf(traceSlowThresholdMillis));
        configManager.seed(GatewayRuntimeConfigKeys.TRACE_SAMPLE_RATE,
                String.valueOf(traceSampleRate));
        return configManager;
    }
}
