package com.rover.agent.runtime.cluster;

import com.rover.common.util.Checks;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;

/**
 * Admin 集群分布式租约配置（对应 {@code rover.cluster.lease.*}）。
 */
public record ClusterLeaseProperties(
        boolean enabled,
        String nodeId,
        String defaultLeaseName,
        long leaseTtlMillis,
        long renewIntervalMillis) {

    public static final String DEFAULT_LEASE_NAME = "rover-admin-leader";
    public static final long DEFAULT_LEASE_TTL_SECONDS = 15L;
    public static final long DEFAULT_RENEW_INTERVAL_SECONDS = 5L;
    public static final long MIN_LEASE_TTL_MILLIS = 100L;
    public static final long MIN_RENEW_INTERVAL_MILLIS = 20L;

    public ClusterLeaseProperties {
        nodeId = (nodeId == null || nodeId.isBlank()) ? generateNodeId() : nodeId.strip();
        defaultLeaseName = (defaultLeaseName == null || defaultLeaseName.isBlank())
                ? DEFAULT_LEASE_NAME
                : defaultLeaseName.strip();
        Checks.isTrue(leaseTtlMillis >= MIN_LEASE_TTL_MILLIS,
                () -> new IllegalArgumentException(
                        "leaseTtlMillis 不能小于 " + MIN_LEASE_TTL_MILLIS + ": " + leaseTtlMillis));
        Checks.isTrue(renewIntervalMillis >= MIN_RENEW_INTERVAL_MILLIS,
                () -> new IllegalArgumentException(
                        "renewIntervalMillis 不能小于 " + MIN_RENEW_INTERVAL_MILLIS + ": " + renewIntervalMillis));
        Checks.isTrue(renewIntervalMillis < leaseTtlMillis,
                () -> new IllegalArgumentException(
                        "renewIntervalMillis (" + renewIntervalMillis
                                + ") 必须严格小于 leaseTtlMillis (" + leaseTtlMillis + ")"));
    }

    /** 默认配置：开启租约、TTL 15 秒、心跳续租间隔 5 秒、自动生成节点 ID。 */
    public static ClusterLeaseProperties defaults() {
        return ofSeconds(true, null, DEFAULT_LEASE_NAME, DEFAULT_LEASE_TTL_SECONDS, DEFAULT_RENEW_INTERVAL_SECONDS);
    }

    /** 以秒级参数构造配置（供 Spring {@code @Value} 与生产配置使用）。 */
    public static ClusterLeaseProperties ofSeconds(
            boolean enabled,
            String nodeId,
            String defaultLeaseName,
            long leaseTtlSeconds,
            long renewIntervalSeconds) {
        Checks.isTrue(leaseTtlSeconds >= 2L,
                () -> new IllegalArgumentException("leaseTtlSeconds 必须大于等于 2: " + leaseTtlSeconds));
        Checks.isTrue(renewIntervalSeconds >= 1L,
                () -> new IllegalArgumentException("renewIntervalSeconds 必须大于等于 1: " + renewIntervalSeconds));
        return new ClusterLeaseProperties(
                enabled,
                nodeId,
                defaultLeaseName,
                Math.multiplyExact(leaseTtlSeconds, 1_000L),
                Math.multiplyExact(renewIntervalSeconds, 1_000L));
    }

    /** 以毫秒级参数构造配置（适用于精细调优与快速故障切换测试）。 */
    public static ClusterLeaseProperties ofMillis(
            boolean enabled,
            String nodeId,
            String defaultLeaseName,
            long leaseTtlMillis,
            long renewIntervalMillis) {
        return new ClusterLeaseProperties(enabled, nodeId, defaultLeaseName, leaseTtlMillis, renewIntervalMillis);
    }

    public long leaseTtlSeconds() {
        return Math.max(1L, leaseTtlMillis / 1_000L);
    }

    public long renewIntervalSeconds() {
        return Math.max(1L, renewIntervalMillis / 1_000L);
    }

    /** 生成包含主机名与短随机串的默认节点标识。 */
    public static String generateNodeId() {
        String host = "admin";
        try {
            String hostName = InetAddress.getLocalHost().getHostName();
            if (hostName != null && !hostName.isBlank()) {
                host = hostName.strip().replaceAll("[^a-zA-Z0-9._-]", "-");
                if (host.length() > 48) {
                    host = host.substring(0, 48);
                }
            }
        } catch (UnknownHostException ignored) {
            // 无法解析本机主机名时沿用默认前缀
        }
        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
