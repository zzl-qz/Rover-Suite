package com.rover.admin.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import com.rover.common.db.SqlSchemaHelper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 安全状态持久化与审计事务支撑：管理 {@code admin_agent_control}、{@code admin_agent_write_resume}
 * 与 {@code admin_agent_token} 三张表的建表、事务提交/回滚及 {@code agent_audit} 审计落盘。
 */
final class SecurityJdbcSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Connection connection;
    private final RouteControlPort control;
    private final Clock clock;

    SecurityJdbcSupport(DatabaseConfig dbConfig, RouteControlPort control, Clock clock) {
        this.control = control;
        this.clock = clock;
        try {
            this.connection = RoverDataSource.openDirectConnection(dbConfig);
            initSchema(SqlDialect.forType(dbConfig.type()));
        } catch (SQLException ex) {
            throw new IllegalStateException("打开机器身份存储失败: " + dbConfig.displayTarget(), ex);
        }
    }

    Connection connection() {
        return connection;
    }

    String resourceNamespace() {
        return control.resourceNamespace();
    }

    long nowMillis() {
        return clock.millis();
    }

    <T> T transaction(Supplier<T> operation) {
        try {
            connection.setAutoCommit(false);
            try {
                T result = operation.get();
                connection.commit();
                return result;
            } catch (RuntimeException error) {
                connection.rollback();
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException error) {
            throw new IllegalStateException("安全状态事务失败", error);
        }
    }

    void audit(String kind, String aggregateId, String actor, Map<String, ?> payload) {
        String sql = "INSERT INTO agent_audit("
                + "event_kind, aggregate_id, actor, resource_namespace, payload_json, created_at"
                + ") VALUES(?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, kind);
            statement.setString(2, aggregateId);
            statement.setString(3, actor);
            statement.setString(4, control.resourceNamespace());
            statement.setString(5, JSON.writeValueAsString(payload));
            statement.setLong(6, clock.millis());
            statement.executeUpdate();
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("持久安全审计失败", ex);
        }
    }

    void close() {
        try {
            connection.close();
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void initSchema(SqlDialect dialect) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS admin_agent_control ("
                    + "resource_namespace VARCHAR(64) PRIMARY KEY, "
                    + "stopped BOOLEAN NOT NULL, "
                    + "stop_generation BIGINT NOT NULL DEFAULT 0)");
            statement.execute("CREATE TABLE IF NOT EXISTS admin_agent_write_resume ("
                    + "resource_namespace VARCHAR(64) NOT NULL, "
                    + "stop_generation BIGINT NOT NULL, "
                    + "approver VARCHAR(128) NOT NULL, "
                    + "policy_version VARCHAR(32) NOT NULL, "
                    + "approved_at BIGINT NOT NULL, "
                    + "PRIMARY KEY(resource_namespace, stop_generation, approver))");
            statement.execute("CREATE TABLE IF NOT EXISTS admin_agent_token ("
                    + "token_id VARCHAR(64) PRIMARY KEY, "
                    + "principal VARCHAR(128) NOT NULL, "
                    + "token_hash VARCHAR(64) UNIQUE NOT NULL, "
                    + "resource_namespace VARCHAR(64) NOT NULL, "
                    + "expires_at BIGINT NOT NULL, "
                    + "revoked BOOLEAN NOT NULL, "
                    + "created_by VARCHAR(128) NOT NULL)");
        }
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_agent_control", "stop_generation", "BIGINT NOT NULL DEFAULT 0");
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_agent_write_resume", "policy_version",
                "VARCHAR(32) DEFAULT 'write-resume-v1' NOT NULL");
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_agent_token", "purpose", "VARCHAR(16) DEFAULT 'ALERT' NOT NULL");
    }
}
