/**
 * Gateway 对外 HTTP 服务入口层：Netty 启动监听、连接准入与管理口/业务链分发。
 *
 * <pre>
 * 入口链路：
 *   GatewayHttpServer.builder(port)...build().start()
 *     → Netty Pipeline: HttpServerCodec → IdleCloser → KeepAlive → CorsHandler
 *     → GatewayHttpServerHandler:
 *         ├─ /_manage/**  → GatewayManageApi
 *         └─ 业务流量      → Semaphore 背压闸门 → DefaultFilterChain
 * </pre>
 */
package com.rover.gateway.core.server;
