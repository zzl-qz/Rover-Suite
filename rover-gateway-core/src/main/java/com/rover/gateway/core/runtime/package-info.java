/**
 * Gateway 运行时状态容器与协调器：
 *
 * <pre>
 *   GatewayRuntime              运行时门面（配置热更新、过滤链快照、在途闸门）
 *     ├─ RouteTableManager      路由版本化变更（幂等回执 → 乐观锁 → 预构建 → 事务落盘 → 原子发布）
 *     └─ StreamLifecycleCoordinator  长连接（SSE/WS）路由变更排空、实例隔离排空与发现周期对账
 * </pre>
 */
package com.rover.gateway.core.runtime;
