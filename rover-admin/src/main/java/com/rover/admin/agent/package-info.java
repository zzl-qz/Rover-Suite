/**
 * Ops Agent 在 Admin 进程内的 Web 接口与 Spring 装配层。
 *
 * <pre>
 *   控制台 / 告警源 / 发布源
 *     ├─ AgentController               (/api/agent/sessions, /tasks, /events/ingest, SSE 事件流)
 *     ├─ AgentActionController         (/api/agent/actions/** 权重变更审批、执行、回滚与对账)
 *     ├─ AgentPlanController           (/api/agent/v1/plans/** 不可变计划版本读取与修订)
 *     ├─ GatewayConfigActionController (/api/agent/config-actions/** 受限配置变更审批与补偿)
 *     ├─ AutoExecutionPolicyController (/api/agent/policies/autonomous/** 预授权策略与健康态)
 *     ├─ ChangeTimelineController      (/api/agent/releases/ingest, /timeline 变更时间线)
 *     ├─ IncidentCaseController        (/api/agent/incidents/{id}/case 事件全景档案)
 *     ├─ KnowledgeDocumentController   (/api/agent/knowledge/documents/** 知识库与复盘草稿审批)
 *     ├─ ResourceNoteReviewController  (/api/agent/knowledge/resource-notes/** 历史结论人工复核)
 *     ├─ AgentAssetController          (/api/agent/assets 受控路由资产清单)
 *     └─ AgentOperationsController     (/api/agent/operations/** 写停、双人恢复审批、排空、备份、审计)
 * </pre>
 *
 * <p>{@link com.rover.admin.agent.AgentCompositionConfiguration} 与
 * {@link com.rover.admin.agent.TelemetryConnectorConfiguration} 负责将 {@code rover-agent-runtime}
 * 编排引擎与 {@code com.rover.admin.agent.adapter} 端口适配器装配在一起。
 */
package com.rover.admin.agent;
