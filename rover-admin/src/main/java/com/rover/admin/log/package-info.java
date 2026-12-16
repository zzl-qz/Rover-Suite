/**
 * 周期遥测采集与变更时间线观测层。
 *
 * <pre>
 *   PeriodicTask (rover-telemetry-collector)
 *     └─ TelemetryCollector
 *          ├─ TimelineObservationCollector → 采集路由 / 实例 / 白名单配置快照 → ChangeTimelineService
 *          ├─ collectHealth / collectInstanceHealth → 状态翻转写入 RecordStore (INSTANCE_EVENT)
 *          ├─ collectMetrics → Gateway / Nameserver 指标采样写入 RecordStore (METRICS_SAMPLE)
 *          └─ collectTraces  → 慢/错误链路按 traceId 有界去重写入 RecordStore (REQUEST_TRACE)
 * </pre>
 */
package com.rover.admin.log;
