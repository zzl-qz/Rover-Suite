/**
 * Nameserver 进程内事件模型定义。
 *
 * <p>将 Netty TCP 解码后的协议帧包装为强类型事件（{@code RegisterEvent}、{@code HeartbeatEvent}、
 * {@code UnregisterEvent}、{@code QueryEvent}、{@code SubscribeEvent}、{@code UnsubscribeEvent}、
 * {@code ChannelInactiveEvent}），由 {@code event.listener} 包中的监听器异步或同步消费。
 */
package com.rover.nameserver.core.event.model;
