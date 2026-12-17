package com.rover.gateway.core.route;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import com.rover.common.db.SqlSchemaHelper;
import com.rover.common.json.JsonCodec;
import com.rover.common.util.Checks;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** 路由代次级实例隔离持久存储：默认内置 SQLite，支持配置切换 MySQL / PostgreSQL / H2。 */
public final class RouteInstanceIsolationStore implements AutoCloseable {

    private static final int MAX_ISOLATION_RECORDS = 1000;
    private static final int MAX_ACTOR_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 1000;
    private static final int MAX_CAPACITY_EVIDENCE_LENGTH = 256;
    private static final int MAX_MINIMUM_HEALTHY_AFTER = 10_000;
    private static final long MAX_EXPIRY_WINDOW_MILLIS = 7L * 24 * 60 * 60 * 1000;
    private static final String OPERATION_ID_PATTERN = "[A-Za-z0-9._:-]{1,128}";
    private static final String ISOLATION_COLUMNS =
            "route_uid,generation,route_id,service_name,service_group,instance_id,host,port,"
                    + "source,state,requested_by,reason,capacity_evidence,minimum_healthy_after,"
                    + "created_at,expires_at,version";

    private static final String CREATE_ISOLATION_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS route_instance_isolation("
                    + "route_uid VARCHAR(64) NOT NULL,"
                    + "generation BIGINT NOT NULL,"
                    + "route_id VARCHAR(128) NOT NULL,"
                    + "service_name VARCHAR(128) NOT NULL,"
                    + "service_group VARCHAR(64) NOT NULL,"
                    + "instance_id VARCHAR(191) NOT NULL,"
                    + "host VARCHAR(128) NOT NULL,"
                    + "port INT NOT NULL,"
                    + "source VARCHAR(16) NOT NULL,"
                    + "state VARCHAR(32) NOT NULL,"
                    + "requested_by VARCHAR(128) NOT NULL,"
                    + "reason VARCHAR(1000) NOT NULL,"
                    + "capacity_evidence VARCHAR(256) NOT NULL,"
                    + "minimum_healthy_after INT NOT NULL,"
                    + "created_at BIGINT NOT NULL,"
                    + "expires_at BIGINT NOT NULL,"
                    + "updated_at BIGINT NOT NULL,"
                    + "version BIGINT NOT NULL,"
                    + "PRIMARY KEY(route_uid,generation,route_id,service_name,service_group,instance_id,host,port))";

    private static final String CREATE_OPERATION_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS route_instance_isolation_operation("
                    + "operation_id VARCHAR(128) PRIMARY KEY,"
                    + "request_hash VARCHAR(64) NOT NULL,"
                    + "result_json CLOB NOT NULL,"
                    + "at_millis BIGINT NOT NULL)";

    private static final String SELECT_ALL_SQL =
            "SELECT " + ISOLATION_COLUMNS + " FROM route_instance_isolation ORDER BY updated_at DESC";

    private static final String SELECT_ACTIVE_SQL =
            "SELECT " + ISOLATION_COLUMNS + " FROM route_instance_isolation WHERE state='ISOLATED'";

    private static final String SELECT_BY_KEY_SQL =
            "SELECT " + ISOLATION_COLUMNS + " FROM route_instance_isolation "
                    + "WHERE route_uid=? AND generation=? AND route_id=? AND service_name=? "
                    + "AND service_group=? AND instance_id=? AND host=? AND port=?";

    private static final String INSERT_ISOLATION_SQL =
            "INSERT INTO route_instance_isolation ("
                    + "route_uid,generation,route_id,service_name,service_group,instance_id,host,port,"
                    + "source,state,requested_by,reason,capacity_evidence,minimum_healthy_after,"
                    + "created_at,expires_at,updated_at,version) "
                    + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String UPDATE_ISOLATION_SQL =
            "UPDATE route_instance_isolation "
                    + "SET source=?,state=?,requested_by=?,reason=?,capacity_evidence=?,"
                    + "minimum_healthy_after=?,created_at=?,expires_at=?,updated_at=?,version=? "
                    + "WHERE route_uid=? AND generation=? AND route_id=? AND service_name=? "
                    + "AND service_group=? AND instance_id=? AND host=? AND port=?";

    private static final String RESTORE_ISOLATION_SQL =
            "UPDATE route_instance_isolation "
                    + "SET state=?,requested_by=?,capacity_evidence=?,minimum_healthy_after=?,"
                    + "updated_at=?,version=? "
                    + "WHERE route_uid=? AND generation=? AND route_id=? AND service_name=? "
                    + "AND service_group=? AND instance_id=? AND host=? AND port=? AND version=?";

    private static final String COUNT_ISOLATIONS_SQL =
            "SELECT COUNT(*) FROM route_instance_isolation";

    private static final String PRUNE_RESTORED_SQL =
            "DELETE FROM route_instance_isolation WHERE state='RESTORED' AND updated_at<?";

    private static final String SELECT_OPERATION_SQL =
            "SELECT request_hash,result_json FROM route_instance_isolation_operation WHERE operation_id=?";

    private static final String INSERT_OPERATION_SQL =
            "INSERT INTO route_instance_isolation_operation(operation_id,request_hash,result_json,at_millis) "
                    + "VALUES(?,?,?,?)";

    private final RoverDataSource dataSource;
    private final SqlDialect dialect;
    private final AtomicReference<Map<String, Isolation>> active = new AtomicReference<>(Map.of());
    private volatile boolean readable = true;
    private final Object writeLock = new Object();

    public RouteInstanceIsolationStore(Path routeOverlay) {
        this(routeOverlay, null);
    }

    public RouteInstanceIsolationStore(Path routeOverlay, DatabaseConfig storageConfig) {
        Path basePath = routeOverlay.toAbsolutePath().resolveSibling(routeOverlay.getFileName() + ".isolations");
        DatabaseConfig dbConfig = storageConfig == null
                ? DatabaseConfig.sqlite(basePath)
                : storageConfig.deriveSibling(basePath, ".isolations");
        this.dataSource = RoverDataSource.open(dbConfig);
        this.dialect = dataSource.dialect();
        initialize();
        refresh();
    }

    @Override
    public void close() {
        dataSource.close();
    }

    public Isolation isolate(Key key, Source source, String actor, String reason, String capacityEvidence,
                             int minimumHealthyAfter, long expiresAt,
                             long expectedVersion, String operationId, long now) {
        return isolate(key, source, actor, reason, capacityEvidence, minimumHealthyAfter,
                expiresAt, expectedVersion, operationId, now, () -> { });
    }

    public synchronized Isolation isolate(Key key, Source source, String actor, String reason, String capacityEvidence,
                                          int minimumHealthyAfter, long expiresAt, long expectedVersion,
                                          String operationId, long now, Runnable validateCurrentState) {
        Objects.requireNonNull(validateCurrentState, "validateCurrentState");
        synchronized (writeLock) {
            validateActor(actor);
            validateOperation(operationId);
            validateIsolateRequest(source, reason, capacityEvidence, minimumHealthyAfter,
                    expiresAt, expectedVersion, now);
            String requestHash = RouteIsolationCodec.isolateHash(key, source, actor, reason, capacityEvidence,
                    minimumHealthyAfter, expiresAt, expectedVersion);
            try (Connection conn = open()) {
                conn.setAutoCommit(false);
                try {
                    Isolation replay = replay(conn, operationId, requestHash);
                    if (replay != null) {
                        conn.commit();
                        refresh(conn);
                        return replay;
                    }
                    Isolation current = find(conn, key);
                    long version = current == null ? 0 : current.version();
                    Checks.isTrue(version == expectedVersion,
                            () -> new IllegalStateException("隔离记录版本冲突，请刷新后重试"));
                    if (current != null && current.active()
                            && current.source() == Source.MANUAL && source == Source.AGENT) {
                        throw new IllegalStateException("Agent 不得覆盖人工隔离");
                    }
                    validateCurrentState.run();
                    if (current == null) {
                        ensureCapacityBelowLimit(conn);
                    }
                    long createdAt = current == null ? now : current.createdAtMillis();
                    Isolation saved = new Isolation(key, source, State.ISOLATED, actor, reason, capacityEvidence,
                            minimumHealthyAfter, createdAt, expiresAt, Math.addExact(version, 1));
                    upsertIsolation(conn, current == null, saved);
                    recordOperation(conn, operationId, requestHash, saved);
                    conn.commit();
                    refresh(conn);
                    return saved;
                } catch (Exception ex) {
                    rollbackQuietly(conn);
                    throw ex;
                } finally {
                    restoreAutoCommitQuietly(conn);
                }
            } catch (Exception ex) {
                throw failure("保存实例隔离失败", ex);
            }
        }
    }

    public Isolation restore(Key key, Source source, String actor, long expectedVersion,
                             String capacityEvidence, int minimumHealthyAfter,
                             String operationId, long now) {
        return restore(key, source, actor, expectedVersion, capacityEvidence, minimumHealthyAfter,
                operationId, now, () -> { });
    }

    public Isolation restore(Key key, Source source, String actor, long expectedVersion,
                             String capacityEvidence, int minimumHealthyAfter,
                             String operationId, long now, Runnable validateCurrentState) {
        Objects.requireNonNull(validateCurrentState, "validateCurrentState");
        synchronized (writeLock) {
            validateActor(actor);
            validateOperation(operationId);
            validateRestoreRequest(source, expectedVersion, capacityEvidence, minimumHealthyAfter);
            String requestHash = RouteIsolationCodec.restoreHash(key, source, actor, expectedVersion,
                    capacityEvidence, minimumHealthyAfter);
            try (Connection conn = open()) {
                conn.setAutoCommit(false);
                try {
                    Isolation replay = replay(conn, operationId, requestHash);
                    if (replay != null) {
                        conn.commit();
                        refresh(conn);
                        return replay;
                    }
                    Isolation current = find(conn, key);
                    if (current == null || !current.active() || current.version() != expectedVersion) {
                        throw new IllegalStateException("隔离记录已恢复、已变化或版本过期");
                    }
                    if (current.source() != source) {
                        throw new IllegalStateException(current.source() == Source.MANUAL
                                ? "Agent 不得解除人工隔离"
                                : "恢复来源与隔离来源不匹配");
                    }
                    validateCurrentState.run();
                    Isolation saved = new Isolation(key, current.source(), State.RESTORED, actor,
                            current.reason(), capacityEvidence, minimumHealthyAfter,
                            current.createdAtMillis(), current.expiresAtMillis(),
                            Math.addExact(current.version(), 1));
                    updateRestoredIsolation(conn, key, expectedVersion, now, saved);
                    recordOperation(conn, operationId, requestHash, saved);
                    conn.commit();
                    refresh(conn);
                    return saved;
                } catch (Exception ex) {
                    rollbackQuietly(conn);
                    throw ex;
                } finally {
                    restoreAutoCommitQuietly(conn);
                }
            } catch (Exception ex) {
                throw failure("恢复实例流量失败", ex);
            }
        }
    }

    public List<Isolation> list() {
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(SELECT_ALL_SQL);
             ResultSet rs = stmt.executeQuery()) {
            List<Isolation> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(RouteIsolationCodec.read(rs));
            }
            return List.copyOf(rows);
        } catch (Exception ex) {
            throw failure("读取实例隔离状态失败", ex);
        }
    }

