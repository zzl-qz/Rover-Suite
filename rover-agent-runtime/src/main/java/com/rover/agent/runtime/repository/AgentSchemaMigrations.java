package com.rover.agent.runtime.repository;

import com.rover.agent.core.event.TaskEventType;
import com.rover.common.db.DatabaseType;
import com.rover.common.db.SqlDialect;
import com.rover.common.db.SqlSchemaHelper;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Agent 存储库 Schema 迁移定义（v1..v26）与多方言（SQLite / MySQL / PostgreSQL / H2）执行器。
 * 迁移只前进不回退；索引与外键先检查元数据，保证部分 DDL 已执行后可安全重试。
 */
final class AgentSchemaMigrations {

    private static final Logger log = LoggerFactory.getLogger(AgentSchemaMigrations.class);

    private static final Pattern ADD_COLUMN_IF_NOT_EXISTS = Pattern.compile(
            "(?i)^ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)\\s+(.+)$");
    private static final Pattern CREATE_INDEX_IF_NOT_EXISTS = Pattern.compile(
            "(?i)^CREATE\\s+(UNIQUE\\s+)?INDEX\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)\\s+ON\\s+(\\w+)\\s*\\((.+)\\)$");
    private static final Pattern CREATE_TABLE_NAME = Pattern.compile(
            "(?i)^CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)\\s*\\(");
    private static final Pattern FK_CLAUSE = Pattern.compile(
            "(?i)FOREIGN\\s+KEY\\s*\\(.+$");

    private static final List<String> INDEX_METADATA_TABLES = List.of(
            "agent_message",
            "agent_incident",
            "agent_task",
            "agent_step",
            "agent_evidence",
            "agent_checkpoint",
            "agent_action",
            "agent_action_approval");

    /** 一条外键：约束名 + 所属表 + 建约束语句（表要先建好，因此不能写在 CREATE TABLE 里）。 */
    private record ForeignKey(String name, String table, String sql) { }

    /** 一条索引：只需名字与建索引语句——判存在性时按名字扫全部 agent 表。 */
    private record Index(String name, String sql) { }

    private record Migration(int version, String description, List<String> statements,
                             List<ForeignKey> foreignKeys, List<Index> indexes) { }

    private static final List<Migration> MIGRATIONS = buildMigrations();

    private AgentSchemaMigrations() { }

    static int latestVersion() {
        return MIGRATIONS.get(MIGRATIONS.size() - 1).version();
    }

    static void migrate(Connection connection, SqlDialect dialect) throws SQLException {
        // applied_at 用毫秒时间戳：与业务表同一口径，也不依赖各驱动对 TIMESTAMP 的绑定细节。
        execute(connection, "CREATE TABLE IF NOT EXISTS agent_schema_migrations ("
                + "version INT PRIMARY KEY, description VARCHAR(255), applied_at BIGINT NOT NULL)");
        int current = currentVersion(connection);
        if (current > latestVersion()) {
            throw new IllegalStateException("数据库版本高于当前程序，禁止降级启动");
        }
        for (Migration migration : MIGRATIONS) {
            if (migration.version() > current) {
                applyMigration(connection, dialect, migration);
            }
        }
    }

