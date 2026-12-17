/**
 * 零外部依赖的纯 Netty 4.1 异步非阻塞 RESP2 Redis 客户端。
 *
 * <p>同时服务于分布式集群限流（{@code evalShaOrLoad}）、分布式响应缓存（{@code getBytes}/{@code setExBytes}/{@code del}）
 * 以及多节点实时配置广播（{@code publish}/{@code subscribe}）。
 */
package com.rover.gateway.core.redis;
