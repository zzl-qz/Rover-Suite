/**
 * Nameserver 事件监听器公共支撑层。
 *
 * <ul>
 *   <li>{@link com.rover.nameserver.core.event.support.NameserverServices}：聚合注册、订阅、推送、写确认等核心服务依赖；</li>
 *   <li>{@link com.rover.nameserver.core.event.support.NameserverChannelSupport}：封装 TCP 响应帧回写与异常处理；</li>
 *   <li>{@link com.rover.nameserver.core.event.support.NameserverTrace}：统一协议请求链路日志标识。</li>
 * </ul>
 */
package com.rover.nameserver.core.event.support;
