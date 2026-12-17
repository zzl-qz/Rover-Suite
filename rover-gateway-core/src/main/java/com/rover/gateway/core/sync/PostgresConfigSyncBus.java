package com.rover.gateway.core.sync;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.util.Checks;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;

/**
 * 基于 PostgreSQL 原生 {@code LISTEN <channel>} / {@code NOTIFY <channel>, '<json>'} 的多节点实时配置同步总线。
 *
 * <p>无需额外部署 Redis，直接复用现有 PostgreSQL JDBC 驱动（通过反射调用 {@code PGConnection.getNotifications(int)}
 * 以保持运行时驱动解耦）；独立守护监听线程负责阻塞等待通知，断线后自动指数退避重连并重新执行 {@code LISTEN}。
 */
@Slf4j
public final class PostgresConfigSyncBus extends AbstractConfigSyncBus {

    private static final Pattern PG_IDENTIFIER_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");
    private static final int MAX_NOTIFY_PAYLOAD_BYTES = 7_900;
    private static final long JOIN_TIMEOUT_MILLIS = 2_000L;

    /** 建立数据库连接的函数式抽象（隔离直连、连接池与测试替身）。 */
    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection open() throws SQLException;
    }

    /** 单条 PostgreSQL 异步通知载荷。 */
    public record Notification(String channel, String payload) {
    }

    /** 通知轮询器抽象：默认通过 PostgreSQL JDBC {@code PGConnection.getNotifications(int)} 实现。 */
    @FunctionalInterface
    public interface NotificationPoller {
        List<Notification> poll(Connection connection, int timeoutMillis) throws SQLException;
    }

    private final ConnectionSupplier listenConnectionSupplier;
    private final ConnectionSupplier publishConnectionSupplier;
    private final NotificationPoller notificationPoller;
    private final AutoCloseable ownedResource;
    private final int pollTimeoutMillis;

    private final AtomicReference<Thread> listenerThreadRef = new AtomicReference<>();
    private final AtomicReference<Connection> activeListenConnection = new AtomicReference<>();
    private final AtomicBoolean listening = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger();

    /** 基于 {@link DatabaseConfig} 构造：LISTEN 使用独立直连，NOTIFY 复用池化数据源。 */
    public PostgresConfigSyncBus(DatabaseConfig databaseConfig, ConfigSyncSettings settings) {
        this(
                () -> RoverDataSource.openDirectConnection(
                        Checks.isNotNull(databaseConfig, () -> new IllegalArgumentException("DatabaseConfig 不能为空"))),
                RoverDataSource.open(databaseConfig),
                settings);
    }

    private PostgresConfigSyncBus(
            ConnectionSupplier listenSupplier,
            RoverDataSource publishPool,
            ConfigSyncSettings settings) {
        this(listenSupplier, publishPool::getConnection, PgJdbcNotificationPoller.INSTANCE, publishPool, settings);
    }

    /** 基于外部 {@link DataSource} 构造（关闭总线时不会关闭外部数据源）。 */
    public PostgresConfigSyncBus(DataSource dataSource, ConfigSyncSettings settings) {
        this(
                Checks.isNotNull(dataSource, () -> new IllegalArgumentException("DataSource 不能为空"))::getConnection,
                dataSource::getConnection,
                PgJdbcNotificationPoller.INSTANCE,
                null,
                settings);
    }

    /** 可注入连接提供器与通知轮询器的完整构造方法，便于离线单元测试与故障注入。 */
    public PostgresConfigSyncBus(
            ConnectionSupplier listenConnectionSupplier,
            ConnectionSupplier publishConnectionSupplier,
            NotificationPoller notificationPoller,
            ConfigSyncSettings settings) {
        this(listenConnectionSupplier, publishConnectionSupplier, notificationPoller, null, settings);
    }

    private PostgresConfigSyncBus(
            ConnectionSupplier listenConnectionSupplier,
            ConnectionSupplier publishConnectionSupplier,
            NotificationPoller notificationPoller,
            AutoCloseable ownedResource,
            ConfigSyncSettings settings) {
        super(settings);
        validateChannelName(settings.channel());
        this.listenConnectionSupplier = Checks.isNotNull(
                listenConnectionSupplier, () -> new IllegalArgumentException("listenConnectionSupplier 不能为空"));
        this.publishConnectionSupplier = Checks.isNotNull(
                publishConnectionSupplier, () -> new IllegalArgumentException("publishConnectionSupplier 不能为空"));
        this.notificationPoller = Checks.isNotNull(
                notificationPoller, () -> new IllegalArgumentException("notificationPoller 不能为空"));
        this.ownedResource = ownedResource;
        this.pollTimeoutMillis = (int) Math.min(Integer.MAX_VALUE, Math.max(10L, settings.pollIntervalMillis()));
    }

    @Override
    public void start() {
        Checks.isTrue(!closed.get(), () -> new IllegalStateException("PostgresConfigSyncBus 已关闭，不能重复启动"));
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(this::listenLoop, "rover-pg-sync-" + nodeId());
        thread.setDaemon(true);
        listenerThreadRef.set(thread);
        thread.start();
    }

    @Override
    public void publish(ConfigSyncEvent event) {
        Checks.isNotNull(event, () -> new IllegalArgumentException("ConfigSyncEvent 不能为空"));
        if (closed.get()) {
            return;
        }
        String json = event.toJson();
        int payloadBytes = json.getBytes(StandardCharsets.UTF_8).length;
        Checks.isTrue(payloadBytes <= MAX_NOTIFY_PAYLOAD_BYTES,
                () -> new IllegalArgumentException("PostgreSQL NOTIFY 载荷超过上限: " + payloadBytes));
        String notifySql = "NOTIFY " + settings.channel() + ", '" + escapeSqlLiteral(json) + "'";
        try (Connection conn = publishConnectionSupplier.open();
             Statement stmt = conn.createStatement()) {
            stmt.execute(notifySql);
            log.debug("已发送 PostgreSQL NOTIFY 配置同步事件: channel={}, eventId={}, topic={}, revision={}",
                    settings.channel(), event.eventId(), event.topic(), event.revision());
        } catch (SQLException ex) {
            log.warn("发送 PostgreSQL NOTIFY 失败: channel={}, eventId={}, reason={}",
                    settings.channel(), event.eventId(), ex.getMessage());
        }
    }

    /** 当前监听线程是否已成功执行 {@code LISTEN} 并处于接收态。 */
    public boolean isListening() {
        return isRunning() && listening.get();
    }

    /** 累计断线重连次数（用于监控与测试验证）。 */
    public int reconnectAttempts() {
        return reconnectAttempts.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        listening.set(false);
        closeQuietly(activeListenConnection.getAndSet(null));
        Thread thread = listenerThreadRef.getAndSet(null);
        if (thread != null) {
            thread.interrupt();
            if (thread != Thread.currentThread()) {
                try {
                    thread.join(JOIN_TIMEOUT_MILLIS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        clearListeners();
        if (ownedResource != null) {
            try {
                ownedResource.close();
            } catch (Exception ex) {
                log.debug("关闭 PostgreSQL 发布数据源异常: {}", ex.getMessage());
            }
        }
    }

    private void listenLoop() {
        long backoffMillis = settings.reconnectInitialDelayMillis();
        while (running.get() && !closed.get()) {
            Connection connection = null;
            try {
                connection = listenConnectionSupplier.open();
                activeListenConnection.set(connection);
                if (!connection.getAutoCommit()) {
                    connection.setAutoCommit(true);
                }
                try (Statement stmt = connection.createStatement()) {
                    stmt.execute("LISTEN " + settings.channel());
                }
                listening.set(true);
                backoffMillis = settings.reconnectInitialDelayMillis();
                log.info("PostgreSQL LISTEN 配置同步已就绪: nodeId={}, channel={}", nodeId(), settings.channel());

                while (running.get() && !closed.get()) {
                    List<Notification> notifications = notificationPoller.poll(connection, pollTimeoutMillis);
                    if (notifications == null || notifications.isEmpty()) {
                        continue;
                    }
                    for (Notification notification : notifications) {
                        if (notification != null && settings.channel().equals(notification.channel())) {
                            dispatchRawJson(notification.payload());
                        }
                    }
                }
            } catch (SQLException | RuntimeException ex) {
                listening.set(false);
                if (!running.get() || closed.get()) {
                    break;
                }
                reconnectAttempts.incrementAndGet();
                log.warn("PostgreSQL LISTEN 连接中断，将于 {}ms 后退避重连: channel={}, reason={}",
                        backoffMillis, settings.channel(), ex.getMessage());
                sleepBackoff(backoffMillis);
                backoffMillis = Math.min(
                        settings.reconnectMaxDelayMillis(),
                        Math.max(backoffMillis * 2L, backoffMillis));
            } finally {
                listening.set(false);
                if (connection != null) {
                    activeListenConnection.compareAndSet(connection, null);
                    closeQuietly(connection);
                }
            }
        }
    }

    private void sleepBackoff(long delayMillis) {
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void validateChannelName(String channel) {
        Checks.isTrue(PG_IDENTIFIER_PATTERN.matcher(channel).matches(),
                () -> new IllegalArgumentException(
                        "PostgreSQL LISTEN/NOTIFY 频道名必须为合法标识符 [a-zA-Z_][a-zA-Z0-9_]{0,62}: " + channel));
    }

    private static String escapeSqlLiteral(String raw) {
        return raw.replace("'", "''");
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 关闭清理阶段忽略残留异常
        }
    }

    /**
     * 通过反射调用 PostgreSQL JDBC 驱动 {@code org.postgresql.PGConnection#getNotifications(int)}，
     * 避免编译期硬绑定 runtime 作用域驱动。
     */
    private enum PgJdbcNotificationPoller implements NotificationPoller {
        INSTANCE;

        private static final String PG_CONNECTION_CLASS = "org.postgresql.PGConnection";
        private static final String PG_NOTIFICATION_CLASS = "org.postgresql.PGNotification";

        @Override
        public List<Notification> poll(Connection connection, int timeoutMillis) throws SQLException {
            try {
                Class<?> pgConnClass = Class.forName(PG_CONNECTION_CLASS);
                Object pgConnection = connection.unwrap(pgConnClass);
                Method getNotifications = pgConnClass.getMethod("getNotifications", int.class);
                Object rawArray = getNotifications.invoke(pgConnection, timeoutMillis);
                if (rawArray == null) {
                    return List.of();
                }
                Object[] items = (Object[]) rawArray;
                if (items.length == 0) {
                    return List.of();
                }
                Class<?> notifClass = Class.forName(PG_NOTIFICATION_CLASS);
                Method getName = notifClass.getMethod("getName");
                Method getParameter = notifClass.getMethod("getParameter");
                List<Notification> result = new ArrayList<>(items.length);
                for (Object item : items) {
                    String channel = (String) getName.invoke(item);
                    String payload = (String) getParameter.invoke(item);
                    result.add(new Notification(channel, payload));
                }
                return result;
            } catch (SQLException ex) {
                throw ex;
            } catch (ReflectiveOperationException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof SQLException sqlEx) {
                    throw sqlEx;
                }
                throw new SQLException("当前 JDBC 连接不支持 PostgreSQL PGConnection.getNotifications(int)", ex);
            }
        }
    }
}
