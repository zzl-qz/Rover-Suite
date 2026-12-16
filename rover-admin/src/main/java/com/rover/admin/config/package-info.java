/**
 * 管理端启动配置与存储装配层。
 *
 * <p>核心职责：
 * <ul>
 *   <li>{@link com.rover.admin.config.AdminProperties}：绑定 {@code rover.admin.*} 配置项（Gateway /
 *       Nameserver 管理口地址、认证 Token、受控范围 Scope、以及 SQLite / MySQL / PostgreSQL / H2 数据库配置）；</li>
 *   <li>{@link com.rover.admin.config.LogStoreConfiguration}：按 {@code DatabaseConfig} 装配
 *       {@link com.rover.common.log.RecordStore} 落盘记录库与后台遥测采集任务。</li>
 * </ul>
 *
 * <pre>
 *   application.yml / 环境变量
 *     └─ AdminProperties.toDatabaseConfig()
 *          ├─ LogStoreConfiguration  → RecordStore + TelemetryCollector
 *          ├─ AdminUserStore         → admin_user 表
 *          ├─ AgentSecurityService   → admin_agent_control / write_resume / token 表
 *          └─ AgentCompositionConfig → JdbcAgentStore (Agent 会话/任务/动作/审计)
 * </pre>
 */
package com.rover.admin.config;
