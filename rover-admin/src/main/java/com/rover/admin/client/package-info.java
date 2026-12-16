/**
 * 面向 Gateway / Nameserver 旁路管理口的统一 HTTP 客户端层。
 *
 * <p>核心组件：
 * <ul>
 *   <li>{@link com.rover.admin.client.ManageHttpClient}：封装超时控制、管理口 Bearer Token 注入与 JSON 编解码；</li>
 *   <li>{@link com.rover.admin.client.ManageApiCallException}：区分“无响应/超时（statusCode=0）”、“4xx 明确拒绝”与“5xx 服务端异常”，
 *       支撑上层路由与配置动作的幂等回查与对账语义。</li>
 * </ul>
 */
package com.rover.admin.client;
