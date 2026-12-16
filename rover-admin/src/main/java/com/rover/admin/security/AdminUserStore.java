package com.rover.admin.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rover.admin.config.AdminProperties;
import com.rover.agent.core.util.AuditActor;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import com.rover.common.db.SqlSchemaHelper;
import com.rover.common.util.Checks;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 控制台账号存在记录库同一份数据库里的 {@code admin_user} 表（默认 SQLite，支持 MySQL / PostgreSQL / H2）。
 *
 * 目前只有一个共用账号：表是空的就写入 admin / admin。已有记录不覆盖，避免重启把口令打回默认值。
 */
@Component
public class AdminUserStore implements UserDetailsService {

    private static final Logger log = LoggerFactory.getLogger(AdminUserStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern USERNAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Set<String> ALLOWED_ROLES = Set.of(
            "ADMIN", "VIEWER", "OPERATOR", "APPROVER", "POLICY_ADMIN");
    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final int MAX_PASSWORD_LENGTH = 256;

    /** 首次建库时写入的共用账号。 */
    public static final String DEFAULT_USERNAME = "admin";

    /** 首次建库时写入的共用口令，库里只存哈希。 */
    public static final String DEFAULT_PASSWORD = "admin";

    private final Connection connection;
    private final PasswordEncoder encoder;

    public record Account(String username, List<String> roles, String namespace, boolean enabled) { }

    public AdminUserStore(AdminProperties properties, PasswordEncoder encoder) {
        this.encoder = encoder;
        DatabaseConfig dbConfig = properties.toDatabaseConfig();
        try {
            connection = RoverDataSource.openDirectConnection(dbConfig);
            ensureTable(SqlDialect.forType(dbConfig.type()));
            seedIfEmpty(encoder, properties.getBootstrapPassword());
        } catch (SQLException ex) {
            throw new IllegalStateException("打开控制台用户表失败: " + dbConfig.displayTarget(), ex);
        }
        log.info("控制台用户表已就绪，默认账号 {}。存储位置: {}", DEFAULT_USERNAME, dbConfig.displayTarget());
    }

    @Override
    public synchronized UserDetails loadUserByUsername(String username) {
        String hash = findHash(username);
        Account account = account(username);
        if (hash == null || account == null || !account.enabled()) {
            throw new UsernameNotFoundException("用户名或口令不正确");
        }
        return User.withUsername(username)
                .password(hash)
                .roles(account.roles().toArray(String[]::new))
                .build();
    }

    @PreDestroy
    public void close() {
        try {
            connection.close();
        } catch (SQLException ex) {
            log.warn("关闭控制台用户表连接失败", ex);
        }
    }

    public synchronized Account account(String username) {
        if (username == null) {
            return null;
        }
        String sql = "SELECT username, roles, resource_namespace, enabled FROM admin_user WHERE username=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, username);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? readAccount(rows) : null;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("读取身份权限失败", ex);
        }
    }

    boolean usesDefaultPassword() {
        String hash = findHash(DEFAULT_USERNAME);
        return hash != null && encoder.matches(DEFAULT_PASSWORD, hash);
    }

