package com.rover.gateway.core.config;

import com.rover.common.config.ConfigItem;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlSchemaHelper;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Gateway 配置变更动作的持久操作回执库（默认 SQLite，支持配置切换 MySQL / PostgreSQL / H2）。 */
public final class GatewayConfigActionStore implements AutoCloseable {

    public static final String TRACE_SAMPLE_RATE = GatewayRuntimeConfigKeys.TRACE_SAMPLE_RATE;

    private static final Set<String> ALLOWED_VALUES = Set.of("0", "1");
    private static final String OPERATION_ID_PATTERN = "[A-Za-z0-9._:-]{1,128}";
    private static final int MAX_ACTOR_LENGTH = 128;
    private static final int MAX_EXPECTED_VALUE_LENGTH = 32;
    private static final String STATUS_PREPARED = "PREPARED";
    private static final String STATUS_APPLIED = "APPLIED";
    private static final String STATUS_PRECONDITION_FAILED = "PRECONDITION_FAILED";
    private static final String STATUS_UNKNOWN = "UNKNOWN";

    private static final String CREATE_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS gateway_config_action("
                    + "operation_id VARCHAR(128) PRIMARY KEY, "
                    + "request_hash VARCHAR(64) NOT NULL, "
                    + "config_key VARCHAR(128) NOT NULL, "
                    + "expected_value VARCHAR(256) NOT NULL, "
                    + "desired_value VARCHAR(256) NOT NULL, "
                    + "actor VARCHAR(128) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "result_json CLOB, "
                    + "created_at BIGINT NOT NULL, "
                    + "updated_at BIGINT NOT NULL)";

    private static final String INSERT_PREPARED_SQL =
            "INSERT INTO gateway_config_action("
                    + "operation_id,request_hash,config_key,expected_value,desired_value,"
                    + "actor,status,created_at,updated_at) "
                    + "VALUES(?,?,?,?,?,?,'PREPARED',?,?)";

    private static final String SETTLE_PREPARED_SQL =
            "UPDATE gateway_config_action SET status=?,result_json=?,updated_at=? "
                    + "WHERE operation_id=? AND request_hash=? AND status='PREPARED'";

    private static final String SELECT_BY_OPERATION_SQL =
            "SELECT * FROM gateway_config_action WHERE operation_id=?";

    private final RoverDataSource dataSource;
    private final GatewayRuntimeConfigManager configs;

    public GatewayConfigActionStore(Path routeOverlay, GatewayRuntimeConfigManager configs) {
        this(routeOverlay, configs, null);
    }

    public GatewayConfigActionStore(Path routeOverlay, GatewayRuntimeConfigManager configs,
                                    DatabaseConfig storageConfig) {
        Path basePath = routeOverlay.toAbsolutePath()
                .resolveSibling(routeOverlay.getFileName() + ".config-actions");
        DatabaseConfig dbConfig = storageConfig == null
                ? DatabaseConfig.sqlite(basePath)
                : storageConfig.deriveSibling(basePath, ".config-actions");
        this.dataSource = RoverDataSource.open(dbConfig);
        this.configs = Objects.requireNonNull(configs);
        try (Connection conn = open();
             Statement stmt = conn.createStatement()) {
            stmt.execute(SqlSchemaHelper.adaptDdl(CREATE_TABLE_SQL, dataSource.dialect()));
        } catch (Exception ex) {
            dataSource.close();
            throw new IllegalStateException("初始化配置动作回执库失败", ex);
        }
    }

    public DatabaseConfig databaseConfig() {
        return dataSource.config();
    }

    @Override
    public void close() {
        dataSource.close();
    }

    public synchronized Receipt execute(String operationId, String key, String expected,
                                        String desired, String actor) {
        validate(operationId, key, expected, desired, actor);
        String digest = requestHash(key, expected, desired, actor);
        Receipt existing = find(operationId);
        if (existing != null) {
            Checks.isTrue(existing.requestHash().equals(digest),
                    () -> new IdempotencyConflictException(operationId));
            return observe(existing).asReplay();
        }

        long now = System.currentTimeMillis();
        insertPrepared(operationId, digest, key, expected, desired, actor, now);
        Receipt prepared = find(operationId);
        boolean changed;
        try {
            changed = configs.updateTraceSampleRateIfCurrent(
                    prepared.expectedValue(), prepared.desiredValue());
        } catch (RuntimeException failure) {
            Map<String, Object> body = Map.of(
                    "operationId", prepared.operationId(),
                    "key", prepared.configKey(),
                    "status", STATUS_UNKNOWN,
                    "message", "配置更新返回异常，运行时或持久值可能已部分改变；不会自动重试，需人工核对");
            return prepared.withStatus(STATUS_UNKNOWN, body);
        }
        if (!changed) {
            return settle(prepared, STATUS_PRECONDITION_FAILED, "配置版本已变化，未覆盖当前值");
        }
        // If the receipt write fails after the config changed, leave PREPARED for read-only
        // reconciliation. The caller must query with this operationId; never infer from value.
        return settle(prepared, STATUS_APPLIED, "配置已生效并持久化");
    }

    public synchronized Receipt query(String operationId) {
        Checks.isTrue(operationId != null && operationId.matches(OPERATION_ID_PATTERN),
                () -> new IllegalArgumentException("operationId 无效"));
        Receipt receipt = find(operationId);
        return receipt == null ? null : observe(receipt);
    }

    /**
     * Pending operations are only observed after restart; queries and retries never issue writes.
     * The config value alone cannot prove which writer produced it, so PREPARED is never promoted
     * to a terminal result by observation (even when it currently equals the desired value).
     */
    private Receipt observe(Receipt receipt) {
        if (!STATUS_PREPARED.equals(receipt.status())) {
            return receipt;
        }
        String observedValue = currentValue(receipt.configKey());
        Map<String, Object> body = Map.of(
                "operationId", receipt.operationId(),
                "key", receipt.configKey(),
                "status", STATUS_UNKNOWN,
                "observedValue", observedValue,
                "expectedValue", receipt.expectedValue(),
                "desiredValue", receipt.desiredValue(),
                "message", "操作意图已保存但最终回执缺失；仅凭当前配置无法证明写入归属，不会自动重放");
        return receipt.withStatus(STATUS_UNKNOWN, body);
    }

    private void insertPrepared(String operationId, String digest, String key, String expected,
                                String desired, String actor, long now) {
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(INSERT_PREPARED_SQL)) {
            stmt.setString(1, operationId);
            stmt.setString(2, digest);
            stmt.setString(3, key);
            stmt.setString(4, expected);
            stmt.setString(5, desired);
            stmt.setString(6, actor);
            stmt.setLong(7, now);
            stmt.setLong(8, now);
            stmt.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("配置动作意图持久化失败，未提交", ex);
        }
    }