    static int currentVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT MAX(version) FROM agent_schema_migrations")) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    private static void applyMigration(Connection connection, SqlDialect dialect,
                                       Migration migration) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            for (String sql : migration.statements()) {
                executeMigrationStatement(connection, dialect, sql, migration.foreignKeys());
            }
            if (dialect.supportsAlterAddConstraint()) {
                for (ForeignKey key : migration.foreignKeys()) {
                    if (!hasForeignKey(connection, key.table(), key.name())) {
                        execute(connection, key.sql());
                    }
                }
            }
            for (Index index : migration.indexes()) {
                if (!hasIndex(connection, index.name())) {
                    execute(connection, index.sql());
                }
            }
            try (PreparedStatement record = connection.prepareStatement(
                    "INSERT INTO agent_schema_migrations (version, description, applied_at) VALUES (?, ?, ?)")) {
                record.setInt(1, migration.version());
                record.setString(2, migration.description());
                record.setLong(3, System.currentTimeMillis());
                record.executeUpdate();
            }
            connection.commit();
            log.info("Agent 库迁移已应用: v{} {}", migration.version(), migration.description());
        } catch (SQLException ex) {
            connection.rollback();
            throw new IllegalStateException(
                    "应用迁移 v" + migration.version() + " 失败: " + migration.description(), ex);
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    /** 将通用迁移语句按当前数据库方言（SQLite / MySQL / PostgreSQL / H2）安全执行。 */
    private static void executeMigrationStatement(Connection connection, SqlDialect dialect,
                                                  String rawSql, List<ForeignKey> foreignKeys) throws SQLException {
        String trimmed = rawSql.trim();
        Matcher addColumn = ADD_COLUMN_IF_NOT_EXISTS.matcher(trimmed);
        if (addColumn.matches()) {
            SqlSchemaHelper.addColumnIfAbsent(
                    connection, dialect, addColumn.group(1), addColumn.group(2), addColumn.group(3));
            return;
        }
        Matcher createIndex = CREATE_INDEX_IF_NOT_EXISTS.matcher(trimmed);
        if (createIndex.matches()) {
            String unique = createIndex.group(1) == null ? "" : "UNIQUE ";
            String indexName = createIndex.group(2);
            String tableName = createIndex.group(3);
            String columns = createIndex.group(4);
            if (!SqlSchemaHelper.indexExists(connection, tableName, indexName)) {
                execute(connection, "CREATE " + unique + "INDEX " + indexName
                        + " ON " + tableName + "(" + columns + ")");
            }
            return;
        }
        if (dialect.type() == DatabaseType.MYSQL
                && trimmed.toUpperCase(Locale.ROOT).startsWith("DROP INDEX IF EXISTS ")) {
            String indexName = trimmed.substring("DROP INDEX IF EXISTS ".length()).trim();
            if (SqlSchemaHelper.indexExists(connection, "agent_incident_retrospective", indexName)) {
                execute(connection, "DROP INDEX " + indexName + " ON agent_incident_retrospective");
            }
            return;
        }
        String adapted = SqlSchemaHelper.adaptDdl(trimmed, dialect);
        if (!dialect.supportsAlterAddConstraint() && !foreignKeys.isEmpty()) {
            adapted = inlineForeignKeysForSqlite(adapted, foreignKeys);
        }
        execute(connection, adapted);
    }

    /** SQLite 不支持 ALTER TABLE ADD CONSTRAINT，将本迁移的外键内联到 CREATE TABLE 以完整保留 ON DELETE CASCADE。 */
    private static String inlineForeignKeysForSqlite(String ddl, List<ForeignKey> foreignKeys) {
        Matcher tableMatcher = CREATE_TABLE_NAME.matcher(ddl);
        if (!tableMatcher.find() || !ddl.endsWith(")")) {
            return ddl;
        }
        String table = tableMatcher.group(1);
        StringBuilder clauses = new StringBuilder();
        for (ForeignKey key : foreignKeys) {
            if (key.table().equalsIgnoreCase(table)) {
                Matcher fkMatcher = FK_CLAUSE.matcher(key.sql());
                if (fkMatcher.find()) {
                    clauses.append(", ").append(fkMatcher.group());
                }
            }
        }
        if (clauses.isEmpty()) {
            return ddl;
        }
        return ddl.substring(0, ddl.length() - 1) + clauses + ")";
    }

    /**
     * 约束是否已经存在。
     *
     * 表名按原样与大写各查一次：H2 把未加引号的标识符统一成大写，MySQL 则区分大小写地存库名与表名。
     * 查不到只是"还没有"，不是错误——JDBC 元数据对不存在的表返回空结果集。
     */
    private static boolean hasForeignKey(Connection connection, String table, String name) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String expected = name.toLowerCase(Locale.ROOT);
        for (String candidate : List.of(table, table.toUpperCase(Locale.ROOT))) {
            try (ResultSet keys = metadata.getImportedKeys(null, null, candidate)) {
                while (keys.next()) {
                    String found = keys.getString("FK_NAME");
                    if (found != null && found.toLowerCase(Locale.ROOT).equals(expected)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasIndex(Connection connection, String name) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String expected = name.toLowerCase(Locale.ROOT);
        Set<String> found = new HashSet<>();
        for (String table : INDEX_METADATA_TABLES) {
            for (String candidate : List.of(table, table.toUpperCase(Locale.ROOT))) {
                try (ResultSet indexes = metadata.getIndexInfo(null, null, candidate, false, false)) {
                    while (indexes.next()) {
                        String indexName = indexes.getString("INDEX_NAME");
                        if (indexName != null) {
                            found.add(indexName.toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }
        return found.contains(expected);
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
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

    private static List<Migration> buildMigrations() {
        return List.of(
                migrationV1(),
                migrationV2(),
                migrationV3(),
                migrationV4(),
                migrationV5(),
                migrationV6(),
                migrationV7(),
                migrationV8(),
                migrationV9(),
                migrationV10(),
                migrationV11(),
                migrationV12(),
                migrationV13(),
                migrationV14(),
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

    private static Migration migrationV1() {
        return new Migration(1, "agent aggregate v1: session / message / incident / task / step / evidence",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_session ("
                                + "session_id VARCHAR(64) PRIMARY KEY, "
                                + "user_id VARCHAR(128), "
                                + "title VARCHAR(255), "
                                + "active_incident_id VARCHAR(64), "
                                + "status VARCHAR(32) NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "last_active_at BIGINT NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_message ("
                                + "seq BIGINT AUTO_INCREMENT PRIMARY KEY, "
                                + "message_id VARCHAR(64) NOT NULL, "
                                + "session_id VARCHAR(64) NOT NULL, "
                                + "role VARCHAR(32) NOT NULL, "
                                + "content TEXT NOT NULL, "
                                + "related_task_id VARCHAR(64), "
                                + "created_at BIGINT NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_incident ("
                                + "incident_id VARCHAR(64) PRIMARY KEY, "
                                + "session_id VARCHAR(64) NOT NULL, "
                                + "origin VARCHAR(32) NOT NULL, "
                                + "status VARCHAR(32) NOT NULL, "
                                + "title VARCHAR(255), "
                                + "summary TEXT, "
                                + "target_type VARCHAR(32), "
                                + "target_key VARCHAR(255), "
                                + "time_from BIGINT, "
                                + "time_to BIGINT, "
                                + "created_at BIGINT NOT NULL, "
                                + "updated_at BIGINT NOT NULL, "
                                + "version BIGINT NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_task ("
                                + "task_id VARCHAR(64) PRIMARY KEY, "
                                + "session_id VARCHAR(64) NOT NULL, "
                                + "incident_id VARCHAR(64), "
                                + "task_type VARCHAR(32) NOT NULL, "
                                + "status VARCHAR(32) NOT NULL, "
                                + "question TEXT, "
                                + "path VARCHAR(512), "
                                + "target_type VARCHAR(32), "
                                + "target_key VARCHAR(255), "
                                + "current_stage VARCHAR(48), "
                                + "clarification TEXT, "
                                + "error_message TEXT, "
                                + "plan_json TEXT, "
                                + "executed_json TEXT, "
                                + "recalls_json TEXT, "
                                + "result_summary TEXT, "
                                + "result_confidence VARCHAR(32), "
                                + "result_ai_analysis TEXT, "
                                + "result_limitations_json TEXT, "
                                + "result_hypotheses_json TEXT, "
                                + "created_at BIGINT NOT NULL, "
                                + "completed_at BIGINT NOT NULL, "
                                + "updated_at BIGINT NOT NULL, "
                                + "version BIGINT NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_step ("
                                + "step_id VARCHAR(64) PRIMARY KEY, "
                                + "task_id VARCHAR(64) NOT NULL, "
                                + "step_type VARCHAR(48) NOT NULL, "
                                + "sequence_no INT NOT NULL, "
                                + "status VARCHAR(32) NOT NULL, "
                                + "title VARCHAR(255), "
                                + "input_summary TEXT, "
                                + "output_summary TEXT, "
                                + "error_message TEXT, "
                                + "started_at BIGINT NOT NULL, "
                                + "completed_at BIGINT NOT NULL)",
                        "CREATE TABLE IF NOT EXISTS agent_evidence ("
                                + "evidence_id VARCHAR(64) PRIMARY KEY, "
                                + "task_id VARCHAR(64) NOT NULL, "
                                + "evidence_type VARCHAR(48) NOT NULL, "
                                + "sequence_no INT NOT NULL, "
                                + "source VARCHAR(255), "
                                + "title VARCHAR(255), "
                                + "summary TEXT, "
                                + "raw_reference VARCHAR(1000), "
                                + "payload_json TEXT, "
                                + "observed_at BIGINT NOT NULL, "
                                + "created_at BIGINT NOT NULL)",
                        // 资源笔记不是 Agent 聚合的一部分，但它和会话/任务同库同生命周期，因此一起纳入本版 schema。
                        "CREATE TABLE IF NOT EXISTS resource_note ("
                                + "resource_key VARCHAR(255) PRIMARY KEY, "
                                + "symptom VARCHAR(500), "
                                + "root_cause VARCHAR(500), "
                                + "useful_steps VARCHAR(1000), "
                                + "pitfalls VARCHAR(1000), "
                                + "source_session_id VARCHAR(64), "
                                + "source_task_id VARCHAR(64), "
                                + "updated_at BIGINT NOT NULL)"),
                List.of(
                        new ForeignKey("fk_agent_message_session", "agent_message",
                                "ALTER TABLE agent_message ADD CONSTRAINT fk_agent_message_session "
                                        + "FOREIGN KEY (session_id) REFERENCES agent_session(session_id) "
                                        + "ON DELETE CASCADE"),
                        new ForeignKey("fk_agent_incident_session", "agent_incident",
                                "ALTER TABLE agent_incident ADD CONSTRAINT fk_agent_incident_session "
                                        + "FOREIGN KEY (session_id) REFERENCES agent_session(session_id) "
                                        + "ON DELETE CASCADE"),
                        new ForeignKey("fk_agent_session_active", "agent_session",
                                "ALTER TABLE agent_session ADD CONSTRAINT fk_agent_session_active "
                                        + "FOREIGN KEY (active_incident_id) REFERENCES agent_incident(incident_id) "
                                        + "ON DELETE SET NULL"),
                        new ForeignKey("fk_agent_task_session", "agent_task",
                                "ALTER TABLE agent_task ADD CONSTRAINT fk_agent_task_session "
                                        + "FOREIGN KEY (session_id) REFERENCES agent_session(session_id) "
                                        + "ON DELETE CASCADE"),
                        new ForeignKey("fk_agent_task_incident", "agent_task",
                                "ALTER TABLE agent_task ADD CONSTRAINT fk_agent_task_incident "
                                        + "FOREIGN KEY (incident_id) REFERENCES agent_incident(incident_id) "
                                        + "ON DELETE SET NULL"),
                        new ForeignKey("fk_agent_step_task", "agent_step",
                                "ALTER TABLE agent_step ADD CONSTRAINT fk_agent_step_task "
                                        + "FOREIGN KEY (task_id) REFERENCES agent_task(task_id) "
                                        + "ON DELETE CASCADE"),
                        new ForeignKey("fk_agent_evidence_task", "agent_evidence",
                                "ALTER TABLE agent_evidence ADD CONSTRAINT fk_agent_evidence_task "
                                        + "FOREIGN KEY (task_id) REFERENCES agent_task(task_id) "
                                        + "ON DELETE CASCADE")),
                List.of(
                        new Index("idx_agent_message_session",
                                "CREATE INDEX idx_agent_message_session ON agent_message(session_id, seq)"),
                        new Index("idx_agent_incident_session",
                                "CREATE INDEX idx_agent_incident_session ON agent_incident(session_id, created_at)"),
                        new Index("idx_agent_task_session",
                                "CREATE INDEX idx_agent_task_session ON agent_task(session_id, created_at)"),
                        new Index("idx_agent_task_incident",
                                "CREATE INDEX idx_agent_task_incident ON agent_task(incident_id)"),
                        new Index("idx_agent_task_status",
                                "CREATE INDEX idx_agent_task_status ON agent_task(status)"),
                        new Index("idx_agent_step_task",
                                "CREATE INDEX idx_agent_step_task ON agent_step(task_id, sequence_no)"),
                        new Index("idx_agent_evidence_task",
                                "CREATE INDEX idx_agent_evidence_task ON agent_evidence(task_id, sequence_no)")));
    }

    private static Migration migrationV2() {
        return new Migration(2, "retire legacy json stores: investigation / chat_session / chat_message",
                List.of("DROP TABLE IF EXISTS investigation",
                        "DROP TABLE IF EXISTS chat_session",
                        "DROP TABLE IF EXISTS chat_message"),
                List.of(),
                List.of());
    }

    private static Migration migrationV3() {
        return new Migration(3, "agent checkpoint: safe resume points per task",
                List.of("CREATE TABLE IF NOT EXISTS agent_checkpoint ("
                        + "checkpoint_id VARCHAR(64) PRIMARY KEY, "
                        + "task_id VARCHAR(64) NOT NULL, "
                        + "sequence_no INT NOT NULL, "
                        + "stage VARCHAR(32) NOT NULL, "
                        + "round_no INT NOT NULL, "
                        + "tool_call_count INT NOT NULL, "
                        + "last_step_sequence INT NOT NULL, "
                        + "last_evidence_sequence INT NOT NULL, "
                        + "resume_state_json TEXT, "
                        + "runtime_node VARCHAR(64), "
                        + "created_at BIGINT NOT NULL)"),
                List.of(new ForeignKey("fk_agent_checkpoint_task", "agent_checkpoint",
                        "ALTER TABLE agent_checkpoint ADD CONSTRAINT fk_agent_checkpoint_task "
                                + "FOREIGN KEY (task_id) REFERENCES agent_task(task_id) ON DELETE CASCADE")),
                List.of(new Index("idx_agent_checkpoint_task",
                        "CREATE INDEX idx_agent_checkpoint_task ON agent_checkpoint(task_id, sequence_no)")));
    }

    private static Migration migrationV4() {
        return new Migration(4, "agent action: proposed, approved and verified route changes",
                List.of("CREATE TABLE IF NOT EXISTS agent_action ("
                        + "action_id VARCHAR(64) PRIMARY KEY, "
                        + "session_id VARCHAR(64) NOT NULL, "
                        + "incident_id VARCHAR(64), "
                        + "task_id VARCHAR(64), "
                        + "action_type VARCHAR(48) NOT NULL, "
                        + "status VARCHAR(32) NOT NULL, "
                        + "route_id VARCHAR(255) NOT NULL, "
                        + "business_prefix VARCHAR(255), "
                        + "service_name VARCHAR(255), "
                        + "target_group VARCHAR(128), "
                        + "before_weight INT NOT NULL, "
                        + "desired_weight INT NOT NULL, "
                        + "expected_revision INT NOT NULL, "
                        + "apply_operation_id VARCHAR(64), "
                        + "applied_revision INT, "
                        + "rollback_operation_id VARCHAR(64), "
                        + "requested_by VARCHAR(128), "
                        + "approved_by VARCHAR(128), "
                        + "approved_at BIGINT NOT NULL, "
                        + "preview_json TEXT, "
                        + "impact TEXT, "
                        + "error_message TEXT, "
                        + "created_at BIGINT NOT NULL, "
                        + "updated_at BIGINT NOT NULL, "
                        + "version BIGINT NOT NULL)"),
                List.of(
                        new ForeignKey("fk_agent_action_session", "agent_action",
                                "ALTER TABLE agent_action ADD CONSTRAINT fk_agent_action_session "
                                        + "FOREIGN KEY (session_id) REFERENCES agent_session(session_id) "
                                        + "ON DELETE CASCADE"),
                        // 任务被淘汰时把外键置空而不是删掉变更：变更的审计价值高于它的来路链接。
                        new ForeignKey("fk_agent_action_task", "agent_action",
                                "ALTER TABLE agent_action ADD CONSTRAINT fk_agent_action_task "
                                        + "FOREIGN KEY (task_id) REFERENCES agent_task(task_id) "
                                        + "ON DELETE SET NULL")),
                List.of(
                        new Index("idx_agent_action_session",
                                "CREATE INDEX idx_agent_action_session ON agent_action(session_id, created_at)"),
                        new Index("idx_agent_action_status",
                                "CREATE INDEX idx_agent_action_status ON agent_action(status)")));
    }

    private static Migration migrationV5() {
        // 审批卡上被批准的到底是「权重 20」还是「20% 流量」，事后只能靠这几列回答：
        // desired_weight 只是换算结果，不能反推用户意图。
        return new Migration(5, "agent action: keep requested value, its unit and traffic percent preview",
                List.of(
                        "ALTER TABLE agent_action ADD COLUMN IF NOT EXISTS requested_value INT",
                        "ALTER TABLE agent_action ADD COLUMN IF NOT EXISTS requested_unit VARCHAR(24)",
                        "ALTER TABLE agent_action ADD COLUMN IF NOT EXISTS before_traffic_percent DOUBLE",
                        "ALTER TABLE agent_action ADD COLUMN IF NOT EXISTS desired_traffic_percent DOUBLE"),
                List.of(),
                List.of());
    }

    private static Migration migrationV6() {
        return new Migration(6, "incident: retain authenticated trigger separately from handler",
                List.of("ALTER TABLE agent_incident ADD COLUMN IF NOT EXISTS triggered_by VARCHAR(128)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV7() {
        return new Migration(7, "bind action to resource identity and session scope",
                List.of(
                        "ALTER TABLE agent_action ADD COLUMN IF NOT EXISTS resource_ref_json TEXT",
                        "ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS scope_json TEXT",
                        "ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS target_namespace VARCHAR(64)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV8() {
        return new Migration(8, "transactional action audit and task event outbox",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_audit ("
                                + "audit_id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                                + "event_kind VARCHAR(128) NOT NULL, "
                                + "aggregate_id VARCHAR(128) NOT NULL, "
                                + "actor VARCHAR(128), "
                                + "resource_namespace TEXT, "
                                + "payload_json TEXT NOT NULL, "
                                + "created_at BIGINT NOT NULL)",
                        "CREATE INDEX IF NOT EXISTS idx_agent_audit_aggregate ON agent_audit(aggregate_id,audit_id)",
                        "CREATE TABLE IF NOT EXISTS agent_task_outbox ("
                                + "task_id VARCHAR(64) NOT NULL, "
                                + "event_id BIGINT NOT NULL, "
                                + "event_type VARCHAR(64) DEFAULT 'SNAPSHOT' NOT NULL, "
                                + "event_json TEXT NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "PRIMARY KEY(task_id,event_id))",
                        "CREATE TABLE IF NOT EXISTS agent_task_stream ("
                                + "task_id VARCHAR(64) PRIMARY KEY, "
                                + "event_id BIGINT NOT NULL, "
                                + "analysis_text TEXT NOT NULL, "
                                + "thinking_text TEXT NOT NULL)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV9() {
        return new Migration(9, "single Admin durable read jobs and execution budget",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_job ("
                                + "task_id VARCHAR(64) PRIMARY KEY REFERENCES agent_task(task_id) ON DELETE CASCADE, "
                                + "job_kind VARCHAR(32) NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "attempt BIGINT NOT NULL, "
                                + "state VARCHAR(32) NOT NULL, "
                                + "budget_json TEXT, "
                                + "not_before BIGINT NOT NULL)",
                        "CREATE INDEX IF NOT EXISTS idx_agent_job_due ON agent_job(state,not_before)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV10() {
        return new Migration(10, "durable change timeline and source baselines",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_change_event ("
                                + "resource_namespace VARCHAR(64) NOT NULL, "
                                + "event_id VARCHAR(64) NOT NULL, "
                                + "source_id VARCHAR(255) NOT NULL, "
                                + "source_event_id VARCHAR(255) NOT NULL, "
                                + "event_kind VARCHAR(64) NOT NULL, "
                                + "range_from BIGINT NOT NULL, "
                                + "range_to BIGINT NOT NULL, "
                                + "observed_at BIGINT NOT NULL, "
                                + "route_id VARCHAR(255) NOT NULL, "
                                + "route_prefix VARCHAR(255) NOT NULL, "
                                + "component VARCHAR(255) NOT NULL, "
                                + "intent_digest VARCHAR(64) NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "PRIMARY KEY(resource_namespace,event_id), "
                                + "UNIQUE(resource_namespace,source_id,source_event_id))",
                        "CREATE INDEX IF NOT EXISTS idx_change_window "
                                + "ON agent_change_event(resource_namespace,range_from,range_to)",
                        "CREATE INDEX IF NOT EXISTS idx_change_route "
                                + "ON agent_change_event(resource_namespace,source_id,route_prefix,range_to)",
                        "CREATE TABLE IF NOT EXISTS agent_change_link ("
                                + "resource_namespace VARCHAR(64) NOT NULL, "
                                + "event_id VARCHAR(64) NOT NULL, "
                                + "link_kind VARCHAR(32) NOT NULL, "
                                + "resource_id VARCHAR(255) NOT NULL, "
                                + "PRIMARY KEY(resource_namespace,event_id,link_kind,resource_id), "
                                + "FOREIGN KEY(resource_namespace,event_id) "
                                + "REFERENCES agent_change_event(resource_namespace,event_id) ON DELETE CASCADE)",
                        "CREATE INDEX IF NOT EXISTS idx_change_resource "
                                + "ON agent_change_link(resource_namespace,link_kind,resource_id,event_id)",
                        "CREATE TABLE IF NOT EXISTS agent_timeline_source ("
                                + "resource_namespace VARCHAR(64) NOT NULL, "
                                + "source_id VARCHAR(255) NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "PRIMARY KEY(resource_namespace,source_id))"),
                List.of(),
                List.of());
    }

    private static Migration migrationV11() {
        return new Migration(11, "immutable remediation plan versions",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_remediation_plan ("
                                + "plan_id VARCHAR(128) NOT NULL, "
                                + "plan_version INT NOT NULL, "
                                + "action_id VARCHAR(64) NOT NULL UNIQUE, "
                                + "session_id VARCHAR(64) NOT NULL, "
                                + "plan_hash VARCHAR(64) NOT NULL, "
                                + "plan_json TEXT NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "PRIMARY KEY(plan_id,plan_version))",
                        "CREATE INDEX IF NOT EXISTS idx_remediation_plan_session "
                                + "ON agent_remediation_plan(session_id,created_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV12() {
        return new Migration(12, "immutable plan and policy scoped approvals",
                List.of("CREATE TABLE IF NOT EXISTS agent_action_approval ("
                        + "approval_id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "action_id VARCHAR(64) NOT NULL, "
                        + "approval_stage VARCHAR(16) NOT NULL, "
                        + "plan_version INT NOT NULL, "
                        + "plan_hash VARCHAR(64) NOT NULL, "
                        + "policy_version VARCHAR(128) NOT NULL, "
                        + "approver VARCHAR(128) NOT NULL, "
                        + "approved_at BIGINT NOT NULL, "
                        + "CONSTRAINT uq_action_approval UNIQUE(action_id,approval_stage,plan_version,"
                        + "plan_hash,policy_version,approver), "
                        + "FOREIGN KEY(action_id) REFERENCES agent_action(action_id) ON DELETE CASCADE)"),
                List.of(),
                List.of(new Index("idx_action_approval_lookup",
                        "CREATE INDEX idx_action_approval_lookup ON agent_action_approval"
                                + "(action_id,approval_stage,plan_version,policy_version)")));
    }

    private static Migration migrationV13() {
        return new Migration(13, "typed durable action commands by managed target",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_action_command ("
                                + "command_id VARCHAR(256) PRIMARY KEY, "
                                + "action_id VARCHAR(64) NOT NULL, "
                                + "action_type VARCHAR(64) NOT NULL, "
                                + "phase VARCHAR(16) NOT NULL, "
                                + "scope_json TEXT, "
                                + "control_target_id VARCHAR(255) NOT NULL, "
                                + "target_namespace VARCHAR(255) NOT NULL, "
                                + "plan_version INT NOT NULL, "
                                + "plan_hash VARCHAR(64) NOT NULL, "
                                + "policy_version VARCHAR(128) NOT NULL, "
                                + "operation_id VARCHAR(64), "
                                + "actor VARCHAR(128), "
                                + "attempt BIGINT NOT NULL, "
                                + "state VARCHAR(16) NOT NULL, "
                                + "not_before BIGINT NOT NULL, "
                                + "created_at BIGINT NOT NULL, "
                                + "last_error TEXT, "
                                + "FOREIGN KEY(action_id) REFERENCES agent_action(action_id) ON DELETE CASCADE)",
                        "CREATE INDEX IF NOT EXISTS idx_action_command_due "
                                + "ON agent_action_command(state,not_before,created_at)",
                        "CREATE INDEX IF NOT EXISTS idx_action_command_target "
                                + "ON agent_action_command(target_namespace,control_target_id,created_at)"),
                List.of(),
                List.of());
    }

    private static Migration migrationV14() {
        return new Migration(14, "separate action business effect verification history",
                List.of(
                        "CREATE TABLE IF NOT EXISTS agent_action_verification ("
                                + "action_id VARCHAR(64) NOT NULL, "
                                + "phase VARCHAR(24) NOT NULL, "
                                + "plan_version INT NOT NULL, "
                                + "plan_hash VARCHAR(64) NOT NULL, "
                                + "state VARCHAR(16) NOT NULL, "
                                + "outcome VARCHAR(32) NOT NULL, "
                                + "baseline_at BIGINT NOT NULL, "
                                + "applied_at BIGINT NOT NULL, "
                                + "next_window_at BIGINT NOT NULL, "
                                + "deadline_at BIGINT NOT NULL, "
                                + "windows_seen INT NOT NULL, "
                                + "recovered_windows INT NOT NULL, "
                                + "payload_json TEXT NOT NULL, "
                                + "version BIGINT NOT NULL, "
                                + "PRIMARY KEY(action_id,phase), "
                                + "FOREIGN KEY(action_id) REFERENCES agent_action(action_id) ON DELETE CASCADE)",
                        "CREATE INDEX IF NOT EXISTS idx_action_verification_due "
                                + "ON agent_action_verification(state,next_window_at,action_id)"),
                List.of(),
                List.of());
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
