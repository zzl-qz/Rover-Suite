package com.rover.agent.runtime.repository;

import com.rover.agent.core.event.TaskEventType;
import com.rover.agent.runtime.repository.AgentSchemaMigrations.Migration;
import java.util.List;

/**
 * Agent 存储库 v15..v26 治理、自治策略、配置动作与知识复盘 Schema 迁移定义。
 * 与 {@link AgentSchemaMigrations} 中的核心 v1..v14 迁移按版本号连续拼接执行。
 */
final class AgentSchemaGovernanceMigrations {

    private AgentSchemaGovernanceMigrations() { }

    static List<Migration> migrations() {
        return List.of(
                migrationV15(),
                migrationV16(),
                migrationV17(),
                migrationV18(),
                migrationV19(),
                migrationV20(),
                migrationV21(),
                migrationV22(),
                migrationV23(),
                migrationV24(),
                migrationV25(),
                migrationV26());
    }

    private static String taskEventTypeBackfillSql() {
        StringBuilder sql = new StringBuilder("UPDATE agent_task_outbox SET event_type=CASE ");
        for (TaskEventType type : TaskEventType.values()) {
            if (type != TaskEventType.SNAPSHOT) {
                sql.append("WHEN event_json LIKE '%\"type\":\"").append(type.name())
                        .append("\"%' THEN '").append(type.name()).append("' ");
            }
        }
        return sql.append("ELSE event_type END WHERE event_type='SNAPSHOT'").toString();
    }

