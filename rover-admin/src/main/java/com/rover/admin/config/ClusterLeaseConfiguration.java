package com.rover.admin.config;

import com.rover.admin.cluster.ClusterLeaseProperties;
import com.rover.admin.cluster.DistributedLeaseManager;
import com.rover.admin.cluster.JdbcDistributedLeaseManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Admin 控制面高可用分布式租约装配根（对应 {@code rover.cluster.lease.*}）。
 *
 * <p>默认启用基于标准 SQL（SQLite / MySQL / PostgreSQL / H2）的 {@link JdbcDistributedLeaseManager}，
 * 关闭租约时回退单机开箱即用实现；容器停机时自动调用 {@link DistributedLeaseManager#close()} 释放全部租约。
 * 放 config 包（非 web 包），不影响 {@code @WebMvcTest} 切片。
 */
@Configuration(proxyBeanMethods = false)
public class ClusterLeaseConfiguration {

    @Bean
    public ClusterLeaseProperties clusterLeaseProperties(
            @Value("${rover.cluster.lease.enabled:true}") boolean enabled,
            @Value("${rover.cluster.lease.node-id:}") String nodeId,
            @Value("${rover.cluster.lease.name:rover-admin-leader}") String leaseName,
            @Value("${rover.cluster.lease.ttl-seconds:15}") long leaseTtlSeconds,
            @Value("${rover.cluster.lease.renew-interval-seconds:5}") long renewIntervalSeconds) {
        return ClusterLeaseProperties.ofSeconds(
                enabled, nodeId, leaseName, leaseTtlSeconds, renewIntervalSeconds);
    }

    @Bean(destroyMethod = "close")
    public DistributedLeaseManager distributedLeaseManager(
            AdminProperties adminProperties,
            ClusterLeaseProperties clusterLeaseProperties) {
        if (!clusterLeaseProperties.enabled()) {
            DistributedLeaseManager standalone = DistributedLeaseManager.standalone(clusterLeaseProperties);
            standalone.start();
            return standalone;
        }
        JdbcDistributedLeaseManager manager = new JdbcDistributedLeaseManager(
                adminProperties.toDatabaseConfig(), clusterLeaseProperties);
        manager.start();
        return manager;
    }
}