    /** 当前登录账号自助修改口令：校验旧口令与新口令强度，写入 BCrypt 哈希并落审计记录。 */
    public synchronized void changeOwnPassword(
            String username, String currentPassword, String newPassword) {
        Checks.isNotBlank(username, () -> new IllegalArgumentException("账号不能为空"));
        Checks.isTrue(currentPassword != null && !currentPassword.isEmpty(),
                () -> new IllegalArgumentException("当前口令不能为空"));
        Checks.isTrue(newPassword != null && !newPassword.isBlank(),
                () -> new IllegalArgumentException("新口令不能为空"));
        Checks.inRange(
                newPassword.length(),
                MIN_PASSWORD_LENGTH,
                MAX_PASSWORD_LENGTH,
                () -> new IllegalArgumentException("新口令长度须为 12~256 字符"));
        Checks.isTrue(!DEFAULT_PASSWORD.equals(newPassword),
                () -> new IllegalArgumentException("新口令不能使用默认弱口令"));
        Checks.isTrue(!newPassword.equals(currentPassword),
                () -> new IllegalArgumentException("新口令不能与当前口令相同"));

        String hash = findHash(username);
        Account account = account(username);
        Checks.isTrue(hash != null && account != null && account.enabled(),
                () -> new IllegalArgumentException("账号不存在或已停用"));
        Checks.isTrue(encoder.matches(currentPassword, hash),
                () -> new IllegalArgumentException("当前口令不正确"));

        String nextHash = encoder.encode(newPassword);
        transaction(() -> {
            try {
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE admin_user SET password_hash=? WHERE username=?")) {
                    update.setString(1, nextHash);
                    update.setString(2, username);
                    update.executeUpdate();
                }
                writePasswordAudit(username, account.namespace());
                return null;
            } catch (SQLException ex) {
                throw new IllegalStateException("修改口令失败", ex);
            }
        });
    }

    private void writePasswordAudit(String username, String namespace) throws SQLException {
        String auditSql = "INSERT INTO agent_audit("
                + "event_kind, aggregate_id, actor, resource_namespace, payload_json, created_at"
                + ") VALUES(?, ?, ?, ?, ?, ?)";
        try (PreparedStatement audit = connection.prepareStatement(auditSql)) {
            audit.setString(1, "PASSWORD_CHANGED");
            audit.setString(2, username);
            audit.setString(3, AuditActor.current(username));
            audit.setString(4, namespace);
            audit.setString(5, "{\"selfService\":true}");
            audit.setLong(6, System.currentTimeMillis());
            audit.executeUpdate();
        }
    }

    public synchronized List<Account> accounts() {
        String sql = "SELECT username, roles, resource_namespace, enabled FROM admin_user ORDER BY username";
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            List<Account> result = new ArrayList<>();
            while (rows.next()) {
                result.add(readAccount(rows));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("读取账号清单失败", ex);
        }
    }

    /** 受控管理入口；密码只保存 BCrypt 哈希，权限变更由每次请求/执行实时读取。 */
    public synchronized Account saveAccount(
            String username,
            String password,
            Set<String> roles,
            String namespace,
            boolean enabled) {
        boolean validIdentity = username != null
                && USERNAME_PATTERN.matcher(username).matches()
                && roles != null
                && !roles.isEmpty()
                && ALLOWED_ROLES.containsAll(roles);
        Checks.isTrue(validIdentity, () -> new IllegalArgumentException("账号标识或角色不合法"));

        Account previous = account(username);
        if (isRemovingLastAdmin(username, previous, roles, enabled)) {
            throw new IllegalArgumentException("不能停用或降权最后一个管理员");
        }

        String passwordHash = resolvePasswordHash(username, password);
        String sortedRoles = roles.stream().sorted().collect(Collectors.joining(","));

        return transaction(() -> {
            try {
                upsertAccount(username, passwordHash, sortedRoles, namespace, enabled);
                Account saved = account(username);
                writeAccountAudit(username, namespace, saved);
                return saved;
            } catch (SQLException | JsonProcessingException ex) {
                throw new IllegalStateException("保存身份权限及审计失败", ex);
            }
        });
    }

    private boolean isRemovingLastAdmin(
            String username,
            Account previous,
            Set<String> newRoles,
            boolean newEnabled) {
        if (previous == null || !previous.enabled() || !previous.roles().contains("ADMIN")) {
            return false;
        }
        if (newEnabled && newRoles.contains("ADMIN")) {
            return false;
        }
        return accounts().stream()
                .noneMatch(other -> !other.username().equals(username)
                        && other.enabled()
                        && other.roles().contains("ADMIN"));
    }

    private String resolvePasswordHash(String username, String password) {
        String hash = findHash(username);
        if (password != null && !password.isBlank()) {
            Checks.inRange(
                    password.length(),
                    MIN_PASSWORD_LENGTH,
                    MAX_PASSWORD_LENGTH,
                    () -> new IllegalArgumentException("新口令长度须为 12~256 字符"));
            hash = encoder.encode(password);
        }
        return Checks.isNotNull(hash, () -> new IllegalArgumentException("新账号必须提供口令"));
    }

    private void upsertAccount(
            String username,
            String passwordHash,
            String sortedRoles,
            String namespace,
            boolean enabled) throws SQLException {
        int updated;
        String updateSql = "UPDATE admin_user "
                + "SET password_hash=?, roles=?, resource_namespace=?, enabled=? "
                + "WHERE username=?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setString(1, passwordHash);
            update.setString(2, sortedRoles);
            update.setString(3, namespace);
            update.setBoolean(4, enabled);
            update.setString(5, username);
            updated = update.executeUpdate();
        }
        if (updated == 0) {
            String insertSql = "INSERT INTO admin_user "
                    + "(username, password_hash, roles, resource_namespace, enabled) VALUES(?, ?, ?, ?, ?)";
            try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
                insert.setString(1, username);
                insert.setString(2, passwordHash);
                insert.setString(3, sortedRoles);
                insert.setString(4, namespace);
                insert.setBoolean(5, enabled);
                insert.executeUpdate();
            }
        }
    }

    private void writeAccountAudit(String username, String namespace, Account saved)
            throws SQLException, JsonProcessingException {
        String auditSql = "INSERT INTO agent_audit("
                + "event_kind, aggregate_id, actor, resource_namespace, payload_json, created_at"
                + ") VALUES(?, ?, ?, ?, ?, ?)";
        try (PreparedStatement audit = connection.prepareStatement(auditSql)) {
            audit.setString(1, "ACCOUNT_CHANGED");
            audit.setString(2, username);
            audit.setString(3, AuditActor.current("local-account-management"));
            audit.setString(4, namespace);
            audit.setString(5, JSON.writeValueAsString(saved));
            audit.setLong(6, System.currentTimeMillis());
            audit.executeUpdate();
        }
    }

    private void ensureTable(SqlDialect dialect) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS admin_user ("
                    + "username VARCHAR(64) PRIMARY KEY, "
                    + "password_hash VARCHAR(100) NOT NULL)");
        }
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_user", "roles", "VARCHAR(200) DEFAULT 'ADMIN' NOT NULL");
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_user", "resource_namespace", "VARCHAR(64)");
        SqlSchemaHelper.addColumnIfAbsent(
                connection, dialect, "admin_user", "enabled", "BOOLEAN DEFAULT TRUE NOT NULL");
    }

    private <T> T transaction(Supplier<T> operation) {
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
            throw new IllegalStateException("账号状态事务失败", error);
        }
    }

    private static Account readAccount(ResultSet rows) throws SQLException {
        List<String> roles = Arrays.stream(rows.getString("roles").split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
        return new Account(
                rows.getString("username"),
                roles,
                rows.getString("resource_namespace"),
                rows.getBoolean("enabled"));
    }

    /** 没有账号时才播种。已有任何用户就保持原样。 */
    private void seedIfEmpty(PasswordEncoder encoder, String bootstrapPassword) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet count = statement.executeQuery("SELECT COUNT(*) FROM admin_user")) {
            count.next();
            if (count.getInt(1) > 0) {
                return;
            }
        }
        boolean hasBootstrapPassword = bootstrapPassword != null && !bootstrapPassword.isBlank();
        if (hasBootstrapPassword && bootstrapPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("引导口令至少 12 字符");
        }
        String rawPassword = hasBootstrapPassword ? bootstrapPassword : DEFAULT_PASSWORD;
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO admin_user (username, password_hash) VALUES (?, ?)")) {
            insert.setString(1, DEFAULT_USERNAME);
            insert.setString(2, encoder.encode(rawPassword));
            insert.executeUpdate();
        }
        log.info("已写入默认控制台账号 {}，口令为初始值，请登录后知悉多人共用这一账号", DEFAULT_USERNAME);
    }

    private String findHash(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT password_hash FROM admin_user WHERE username = ?")) {
            statement.setString(1, username.trim());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("查询控制台用户失败", ex);
        }
    }
}
