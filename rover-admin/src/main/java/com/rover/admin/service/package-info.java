/**
 * 管理端核心服务层：聚合 Gateway / Nameserver 旁路管理口读写并记录运维操作审计。
 *
 * <pre>
 *   AdminConfigController / Agent Adapters
 *     └─ AdminConfigService (统一服务门面)
 *          ├─ 写控制链路 (saveRoute / deleteRoute / adjustTargetWeight / rollbackRoutes /
 *          │             changeRouteInstanceIsolation / executeGatewayConfigAction / updateConfig)
 *          │    ├─ ManageHttpClient → Gateway / Nameserver /_manage/**
 *          │    └─ AdminAuditLogger → RecordStore (CONFIG_CHANGE / ROLLBACK / ERROR)
 *          └─ 只读观测链路
 *               ├─ AdminObservabilityReader → status / live / metrics / traces / instances / events / configs
 *               └─ AdminAuditLogger         → queryLogs (历史变更与采集记录检索)
 * </pre>
 */
package com.rover.admin.service;
