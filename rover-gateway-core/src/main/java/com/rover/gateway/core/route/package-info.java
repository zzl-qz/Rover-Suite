/**
 * Gateway 路由领域模型与持久化：
 *
 * <pre>
 *   RouteConfig / RouteTarget   路由与灰度版本目标模型
 *   RouteMatcher                长前缀优先匹配与 UID 索引
 *   RouteValidator              清洗拷贝与静态/动态/超时规则校验
 *   WeightedTargetRouter        粘性键一致性灰度分流
 *   RouteOverlayStore / RouteOperationStore  路由快照与幂等操作回执同事务落盘
 *   RouteInstanceIsolationStore 路由代次级实例人工/Agent 隔离存储
 * </pre>
 */
package com.rover.gateway.core.route;
