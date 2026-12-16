/**
 * Agent 端口适配器层：实现 {@code rover-agent-core} 的只读与受控写端口，
 * 把 Gateway / Nameserver 管理口 JSON 响应翻译为领域快照与确定性异常语义。
 *
 * <pre>
 *   rover-agent-runtime (Orchestrator / Tools / ActionService)
 *     ├─ 只读端口：AdminRouteReadAdapter / AdminInstanceReadAdapter / AdminMetricReadAdapter /
 *     │            AdminTraceReadAdapter / AdminEventReadAdapter / AdminConfigReadAdapter
 *     └─ 受控写端口：AdminRouteControlAdapter / AdminGatewayConfigActionAdapter
 *          └─ AdminConfigService → ManageHttpClient → Gateway / Nameserver /_manage/**
 * </pre>
 */
package com.rover.admin.agent.adapter;