    /** Return a prior result only when this exact operation ID still represents the same intent. */
    public synchronized Isolation replayIsolate(Key key, Source source, String actor, String reason,
                                                String capacityEvidence, int minimumHealthyAfter,
                                                long expiresAt, long expectedVersion, String operationId) {
        validateActor(actor);
        validateOperation(operationId);
        String requestHash = RouteIsolationCodec.isolateHash(key, source, actor, reason, capacityEvidence,
                minimumHealthyAfter, expiresAt, expectedVersion);
        return replayOperation(operationId, requestHash);
    }

    public synchronized Isolation replayRestore(Key key, Source source, String actor, long expectedVersion,
                                                String capacityEvidence, int minimumHealthyAfter,
                                                String operationId) {
        validateActor(actor);
        validateOperation(operationId);
        String requestHash = RouteIsolationCodec.restoreHash(key, source, actor, expectedVersion,
                capacityEvidence, minimumHealthyAfter);
        return replayOperation(operationId, requestHash);
    }

    public List<Isolation> active(String routeUid, long generation, String routeId,
                                  String serviceName, String group) {
        Map<String, Isolation> map = active.get();
        if (map.isEmpty()) {
            return List.of();
        }
        String normalizedGroup = group == null ? "" : group;
        Isolation single = null;
        List<Isolation> matched = null;
        for (Isolation row : map.values()) {
            Key key = row.key();
            if (key.generation() == generation
                    && key.routeUid().equals(routeUid)
                    && key.routeId().equals(routeId)
                    && key.serviceName().equals(serviceName)
                    && (normalizedGroup.isEmpty() || key.group().equals(normalizedGroup))) {
                if (single == null) {
                    single = row;
                } else {
                    if (matched == null) {
                        matched = new ArrayList<>(4);
                        matched.add(single);
                    }
                    matched.add(row);
                }
            }
        }
        if (matched != null) {
            return List.copyOf(matched);
        }
        return single == null ? List.of() : List.of(single);
    }

