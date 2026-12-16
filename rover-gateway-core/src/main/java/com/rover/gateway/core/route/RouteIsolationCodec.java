package com.rover.gateway.core.route;

import com.rover.gateway.core.route.RouteInstanceIsolationStore.Isolation;
import com.rover.gateway.core.route.RouteInstanceIsolationStore.Key;
import com.rover.gateway.core.route.RouteInstanceIsolationStore.Source;
import com.rover.gateway.core.route.RouteInstanceIsolationStore.State;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * {@link RouteInstanceIsolationStore} 的 JDBC 绑定、结果集反序列化、操作回执 Map 编解码与请求摘要辅助类。
 */
final class RouteIsolationCodec {

    private RouteIsolationCodec() { }

    static void bindInsert(PreparedStatement stmt, Isolation value) throws Exception {
        Key key = value.key();
        bindKey(stmt, 1, key);
        stmt.setString(7, key.host());
        stmt.setInt(8, key.port());
        stmt.setString(9, value.source().name());
        stmt.setString(10, value.state().name());
        stmt.setString(11, value.requestedBy());
        stmt.setString(12, value.reason());
        stmt.setString(13, value.capacityEvidence());
        stmt.setInt(14, value.minimumHealthyAfter());
        stmt.setLong(15, value.createdAtMillis());
        stmt.setLong(16, value.expiresAtMillis());
        stmt.setLong(17, System.currentTimeMillis());
        stmt.setLong(18, value.version());
    }

    static void bindKey(PreparedStatement stmt, int start, Key key) throws Exception {
        stmt.setString(start, key.routeUid());
        stmt.setLong(start + 1, key.generation());
        stmt.setString(start + 2, key.routeId());
        stmt.setString(start + 3, key.serviceName());
        stmt.setString(start + 4, key.group());
        stmt.setString(start + 5, key.instanceId());
    }

    static Isolation read(ResultSet rs) throws Exception {
        Key key = new Key(
                rs.getString(1),
                rs.getLong(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getInt(8));
        return new Isolation(
                key,
                Source.valueOf(rs.getString(9)),
                State.valueOf(rs.getString(10)),
                rs.getString(11),
                rs.getString(12),
                rs.getString(13),
                rs.getInt(14),
                rs.getLong(15),
                rs.getLong(16),
                rs.getLong(17));
    }

    static Map<String, Object> toMap(Isolation value) {
        Key key = value.key();
        return Map.ofEntries(
                Map.entry("routeUid", key.routeUid()),
                Map.entry("generation", key.generation()),
                Map.entry("routeId", key.routeId()),
                Map.entry("serviceName", key.serviceName()),
                Map.entry("group", key.group()),
                Map.entry("instanceId", key.instanceId()),
                Map.entry("host", key.host()),
                Map.entry("port", key.port()),
                Map.entry("source", value.source().name()),
                Map.entry("state", value.state().name()),
                Map.entry("requestedBy", value.requestedBy()),
                Map.entry("reason", value.reason()),
                Map.entry("capacityEvidence", value.capacityEvidence()),
                Map.entry("minimumHealthyAfter", value.minimumHealthyAfter()),
                Map.entry("createdAtMillis", value.createdAtMillis()),
                Map.entry("expiresAtMillis", value.expiresAtMillis()),
                Map.entry("version", value.version()));
    }

    static Isolation fromMap(Map<String, Object> map) {
        Key key = new Key(
                stringField(map, "routeUid"),
                longField(map, "generation"),
                stringField(map, "routeId"),
                stringField(map, "serviceName"),
                stringField(map, "group"),
                stringField(map, "instanceId"),
                stringField(map, "host"),
                (int) longField(map, "port"));
        return new Isolation(
                key,
                Source.valueOf(stringField(map, "source")),
                State.valueOf(stringField(map, "state")),
                stringField(map, "requestedBy"),
                stringField(map, "reason"),
                stringField(map, "capacityEvidence"),
                (int) longField(map, "minimumHealthyAfter"),
                longField(map, "createdAtMillis"),
                longField(map, "expiresAtMillis"),
                longField(map, "version"));
    }

    static String isolateHash(Key key, Source source, String actor, String reason,
                              String capacityEvidence, int minimumHealthyAfter,
                              long expiresAt, long expectedVersion) {
        return hash("ISOLATE|" + key.canonical() + "|" + source + "|" + actor + "|" + reason
                + "|" + capacityEvidence + "|" + minimumHealthyAfter + "|" + expiresAt + "|" + expectedVersion);
    }

    static String restoreHash(Key key, Source source, String actor, long expectedVersion,
                              String capacityEvidence, int minimumHealthyAfter) {
        return hash("RESTORE|" + key.canonical() + "|" + source + "|" + actor + "|" + expectedVersion
                + "|" + capacityEvidence + "|" + minimumHealthyAfter);
    }

    private static String stringField(Map<String, Object> map, String key) {
        return Objects.toString(map.get(key), "");
    }

    private static long longField(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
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
}
