package com.rover.gateway.core.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.RedisClientOptions;
import com.rover.gateway.core.route.RouteConfig;
import com.rover.gateway.core.route.RouteInstanceIsolationStore;
import com.rover.gateway.core.route.RouteOverlayStore;
import com.rover.gateway.core.route.RouteValidator;
import com.rover.gateway.core.runtime.RouteTableManager;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 多节点实时配置同步总线单元测试：
 * <ul>
 *   <li>事件编解码与自环判定；</li>
 *   <li>{@link RedisConfigSyncBus} 共享注册表客户端复用、引用计数释放与自环去重；</li>
 *   <li>{@link PollingConfigSyncBus} 版本变更探测、零重载开销与双 {@link RouteTableManager} 共享存储热同步；</li>
 *   <li>{@link PostgresConfigSyncBus} {@code LISTEN}/{@code NOTIFY}、自环去重与断线退避重连。</li>
 * </ul>
 */
class ConfigSyncBusTest {

    @TempDir
    Path tempDir;

    @Test
    void eventSerializesDeserializesAndDetectsSelfOrigin() {
        ConfigSyncEvent event = ConfigSyncEvent.create("gw-node-1", ConfigSyncEvent.TOPIC_ROUTES, 7L);
        String json = event.toJson();
        ConfigSyncEvent parsed = ConfigSyncEvent.fromJson(json);

        assertEquals(event, parsed);
        assertTrue(parsed.isFrom("gw-node-1"));
        assertFalse(parsed.isFrom("gw-node-2"));
        assertThrows(IllegalArgumentException.class, () -> ConfigSyncEvent.fromJson("{}"));
    }

    @Test
    void redisConfigSyncBusSharesClientViaRegistryDedupsSelfAndClosesCleanly() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        RedisClientOptions opts = RedisClientOptions.builder()
                .host("127.0.0.1")
                .port(unusedPort)
                .connectTimeoutMillis(150)
                .commandTimeoutMillis(150)
                .build();

        RedisConfigSyncBus busA = new RedisConfigSyncBus(
                opts, ConfigSyncSettings.redis("gw-redis-a", "rover:test:sync"));
        RedisConfigSyncBus busB = new RedisConfigSyncBus(
                opts, ConfigSyncSettings.redis("gw-redis-b", "rover:test:sync"));
        AsyncRedisClient sharedClient = busA.redisClient();
        assertSame(sharedClient, busB.redisClient(), "相同连接参数的两条 RedisConfigSyncBus 必须共享底层客户端");

        List<ConfigSyncEvent> receivedOnA = new CopyOnWriteArrayList<>();
        busA.subscribe(receivedOnA::add);

        // 本地自环消息必须自动去重，远端消息正常投递
        busA.dispatchRawJson(ConfigSyncEvent.create("gw-redis-a", ConfigSyncEvent.TOPIC_ROUTES, 1L).toJson());
        busA.dispatchRawJson(ConfigSyncEvent.create("gw-redis-b", ConfigSyncEvent.TOPIC_PLUGINS, 2L).toJson());
        assertEquals(1L, busA.ignoredSelfEventCount());
        assertEquals(1, receivedOnA.size());
        assertEquals("gw-redis-b", receivedOnA.get(0).originNodeId());
        assertEquals(2L, receivedOnA.get(0).revision());