    private Receipt settle(Receipt receipt, String status, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operationId", receipt.operationId());
        result.put("key", receipt.configKey());
        result.put("value", receipt.desiredValue());
        result.put("status", status);
        result.put("message", message);

        long now = System.currentTimeMillis();
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(SETTLE_PREPARED_SQL)) {
            stmt.setString(1, status);
            stmt.setString(2, JsonCodec.toJson(result));
            stmt.setLong(3, now);
            stmt.setString(4, receipt.operationId());
            stmt.setString(5, receipt.requestHash());
            stmt.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("配置动作回执落库失败；请使用原 operationId 查询", ex);
        }
        return new Receipt(
                receipt.operationId(),
                receipt.requestHash(),
                receipt.configKey(),
                receipt.expectedValue(),
                receipt.desiredValue(),
                receipt.actor(),
                status,
                result,
                receipt.createdAtMillis(),
                now,
                false);
    }

    private Receipt find(String operationId) {
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(SELECT_BY_OPERATION_SQL)) {
            stmt.setString(1, operationId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String rawResult = rs.getString(8);
                Map<String, Object> result = rawResult == null
                        ? Map.of()
                        : JsonCodec.parseObjectMap(rawResult);
                return new Receipt(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        result,
                        rs.getLong(9),
                        rs.getLong(10),
                        false);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("读取配置动作回执失败", ex);
        }
    }

    private String currentValue(String key) {
        return configs.listConfigs().stream()
                .filter(item -> item.getKey().equals(key))
                .map(ConfigItem::getValue)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("白名单配置项未注册"));
    }

    private Connection open() throws Exception {
        return dataSource.getConnection();
    }

    private static void validate(String operationId, String key, String expected,
                                 String desired, String actor) {
        boolean valid = operationId != null
                && operationId.matches(OPERATION_ID_PATTERN)
                && TRACE_SAMPLE_RATE.equals(key)
                && validExpected(expected)
                && ALLOWED_VALUES.contains(desired)
                && Double.parseDouble(expected) != Double.parseDouble(desired)
                && actor != null && !actor.isBlank() && actor.length() <= MAX_ACTOR_LENGTH;
        Checks.isTrue(valid, () -> new IllegalArgumentException(
                "仅允许对 trace.sampleRate 使用明确的 0/1 变更，并提供不同旧值与新值、操作号和操作者"));
    }

    private static boolean validExpected(String value) {
        if (value == null || value.length() > MAX_EXPECTED_VALUE_LENGTH) {
            return false;
        }
        try {
            double rate = Double.parseDouble(value);
            return Double.isFinite(rate) && (rate == 0 || rate == 1);
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    static String requestHash(String key, String expected, String desired, String actor) {
        return hash(key + "|" + expected + "|" + desired + "|" + actor);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        }
    }

    public record Receipt(String operationId, String requestHash, String configKey,
                          String expectedValue, String desiredValue, String actor,
                          String status, Map<String, Object> result,
                          long createdAtMillis, long updatedAtMillis, boolean replayed) {

        public Receipt {
            result = Map.copyOf(result);
        }

        Receipt asReplay() {
            return new Receipt(operationId, requestHash, configKey, expectedValue, desiredValue,
                    actor, status, result, createdAtMillis, updatedAtMillis, true);
        }

        Receipt withStatus(String value, Map<String, Object> body) {
            return new Receipt(operationId, requestHash, configKey, expectedValue, desiredValue,
                    actor, value, body, createdAtMillis, updatedAtMillis, false);
        }
    }

    public static final class IdempotencyConflictException extends IllegalStateException {

        public IdempotencyConflictException(String operationId) {
            super("operationId 已用于不同配置意图：" + operationId);
        }
    }
}
