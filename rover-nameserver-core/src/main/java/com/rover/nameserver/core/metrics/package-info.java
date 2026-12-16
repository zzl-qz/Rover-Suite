/**
 * Nameserver 运行指标与近期生命周期事件采集层。
 *
 * <p>{@link com.rover.nameserver.core.metrics.NameserverMetricsRegistry} 统计注册/心跳/注销/超时剔除/推送计数、
 * TCP 活跃连接数、JVM 状态以及固定容量的近期生命周期事件环，供旁路 HTTP 管理口与 Admin 控制台读取。
 */
package com.rover.nameserver.core.metrics;