        // 关闭 busA 时因 busB 仍持有租约，底层客户端保持打开；关闭 busB 后归零释放
        busA.close();
        assertFalse(sharedClient.isClosed(), "busB 仍存活时不得关闭共享 AsyncRedisClient");
        busB.close();
        assertTrue(sharedClient.isClosed(), "全部 RedisConfigSyncBus 关闭后必须释放共享 AsyncRedisClient");
    }

    @Test
    void pollingConfigSyncBusDetectsRevisionChangeWithZeroOverheadWhenUnchanged() throws Exception {
        Path overlayPath = tempDir.resolve("polling-routes.overlay.json");
        RouteOverlayStore storeA = new RouteOverlayStore(overlayPath);
        RouteOverlayStore storeB = new RouteOverlayStore(overlayPath);
        RouteInstanceIsolationStore isoA = new RouteInstanceIsolationStore(overlayPath);
        RouteInstanceIsolationStore isoB = new RouteInstanceIsolationStore(overlayPath);
        RouteValidator validator = new RouteValidator(DiscoveryType.STATIC);

        RouteConfig initial = staticRoute("orders", "/api/orders", "http://127.0.0.1:18081");
        RouteTableManager nodeA = new RouteTableManager(
                List.of(initial), storeA, isoA, validator, (matcher, routes) -> () -> { });
        RouteTableManager nodeB = new RouteTableManager(
                List.of(initial), storeB, isoB, validator, (matcher, routes) -> () -> { });

        AtomicLong fakeRevision = new AtomicLong(0L);
        List<ConfigSyncEvent> received = new CopyOnWriteArrayList<>();

        try (PollingConfigSyncBus unitBus = new PollingConfigSyncBus(
                fakeRevision::get, ConfigSyncSettings.polling("gw-poll-unit", 500L))) {
            unitBus.subscribe(received::add);
            // 版本未变时连续轮询不得触发事件
            assertFalse(unitBus.pollOnce());
            assertFalse(unitBus.pollOnce());
            assertTrue(received.isEmpty());

            // 本地发布版本 1 后，本节点轮询同版本不得自环触发
            fakeRevision.set(1L);
            unitBus.publish(ConfigSyncEvent.create("gw-poll-unit", ConfigSyncEvent.TOPIC_ROUTES, 1L));
            assertFalse(unitBus.pollOnce());
            assertTrue(received.isEmpty());

            // 远端推进到版本 2，探测成功触发一次事件，后续同版本零开销
            fakeRevision.set(2L);
            assertTrue(unitBus.pollOnce());
            assertEquals(1, received.size());
            assertEquals(2L, received.get(0).revision());
            assertFalse(unitBus.pollOnce());
            assertEquals(1, received.size());
        }

        // 集成验证：节点 B 挂载 PollingConfigSyncBus 定时轮询共享 RouteOverlayStore，自动感知节点 A 落盘变更
        try (PollingConfigSyncBus pollBusB = new PollingConfigSyncBus(
                () -> {
                    RouteOverlayStore.AppliedState state = storeB.loadOrNull();
                    return state == null ? -1L : state.revision();
                },
                ConfigSyncSettings.polling("gw-poll-b", 40L))) {
            nodeB.attachConfigSyncBus(pollBusB);
            pollBusB.start();

            nodeA.addOrReplaceRoute(0, "op-poll-1", staticRoute("users", "/api/users", "http://127.0.0.1:18083"));
            assertTrue(awaitCondition(() -> nodeB.getRevision() == 1, 3_000L),
                    "轮询兜底总线应在数个周期内自动同步共享存储中的新路由");
            assertNotNull(nodeB.getRouteMatcher().match("/api/users/profile"));
            assertEquals(1, nodeB.getRemoteReloadCount());

            nodeB.detachConfigSyncBus();
        }
    }

    @Test
    void postgresConfigSyncBusExecutesListenNotifyDedupsSelfAndReconnectsOnFailure() throws Exception {
        // 非法频道名（防止 SQL 注入）应被拒绝
        assertThrows(IllegalArgumentException.class, () -> new PostgresConfigSyncBus(
                () -> mockConnection(new CopyOnWriteArrayList<>()),
                () -> mockConnection(new CopyOnWriteArrayList<>()),
                (conn, timeout) -> List.of(),
                ConfigSyncSettings.postgres("pg-invalid", "bad; DROP TABLE x", 50L)));

        List<String> executedSqls = new CopyOnWriteArrayList<>();
        BlockingQueue<PostgresConfigSyncBus.Notification> queue = new LinkedBlockingQueue<>();
        AtomicInteger pollCalls = new AtomicInteger();
        AtomicInteger openCalls = new AtomicInteger();
        CountDownLatch remoteReceived = new CountDownLatch(1);
        List<ConfigSyncEvent> received = new CopyOnWriteArrayList<>();

        PostgresConfigSyncBus.ConnectionSupplier listenSupplier = () -> {
            openCalls.incrementAndGet();
            return mockConnection(executedSqls);
        };
        PostgresConfigSyncBus.ConnectionSupplier publishSupplier = () -> mockConnection(executedSqls);
        PostgresConfigSyncBus.NotificationPoller poller = (conn, timeout) -> {
            int call = pollCalls.incrementAndGet();
            if (call == 2) {
                throw new SQLException("simulated PG connection reset");
            }
            try {
                PostgresConfigSyncBus.Notification item = queue.poll(50L, TimeUnit.MILLISECONDS);
                return item == null ? List.of() : List.of(item);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return List.of();
            }
        };

        ConfigSyncSettings settings = new ConfigSyncSettings(
                ConfigSyncSettings.Mode.POSTGRES,
                "pg-node-a",
                "rover_config_sync",
                50L,
                25L,
                100L);

        try (PostgresConfigSyncBus bus = new PostgresConfigSyncBus(listenSupplier, publishSupplier, poller, settings)) {
            bus.subscribe(event -> {
                received.add(event);
                remoteReceived.countDown();
            });
            bus.start();

            assertTrue(awaitCondition(bus::isListening, 3_000L), "应成功建立连接并执行 LISTEN");

            // 发送本节点 NOTIFY，校验生成的 SQL 与单引号转义，并回灌队列验证自环去重
            ConfigSyncEvent selfEvent = ConfigSyncEvent.create("pg-node-a", ConfigSyncEvent.TOPIC_ROUTES, 3L);
            bus.publish(selfEvent);
            assertTrue(executedSqls.stream().anyMatch(sql -> sql.equals("LISTEN rover_config_sync")));
            assertTrue(executedSqls.stream().anyMatch(sql -> sql.startsWith("NOTIFY rover_config_sync, '")));
            queue.add(new PostgresConfigSyncBus.Notification("rover_config_sync", selfEvent.toJson()));

            // 等待故障注入触发退避重连并再次 LISTEN
            assertTrue(awaitCondition(() -> bus.reconnectAttempts() >= 1 && openCalls.get() >= 2, 3_000L),
                    "连接断开后应自动退避重连并重新 LISTEN");

            // 推入远端节点事件，重连后必须正常接收
            ConfigSyncEvent remoteEvent = ConfigSyncEvent.create("pg-node-b", ConfigSyncEvent.TOPIC_PLUGINS, 4L);
            queue.add(new PostgresConfigSyncBus.Notification("rover_config_sync", remoteEvent.toJson()));

            assertTrue(remoteReceived.await(3L, TimeUnit.SECONDS), "重连后应收到远端节点 NOTIFY 事件");
            assertEquals(1, received.size());
            assertEquals("pg-node-b", received.get(0).originNodeId());
            assertEquals(4L, received.get(0).revision());
            assertTrue(bus.ignoredSelfEventCount() >= 1, "应自动忽略本节点发出的 NOTIFY");
        }
    }

    private static RouteConfig staticRoute(String id, String prefix, String targetUrl) {
        RouteConfig route = new RouteConfig();
        route.setId(id);
        route.setBusinessPrefix(prefix);
        route.setTargetUrl(targetUrl);
        return route;
    }

    private static Connection mockConnection(List<String> executedSqls) {
        Statement statement = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName()) && args != null && args.length == 1) {
                        executedSqls.add(String.valueOf(args[0]));
                        return false;
                    }
                    if ("close".equals(method.getName())) {
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                });
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "createStatement" -> statement;
                    case "getAutoCommit" -> true;
                    case "setAutoCommit", "close" -> null;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> returnType) {
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        return null;
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(15L);
        }
        return condition.getAsBoolean();
    }
}