    private static Migration migrationV15() {
        return new Migration(15, "alert delivery idempotency receipts and active lifecycle",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_alert_delivery ("
                                + "source_id VARCHAR(128) NOT NULL, "
                                + "delivery_id VARCHAR(128) NOT NULL, "
                                + "alert_key VARCHAR(256) NOT NULL, "
                                + "event_state VARCHAR(16) NOT NULL, "
                                + "payload_fingerprint VARCHAR(64) NOT NULL, "
                                + "generation BIGINT NOT NULL, "
                                + "session_id VARCHAR(64), "
                                + "incident_id VARCHAR(64), "
                                + "task_id VARCHAR(64), "
                                + "accepted_at BIGINT NOT NULL, "
                                + "PRIMARY KEY(source_id,delivery_id))",
                        "CREATE TABLE IF NOT EXISTS agent_alert_lifecycle ("
                                + "source_id VARCHAR(128) NOT NULL, "
                                + "alert_key VARCHAR(256) NOT NULL, "
                                + "active BOOLEAN NOT NULL, "
                                + "path VARCHAR(512) NOT NULL, "
                                + "generation BIGINT NOT NULL, "
                                + "session_id VARCHAR(64), "
                                + "incident_id VARCHAR(64), "
                                + "task_id VARCHAR(64), "
                                + "last_state VARCHAR(16) NOT NULL, "
                                + "last_fingerprint VARCHAR(64), "
                                + "updated_at BIGINT NOT NULL, "
                                + "PRIMARY KEY(source_id,alert_key))",
                        "CREATE INDEX IF NOT EXISTS idx_alert_delivery_accepted "
                                + "ON agent_alert_delivery(accepted_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV16() {
        return new Migration(16, "versioned narrowly scoped autonomous action policies",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_auto_policy ("
                                + "policy_id VARCHAR(64) NOT NULL, "
                                + "policy_version BIGINT NOT NULL, "
                                + "target_namespace VARCHAR(128) NOT NULL, "
                                + "enabled BOOLEAN NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "updated_at BIGINT NOT NULL, "
                                + "PRIMARY KEY(policy_id,policy_version))",
                        "CREATE INDEX IF NOT EXISTS idx_agent_auto_policy_target "
                                + "ON agent_auto_policy(target_namespace,enabled,policy_id,policy_version)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV17() {
        return new Migration(17, "autonomous route execution lock and rolling impact budget",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_action_budget ("
                                + "resource_key VARCHAR(512) PRIMARY KEY, "
                                + "locked_action VARCHAR(64), "
                                + "locked_reservation VARCHAR(128), "
                                + "budget_window BIGINT NOT NULL, "
                                + "cooldown_until BIGINT NOT NULL, "
                                + "reserved_percent DOUBLE NOT NULL, "
                                + "reserved_cooldown BIGINT NOT NULL, "
                                + "reserved_direction INT NOT NULL, "
                                + "reserved_budgeted BOOLEAN NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_action_budget_event ("
                                + "resource_key VARCHAR(512) NOT NULL, "
                                + "action_id VARCHAR(64) NOT NULL, "
                                + "reservation_id VARCHAR(64) NOT NULL, "
                                + "event_order BIGINT NOT NULL DEFAULT 0, "
                                + "applied_at BIGINT NOT NULL, "
                                + "impact_percent DOUBLE NOT NULL, "
                                + "direction INT NOT NULL, "
                                + "PRIMARY KEY(resource_key,reservation_id), "
                                + "FOREIGN KEY(resource_key) "
                                + "REFERENCES agent_action_budget(resource_key) ON DELETE CASCADE)",
                        "CREATE INDEX IF NOT EXISTS idx_action_budget_recent "
                                + "ON agent_action_budget_event(resource_key,applied_at,event_order)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV18() {
        return new Migration(18, "shadow action evidence and versioned certification records",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_action_shadow_run ("
                                + "run_id VARCHAR(64) PRIMARY KEY, "
                                + "subject_hash VARCHAR(64) NOT NULL, "
                                + "scope_key VARCHAR(512) NOT NULL, "
                                + "observed_at BIGINT NOT NULL, "
                                + "run_order BIGINT NOT NULL DEFAULT 0, "
                                + "payload_json TEXT NOT NULL)",
                        "CREATE INDEX IF NOT EXISTS idx_shadow_run_subject "
                                + "ON agent_action_shadow_run(subject_hash,observed_at)",
                        "CREATE INDEX IF NOT EXISTS idx_shadow_run_scope "
                                + "ON agent_action_shadow_run(scope_key,observed_at)",
                        "CREATE TABLE IF NOT EXISTS agent_action_certification ("
                                + "subject_hash VARCHAR(64) NOT NULL, "
                                + "certification_version BIGINT NOT NULL, "
                                + "scope_key VARCHAR(512) NOT NULL, "
                                + "updated_at BIGINT NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "PRIMARY KEY(subject_hash,certification_version))",
                        "CREATE INDEX IF NOT EXISTS idx_action_cert_scope "
                                + "ON agent_action_certification(scope_key,subject_hash,certification_version)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV19() {
        return new Migration(19, "durable typed Gateway config action intents and approval state",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_gateway_config_action ("
                                + "action_id VARCHAR(64) PRIMARY KEY, "
                                + "session_id VARCHAR(64) NOT NULL, "
                                + "incident_id VARCHAR(64), "
                                + "task_id VARCHAR(64), "
                                + "requested_by VARCHAR(128), "
                                + "intent_json TEXT NOT NULL, "
                                + "intent_hash VARCHAR(64) NOT NULL, "
                                + "policy_version VARCHAR(128) NOT NULL, "
                                + "approvals_json TEXT NOT NULL, "
                                + "operation_id VARCHAR(128) NOT NULL UNIQUE, "
                                + "status VARCHAR(32) NOT NULL, "
                                + "error_message VARCHAR(1000), "
                                + "created_at BIGINT NOT NULL, "
                                + "updated_at BIGINT NOT NULL, "
                                + "expires_at BIGINT NOT NULL, "
                                + "version BIGINT NOT NULL, "
                                + "FOREIGN KEY(session_id) REFERENCES agent_session(session_id) ON DELETE CASCADE)",
                        "CREATE INDEX IF NOT EXISTS idx_gateway_config_action_session "
                                + "ON agent_gateway_config_action(session_id,created_at)",
                        "CREATE INDEX IF NOT EXISTS idx_gateway_config_action_status "
                                + "ON agent_gateway_config_action(status,updated_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV20() {
        return new Migration(20, "approved Gateway config compensation linkage",
                List.of(
                        "ALTER TABLE agent_gateway_config_action "
                                + "ADD COLUMN IF NOT EXISTS compensates_action_id VARCHAR(64)",
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_gateway_config_action_compensates "
                                + "ON agent_gateway_config_action(compensates_action_id)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV21() {
        return new Migration(21, "versioned scoped knowledge documents with review and revocation",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_knowledge_document ("
                                + "document_id VARCHAR(64) NOT NULL, "
                                + "document_version INT NOT NULL, "
                                + "organization_id VARCHAR(128) NOT NULL, "
                                + "team_id VARCHAR(128) NOT NULL, "
                                + "environment_id VARCHAR(128) NOT NULL, "
                                + "status VARCHAR(16) NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "expires_at BIGINT NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "PRIMARY KEY(document_id,document_version))",
                        "CREATE INDEX IF NOT EXISTS idx_knowledge_scope_status "
                                + "ON agent_knowledge_document("
                                + "organization_id,team_id,environment_id,status,expires_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV22() {
        return new Migration(22, "auditable human corrections and retraction of resource notes",
                List.of(
                        "ALTER TABLE resource_note ADD COLUMN IF NOT EXISTS review_status "
                                + "VARCHAR(16) DEFAULT 'AUTOMATIC' NOT NULL",
                        "ALTER TABLE resource_note ADD COLUMN IF NOT EXISTS correction VARCHAR(1000)",
                        "ALTER TABLE resource_note ADD COLUMN IF NOT EXISTS reviewed_by VARCHAR(128)",
                        "ALTER TABLE resource_note ADD COLUMN IF NOT EXISTS reviewed_at BIGINT DEFAULT 0 NOT NULL",
                        "ALTER TABLE resource_note ADD COLUMN IF NOT EXISTS version BIGINT DEFAULT 1 NOT NULL"),
                List.of(),
                List.of());
    }

    private static Migration migrationV23() {
        return new Migration(23, "incident-linked reviewed retrospective drafts",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_incident_retrospective ("
                                + "document_id VARCHAR(64) PRIMARY KEY, "
                                + "incident_id VARCHAR(64) NOT NULL, "
                                + "created_by VARCHAR(128) NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "payload_json TEXT NOT NULL)",
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_incident_retrospective_source "
                                + "ON agent_incident_retrospective(incident_id)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV24() {
        return new Migration(24, "allow reviewed retrospective revisions per incident",
                List.of(
                        "DROP INDEX IF EXISTS idx_incident_retrospective_source",
                        "CREATE INDEX IF NOT EXISTS idx_incident_retrospective_source "
                                + "ON agent_incident_retrospective(incident_id,created_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV25() {
        return new Migration(25, "add retrospective review queue index",
                List.of("CREATE INDEX IF NOT EXISTS idx_knowledge_review_queue "
                        + "ON agent_knowledge_document(organization_id,team_id,environment_id,status,created_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV26() {
        return new Migration(26, "store task event type for case projection",
                List.of(
                        "ALTER TABLE agent_task_outbox ADD COLUMN IF NOT EXISTS event_type "
                                + "VARCHAR(64) DEFAULT 'SNAPSHOT' NOT NULL",
                        taskEventTypeBackfillSql(),
                        "CREATE INDEX IF NOT EXISTS idx_agent_task_outbox_case "
                                + "ON agent_task_outbox(task_id,event_type,created_at,event_id)"),
                List.of(),
                List.of());
    }
}
