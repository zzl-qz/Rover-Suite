/**
 * 面向非 Java 服务提供方（Go / Python / Node.js / PHP / C++）的轻量 HTTP+JSON 注册 API。
 *
 * <pre>
 *   POST /v1/client/instances/{register | heartbeat | unregister}
 *     └─ NameserverClientApi (Bearer 鉴权 + 64KiB 请求体上限 + 参数/UUID 校验)
 *          └─ RegistrationService (与 TCP 协议共享同一注册规则与租约模型)
 * </pre>
 */
package com.rover.nameserver.core.clientapi;