    /** Exact identity lookup for the live request snapshot, including the host/port fence. */
    public boolean isolates(Key key) {
        if (!readable) {
            return true;
        }
        Map<String, Isolation> map = active.get();
        if (map.isEmpty()) {
            return false;
        }
        return map.get(key.cacheKey()) != null;
    }

    public boolean healthy() {
        if (!readable) {
            return false;
        }
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(COUNT_ISOLATIONS_SQL);
             ResultSet rs = stmt.executeQuery()) {
            return rs.next();
        } catch (Exception ex) {
            return false;
        }
    }

    /** Runtime snapshot health; request routing must fail closed while the durable overlay is unreadable. */
    public boolean isReadable() {
        return readable;
    }

    public int pruneRestoredBefore(long cutoffMillis) {
        try (Connection conn = open();
             PreparedStatement stmt = conn.prepareStatement(PRUNE_RESTORED_SQL)) {
            stmt.setLong(1, cutoffMillis);
            return stmt.executeUpdate();
        } catch (Exception ex) {
            throw failure("清理历史隔离记录失败", ex);
        }
    }

    private Isolation replayOperation(String operationId, String requestHash) {
        synchronized (writeLock) {
            try (Connection conn = open()) {
                Isolation replayed = replay(conn, operationId, requestHash);
                if (replayed != null) {
                    refresh(conn);
                }
                return replayed;
            } catch (Exception ex) {
                throw failure("查询实例隔离操作回执失败", ex);
            }
        }
    }

    private void refresh() {
        try (Connection conn = open()) {
            refresh(conn);
        } catch (Exception ex) {
            readable = false;
            throw failure("刷新实例隔离覆盖失败", ex);
        }
    }

    private void refresh(Connection conn) {
        try (PreparedStatement stmt = conn.prepareStatement(SELECT_ACTIVE_SQL);
             ResultSet rs = stmt.executeQuery()) {
            Map<String, Isolation> snapshot = new HashMap<>();
            while (rs.next()) {
                Isolation row = RouteIsolationCodec.read(rs);
                snapshot.put(row.key().cacheKey(), row);
            }
            active.set(Map.copyOf(snapshot));
            readable = true;
        } catch (Exception ex) {
            readable = false;
            throw failure("刷新实例隔离覆盖失败", ex);
        }
    }

    private void ensureCapacityBelowLimit(Connection conn) throws Exception {
        try (PreparedStatement count = conn.prepareStatement(COUNT_ISOLATIONS_SQL);
             ResultSet rs = count.executeQuery()) {
            if (rs.next() && rs.getLong(1) >= MAX_ISOLATION_RECORDS) {
                throw new IllegalStateException("隔离记录已达 1000 条上限，请先清理已恢复历史");
            }
        }
    }

    private Isolation find(Connection conn, Key key) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(SELECT_BY_KEY_SQL)) {
            RouteIsolationCodec.bindKey(stmt, 1, key);
            stmt.setString(7, key.host());
            stmt.setInt(8, key.port());
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? RouteIsolationCodec.read(rs) : null;
            }
        }
    }

    private Isolation replay(Connection conn, String operationId, String requestHash) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(SELECT_OPERATION_SQL)) {
            stmt.setString(1, operationId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Checks.isTrue(requestHash.equals(rs.getString(1)),
                        () -> new IllegalStateException("相同操作号不能用于不同的隔离意图"));
                return RouteIsolationCodec.fromMap(JsonCodec.parseObjectMap(rs.getString(2)));
            }
        }
    }

    private void recordOperation(Connection conn, String id, String hash, Isolation row) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(INSERT_OPERATION_SQL)) {
            stmt.setString(1, id);
            stmt.setString(2, hash);
            stmt.setString(3, JsonCodec.toJson(RouteIsolationCodec.toMap(row)));
            stmt.setLong(4, System.currentTimeMillis());
            stmt.executeUpdate();
        }
    }

    private void initialize() {
        try (Connection conn = open();
             Statement stmt = conn.createStatement()) {
            stmt.execute(SqlSchemaHelper.adaptDdl(CREATE_ISOLATION_TABLE_SQL, dialect));
            stmt.execute(SqlSchemaHelper.adaptDdl(CREATE_OPERATION_TABLE_SQL, dialect));
            if (dialect.type() == DatabaseType.H2) {
                upgradeLegacyH2PrimaryKey(conn, stmt);
            }
        } catch (Exception ex) {
            throw failure("初始化 Gateway 实例隔离存储失败", ex);
        }
    }

    private static void upgradeLegacyH2PrimaryKey(Connection conn, Statement stmt) throws Exception {
        String primaryKey = null;
        String findPkSql = "SELECT constraint_name FROM information_schema.table_constraints "
                + "WHERE table_name='ROUTE_INSTANCE_ISOLATION' AND constraint_type='PRIMARY KEY'";
        try (PreparedStatement p = conn.prepareStatement(findPkSql);
             ResultSet rs = p.executeQuery()) {
            if (rs.next()) {
                primaryKey = rs.getString(1);
            }
        }
        if (primaryKey == null) {
            return;
        }
        boolean hasAddressFence = false;
        String checkColumnsSql = "SELECT COUNT(*) FROM information_schema.key_column_usage "
                + "WHERE table_name='ROUTE_INSTANCE_ISOLATION' AND constraint_name=? "
                + "AND column_name IN ('HOST','PORT')";
        try (PreparedStatement p = conn.prepareStatement(checkColumnsSql)) {
            p.setString(1, primaryKey);
            try (ResultSet rs = p.executeQuery()) {
                hasAddressFence = rs.next() && rs.getInt(1) == 2;
            }
        }
        if (!hasAddressFence) {
            stmt.execute("ALTER TABLE route_instance_isolation DROP CONSTRAINT " + primaryKey);
            stmt.execute("ALTER TABLE route_instance_isolation ADD PRIMARY KEY("
                    + "route_uid,generation,route_id,service_name,service_group,instance_id,host,port)");
        }
    }

    /** 标准 ANSI upsert（INSERT / UPDATE），兼容 SQLite / MySQL / PostgreSQL / H2。 */
    private static void upsertIsolation(Connection conn, boolean insertNew, Isolation saved) throws Exception {
        if (insertNew) {
            try (PreparedStatement stmt = conn.prepareStatement(INSERT_ISOLATION_SQL)) {
                RouteIsolationCodec.bindInsert(stmt, saved);
                stmt.executeUpdate();
            }
            return;
        }
        try (PreparedStatement stmt = conn.prepareStatement(UPDATE_ISOLATION_SQL)) {
            stmt.setString(1, saved.source().name());
            stmt.setString(2, saved.state().name());
            stmt.setString(3, saved.requestedBy());
            stmt.setString(4, saved.reason());
            stmt.setString(5, saved.capacityEvidence());
            stmt.setInt(6, saved.minimumHealthyAfter());
            stmt.setLong(7, saved.createdAtMillis());
            stmt.setLong(8, saved.expiresAtMillis());
            stmt.setLong(9, System.currentTimeMillis());
            stmt.setLong(10, saved.version());
            RouteIsolationCodec.bindKey(stmt, 11, saved.key());
            stmt.setString(17, saved.key().host());
            stmt.setInt(18, saved.key().port());
            stmt.executeUpdate();
        }
    }

    private static void updateRestoredIsolation(Connection conn, Key key, long expectedVersion,
                                                long now, Isolation saved) throws Exception {
        try (PreparedStatement stmt = conn.prepareStatement(RESTORE_ISOLATION_SQL)) {
            stmt.setString(1, saved.state().name());
            stmt.setString(2, saved.requestedBy());
            stmt.setString(3, saved.capacityEvidence());
            stmt.setInt(4, saved.minimumHealthyAfter());
            stmt.setLong(5, now);
            stmt.setLong(6, saved.version());
            RouteIsolationCodec.bindKey(stmt, 7, key);
            stmt.setString(13, key.host());
            stmt.setInt(14, key.port());
            stmt.setLong(15, expectedVersion);
            Checks.isTrue(stmt.executeUpdate() == 1,
                    () -> new IllegalStateException("隔离记录并发变化，请刷新后重试"));
        }
    }

    private Connection open() throws Exception {
        return dataSource.getConnection();
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (Exception ignored) {
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn) {
        try {
            conn.setAutoCommit(true);
        } catch (Exception ignored) {
        }
    }

    private static void validateIsolateRequest(Source source, String reason, String capacityEvidence,
                                               int minimumHealthyAfter, long expiresAt,
                                               long expectedVersion, long now) {
        boolean valid = source != null
                && reason != null && !reason.isBlank() && reason.length() <= MAX_REASON_LENGTH
                && capacityEvidence != null && !capacityEvidence.isBlank()
                && capacityEvidence.length() <= MAX_CAPACITY_EVIDENCE_LENGTH
                && minimumHealthyAfter >= 1 && minimumHealthyAfter <= MAX_MINIMUM_HEALTHY_AFTER
                && expiresAt > now && expiresAt - now <= MAX_EXPIRY_WINDOW_MILLIS
                && expectedVersion >= 0;
        Checks.isTrue(valid, () -> new IllegalArgumentException("隔离来源、原因、有效期或版本无效"));
    }

    private static void validateRestoreRequest(Source source, long expectedVersion,
                                               String capacityEvidence, int minimumHealthyAfter) {
        boolean valid = source != null
                && expectedVersion >= 1
                && capacityEvidence != null && !capacityEvidence.isBlank()
                && capacityEvidence.length() <= MAX_CAPACITY_EVIDENCE_LENGTH
                && minimumHealthyAfter >= 1 && minimumHealthyAfter <= MAX_MINIMUM_HEALTHY_AFTER;
        Checks.isTrue(valid, () -> new IllegalArgumentException("恢复来源、版本或容量证据无效"));
    }

    private static void validateActor(String actor) {
        Checks.isTrue(actor != null && !actor.isBlank() && actor.length() <= MAX_ACTOR_LENGTH,
                () -> new IllegalArgumentException("操作者无效"));
    }

    private static void validateOperation(String id) {
        Checks.isTrue(id != null && id.matches(OPERATION_ID_PATTERN),
                () -> new IllegalArgumentException("operationId 无效"));
    }

    private static RuntimeException failure(String message, Exception ex) {
        return ex instanceof RuntimeException runtimeEx
                ? runtimeEx
                : new IllegalStateException(message, ex);
    }

    public record Key(String routeUid, long generation, String routeId, String serviceName, String group,
                      String instanceId, String host, int port) {

        public Key {
            boolean invalid = blank(routeUid)
                    || generation <= 0
                    || blank(routeId)
                    || blank(serviceName)
                    || blank(instanceId)
                    || blank(host)
                    || port < 1
                    || port > 65535;
            Checks.isTrue(!invalid, () -> new IllegalArgumentException("路由/实例身份不完整"));
            group = group == null ? "" : group;
        }

        private static boolean blank(String value) {
            return value == null || value.isBlank();
        }

        public String cacheKey() {
            return canonical();
        }

        String canonical() {
            StringBuilder sb = new StringBuilder(96);
            appendLengthPrefixed(sb, routeUid);
            appendLengthPrefixed(sb, Long.toString(generation));
            appendLengthPrefixed(sb, routeId);
            appendLengthPrefixed(sb, serviceName);
            appendLengthPrefixed(sb, group);
            appendLengthPrefixed(sb, instanceId);
            appendLengthPrefixed(sb, host);
            appendLengthPrefixed(sb, Integer.toString(port));
            return sb.toString();
        }

        private static void appendLengthPrefixed(StringBuilder sb, String value) {
            sb.append(value.length()).append(':').append(value);
        }
    }

    public record Isolation(Key key, Source source, State state, String requestedBy, String reason,
                            String capacityEvidence, int minimumHealthyAfter,
                            long createdAtMillis, long expiresAtMillis, long version) {

        public boolean active() {
            return state == State.ISOLATED;
        }

        public String lifecycle(long now) {
            return active() && now >= expiresAtMillis ? "EXPIRED_PENDING_REVIEW" : state.name();
        }
    }

    public enum Source {
        MANUAL,
        AGENT
    }

    public enum State {
        ISOLATED,
        RESTORED
    }
}
