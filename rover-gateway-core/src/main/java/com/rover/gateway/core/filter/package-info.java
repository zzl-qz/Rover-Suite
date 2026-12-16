/**
 * Gateway 四段式过滤器链基础设施：
 *
 * <pre>
 *   AccessLog (MIN+100) → Metrics (MIN+200)
 *     → 1. RouteMatchFilter     (MIN+250)  路由匹配前置，挂上 RouteConfig
 *     → 2. RateLimit / 业务插件  (MIN+300~) 治理与扩展过滤器（可直接读取命中路由）
 *     → 3. UpstreamSelectFilter (MAX-100)  灰度选版本 + 发现 + 隔离/熔断 + LB（委托 UpstreamSelector）
 *     → 4. ProxyForwardFilter   (MAX)      流式转发 + 连接失败同版本换台重试
 * </pre>
 */
package com.rover.gateway.core.filter;
