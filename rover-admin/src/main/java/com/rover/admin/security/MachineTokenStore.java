package com.rover.admin.security;

import com.rover.admin.security.AgentSecurityService.IssuedToken;
import com.rover.admin.security.AgentSecurityService.Machine;
import com.rover.common.util.Checks;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 机器来源令牌存储：负责签发、哈希校验、列举与撤销 {@code admin_agent_token} 记录。
 * 原始秘密仅在签发响应中返回一次，库内仅保存 SHA-256 摘要。
 */
final class MachineTokenStore {

    static final String PURPOSE_ALERT = "ALERT";
    static final String PURPOSE_RELEASE = "RELEASE";

    private static final Set<String> VALID_PURPOSES = Set.of(PURPOSE_ALERT, PURPOSE_RELEASE);
    private static final Pattern CONNECTOR_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String TOKEN_PREFIX = "rvr_";
    private static final int TOKEN_RANDOM_BYTES = 32;
    private static final int MAX_TOKEN_LENGTH = 256;
    private static final long DEFAULT_TTL_MILLIS = Duration.ofDays(30).toMillis();
    private static final long MAX_TTL_MILLIS = Duration.ofDays(365).toMillis();

    private final SecurityJdbcSupport jdbc;
    private final SecureRandom secureRandom = new SecureRandom();

    MachineTokenStore(SecurityJdbcSupport jdbc) {
        this.jdbc = jdbc;
    }

    IssuedToken issue(String actor, String name, Long expiresAtMillis, String purpose, Runnable alertHandlerCheck) {
        String tokenPurpose = purpose == null ? PURPOSE_ALERT : purpose;
        Checks.isTrue(
                VALID_PURPOSES.contains(tokenPurpose),
                () -> new IllegalArgumentException("令牌用途必须为 ALERT 或 RELEASE"));
        if (PURPOSE_ALERT.equals(tokenPurpose)) {
            alertHandlerCheck.run();
        }
        Checks.isTrue(
                name != null && CONNECTOR_NAME_PATTERN.matcher(name).matches(),
                () -> new IllegalArgumentException("机器来源名称不合法"));

        long now = jdbc.nowMillis();
        long expiry = expiresAtMillis == null ? now + DEFAULT_TTL_MILLIS : expiresAtMillis;
        Checks.isTrue(
                expiry > now && expiry - now <= MAX_TTL_MILLIS,
                () -> new IllegalArgumentException("令牌有效期必须在未来一年以内"));

        byte[] random = new byte[TOKEN_RANDOM_BYTES];
        secureRandom.nextBytes(random);
        String secret = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String id = UUID.randomUUID().toString();
        String principal = "connector:" + name;

        String sql = "INSERT INTO admin_agent_token("
                + "token_id, principal, token_hash, resource_namespace, expires_at, revoked, created_by, purpose"
                + ") VALUES(?, ?, ?, ?, ?, ?, ?, ?)";
        return jdbc.transaction(() -> {
            try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
                statement.setString(1, id);
                statement.setString(2, principal);
                statement.setString(3, digest(secret));
                statement.setString(4, jdbc.resourceNamespace());
                statement.setLong(5, expiry);
                statement.setBoolean(6, false);
                statement.setString(7, actor);
                statement.setString(8, tokenPurpose);
                statement.executeUpdate();
                jdbc.audit(
                        "CONNECTOR_ISSUED",
                        id,
                        actor,
                        Map.of("principal", principal, "expiresAtMillis", expiry, "purpose", tokenPurpose));
                return new IssuedToken(id, principal, secret, expiry);
            } catch (SQLException ex) {
                throw new IllegalStateException("创建机器身份失败", ex);
            }
        });
    }

    Machine authenticate(String token, Runnable alertHandlerCheck) {
        if (token == null || token.length() > MAX_TOKEN_LENGTH || !token.startsWith(TOKEN_PREFIX)) {
            return null;
        }
        String sql = "SELECT * FROM admin_agent_token WHERE token_hash=?";
        try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
            statement.setString(1, digest(token));
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                Machine machine = readRow(row);
                boolean invalid = !VALID_PURPOSES.contains(machine.purpose())
                        || machine.revoked()
                        || machine.expiresAtMillis() <= jdbc.nowMillis()
                        || !machine.namespace().equals(jdbc.resourceNamespace());
                if (invalid) {
                    return null;
                }
                if (PURPOSE_ALERT.equals(machine.purpose())) {
                    alertHandlerCheck.run();
                }
                return machine;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取机器身份失败", ex);
        }
    }

    List<Machine> listAll() {
        String sql = "SELECT * FROM admin_agent_token ORDER BY token_id";
        try (Statement statement = jdbc.connection().createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            List<Machine> result = new ArrayList<>();
            while (rows.next()) {
                result.add(readRow(rows));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("读取机器身份列表失败", ex);
        }
    }

    boolean revoke(String actor, String id) {
        String sql = "UPDATE admin_agent_token SET revoked=TRUE WHERE token_id=?";
        return jdbc.transaction(() -> {
            try (PreparedStatement statement = jdbc.connection().prepareStatement(sql)) {
                statement.setString(1, id);
                boolean changed = statement.executeUpdate() == 1;
                if (changed) {
                    jdbc.audit("CONNECTOR_REVOKED", id, actor, Map.of("id", id));
                }
                return changed;
            } catch (SQLException ex) {
                throw new IllegalStateException("撤销机器身份失败", ex);
            }
        });
    }

    private static Machine readRow(ResultSet row) throws SQLException {
        return new Machine(
                row.getString("token_id"),
                row.getString("principal"),
                row.getString("resource_namespace"),
                row.getLong("expires_at"),
                row.getBoolean("revoked"),
                row.getString("created_by"),
                row.getString("purpose"));
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
