/**
 * 异步无锁结构化访问日志引擎：提供基于 Netty 有界无锁 MPSC 队列的零阻塞日志采集、
 * 采样策略、敏感头脱敏以及 stdout / 滚动文件 / HTTP（含 OTLP Logs）批量刷盘输出目标。
 */
package com.rover.gateway.core.logging;
