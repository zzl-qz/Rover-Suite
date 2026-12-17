package com.rover.admin.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 安全审计持久化与事务支撑：管理 {@code admin_audit} 表的建表、事务提交/回滚与审计落盘
 * （兼容 SQLite / MySQL / PostgreSQL / H2）。
 */
final class SecurityJdbcSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Connection connection;
    private final SqlDialect dialect;
    private final Clock clock;

    SecurityJdbcSupport(DatabaseConfig dbConfig, Clock clock) {
        this.dialect = SqlDialect.forType(dbConfig.type());
        this.clock = clock == null ? Clock.systemUTC() : clock;
        try {
            this.connection = RoverDataSource.openDirectConnection(dbConfig);
            initAuditSchema();
        } catch (SQLException ex) {
            throw new IllegalStateException("打开安全审计存储失败: " + dbConfig.displayTarget(), ex);
        }
    }

    Connection connection() {
        return connection;
    }

    SqlDialect dialect() {
        return dialect;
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

    void audit(String kind, String aggregateId, String actor, String namespace, Object payload) {
        String sql = "INSERT INTO admin_audit("
                + "event_kind, aggregate_id, actor, resource_namespace, payload_json, created_at"
                + ") VALUES(?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, kind);
            statement.setString(2, aggregateId);
            statement.setString(3, actor);
            statement.setString(4, namespace);
            statement.setString(5, payload instanceof String text ? text : JSON.writeValueAsString(payload));
            statement.setLong(6, clock.millis());
            statement.executeUpdate();
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("持久安全审计失败", ex);
        }
    }

    void audit(String kind, String aggregateId, String actor, Map<String, ?> payload) {
        audit(kind, aggregateId, actor, "default", payload);
    }

    void close() {
        try {
            connection.close();
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void initAuditSchema() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS admin_audit ("
                    + "audit_id " + dialect.autoIncrementPrimaryKey() + ", "
                    + "event_kind VARCHAR(128) NOT NULL, "
                    + "aggregate_id VARCHAR(128) NOT NULL, "
                    + "actor VARCHAR(128), "
                    + "resource_namespace " + dialect.textType() + ", "
                    + "payload_json " + dialect.textType() + " NOT NULL, "
                    + "created_at BIGINT NOT NULL)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_admin_audit_aggregate "
                    + "ON admin_audit(aggregate_id, audit_id)");
        }
    }
}
