/**
 * 统一服务注册领域服务层：收敛 TCP 与 HTTP+JSON 双协议的实例注册、心跳续约、注销与连接断链清理。
 *
 * <pre>
 *   TCP Listener / NameserverClientApi
 *     └─ RegistrationService (校验 RegistrationOwner 归属权，防止旧 session 覆盖新实例)
 *          ├─ InMemoryServiceRegistry (原子写入并递增 service revision)
 *          ├─ PushService             (变更后向订阅方推送全量服务快照)
 *          └─ NameserverMetricsRegistry (记录注册/心跳/注销/剔除指标与事件)
 * </pre>
 */
package com.rover.nameserver.core.registration;
