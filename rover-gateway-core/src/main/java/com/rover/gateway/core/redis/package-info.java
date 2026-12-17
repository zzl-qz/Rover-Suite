/**
 * 基于 Lettuce（Netty 4.1 异步多路复用）的统一 Redis 客户端层与全局引用计数连接注册表。
 *
 * <p>同时服务于分布式集群限流（{@code evalShaOrLoad}）、分布式响应缓存（{@code getBytes}/{@code setExBytes}/{@code del}）
 * 以及多节点实时配置广播（{@code publish}/{@code subscribe}），支持单机、TLS、Sentinel 与 Cluster。
 */
package com.rover.gateway.core.redis;
