/**
 * Gateway 反向代理传输层：
 *
 * <pre>
 *   ProxyForwardFilter ──(ProxyOptions)──▶ HttpProxyClient
 *                                            ├─ HTTP / SSE  → NettyUpstreamClient（共 EventLoop 流式转发）
 *                                            ├─ WebSocket   → WebSocketProxyClient（独立非池化中继）
 *                                            └─ outbound=jdk → JDK HttpClient（HTTPS 上游回退）
 * </pre>
 * 附带 {@code StreamAdmission}（每 IP 并发与全局建连速率）与 {@code LongLivedRegistry}（活跃流登记表）。
 */
package com.rover.gateway.core.proxy;
