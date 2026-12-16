package com.rover.agent.runtime.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.agent.core.capability.AgentCapability;
import com.rover.agent.core.model.ConfigActionApproval;
import com.rover.agent.core.model.Hypothesis;
import com.rover.agent.core.model.RecallChoice;
import com.rover.common.db.SqlSchemaHelper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JDBC 执行与事务模板：统一管理单连接监视器锁、事务边界、通用查询写入与 JSON 编解码。
 */
final class AgentJdbcTemplate {

    static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static final TypeReference<List<Hypothesis>> HYPOTHESES = new TypeReference<>() { };
    static final TypeReference<List<String>> STRINGS = new TypeReference<>() { };
    static final TypeReference<Map<String, String>> METADATA = new TypeReference<>() { };
    static final TypeReference<List<AgentCapability>> CAPABILITIES = new TypeReference<>() { };
    static final TypeReference<List<RecallChoice>> RECALLS = new TypeReference<>() { };
    static final TypeReference<List<ConfigActionApproval>> CONFIG_APPROVALS = new TypeReference<>() { };

    @FunctionalInterface
    interface SqlWork<T> {
        T run();
    }

    @FunctionalInterface
    interface RowMapper<T> {
        T map(ResultSet rows) throws SQLException;
    }

    private final Connection connection;
    private final Object monitor;

    AgentJdbcTemplate(Connection connection, Object monitor) {
        this.connection = connection;
        this.monitor = monitor;
    }

    Connection connection() {
        return connection;
    }

    Object monitor() {
        return monitor;
    }

    <T> T withLock(SqlWork<T> work) {
        synchronized (monitor) {
            return work.run();
        }
    }

    /** 通过显式 JDBC 事务原子保存多表状态；若已处于外层事务则直接复用。 */
    <T> T inTransaction(SqlWork<T> work) {
        synchronized (monitor) {
            try {
                boolean autoCommit = connection.getAutoCommit();
                if (!autoCommit) {
                    return work.run();
                }
                connection.setAutoCommit(false);
                try {
                    T result = work.run();
                    connection.commit();
                    return result;
                } catch (RuntimeException ex) {
                    connection.rollback();
                    throw ex;
                } finally {
                    connection.setAutoCommit(autoCommit);
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Agent 库事务失败", ex);
            }
        }
    }

    void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * 先更新、未命中再插入：SQLite / H2 / MySQL / PostgreSQL 都认的 upsert 写法。
     *
     * 不用 H2 的 {@code MERGE INTO ... KEY}，也不用 MySQL 的 {@code ON DUPLICATE KEY}：
     * 前者是方言，后者会重置自增序号与创建时间，而"消息在会话里的位置"必须稳定。
     */
    void upsert(String updateSql, String insertSql, Object[] updateArgs, Object[] insertArgs) {
        synchronized (monitor) {
            if (run(updateSql, updateArgs) == 0) {
                run(insertSql, insertArgs);
            }
        }
    }

    int run(String sql, Object... args) {
        synchronized (monitor) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                return statement.executeUpdate();
            } catch (SQLException ex) {
                throw new IllegalStateException("写入 Agent 库失败: " + sql, ex);
            }
        }
    }

    boolean insertIgnoringUniqueViolation(String sql, String failureMessage, Object... args) {
        synchronized (monitor) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                statement.executeUpdate();
                return true;
            } catch (SQLException ex) {
                if (SqlSchemaHelper.isUniqueConstraintViolation(ex)) {
                    return false;
                }
                throw new IllegalStateException(failureMessage, ex);
            }
        }
    }

    <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        synchronized (monitor) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                try (ResultSet rows = statement.executeQuery()) {
                    List<T> found = new ArrayList<>();
                    while (rows.next()) {
                        found.add(mapper.map(rows));
                    }
                    return List.copyOf(found);
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("读取 Agent 库失败: " + sql, ex);
            }
        }
    }

    <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        return query(sql, mapper, args).stream().findFirst();
    }

    void appendAudit(String kind, String aggregateId, String actor, String namespace, Object payload) {
        run("INSERT INTO agent_audit(event_kind, aggregate_id, actor, resource_namespace, payload_json, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                kind, aggregateId, actor, namespace, toJson(payload), System.currentTimeMillis());
    }

    static void bind(PreparedStatement statement, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            if (args[i] == null) {
                statement.setNull(i + 1, Types.VARCHAR);
            } else {
                statement.setObject(i + 1, args[i]);
            }
        }
    }

    static Object[] append(Object[] values, Object last) {
        Object[] result = new Object[values.length + 1];
        System.arraycopy(values, 0, result, 0, values.length);
        result[values.length] = last;
        return result;
    }

    /** 证据的建单时间只在首次落库时写一次，重写同一条证据不会把它刷新成"刚刚"。 */
    static Object[] withCreatedAt(Object[] values, Object last) {
        Object[] result = new Object[values.length + 2];
        System.arraycopy(values, 0, result, 0, values.length);
        result[values.length] = System.currentTimeMillis();
        result[values.length + 1] = last;
        return result;
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 可空整数列：列值为 NULL 时返回 null，而不是 0（0 是合法的版本号）。 */
    static Integer intOrNull(ResultSet rows, String column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    static <T> List<T> orEmpty(List<T> value) {
        return value == null ? List.of() : value;
    }

    /** 证据的统计口径：落库时是 JSON，读回来必须是非 null 的 Map，证据描述依赖它。 */
    static Map<String, String> metadataOf(String json) {
        Map<String, String> metadata = fromJson(json, METADATA);
        return metadata == null ? Map.of() : metadata;
    }

    static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化任务快照字段失败", ex);
        }
    }

    static <T> T fromJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, type);
        } catch (Exception ex) {
            throw new IllegalStateException("解析任务快照字段失败: " + type.getSimpleName(), ex);
        }
    }

    static <T> T fromJson(String json, TypeReference<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, type);
        } catch (Exception ex) {
            throw new IllegalStateException("解析任务快照字段失败", ex);
        }
    }
}
