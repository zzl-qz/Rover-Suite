package com.rover.gateway.core.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.common.model.ServiceInstance;
import com.rover.gateway.core.discovery.DiscoveryType;
import com.rover.gateway.core.filter.ChosenUpstream;
import com.rover.gateway.core.filter.GatewayRequestContext;
import com.rover.gateway.core.filter.UpstreamSelector;
import com.rover.gateway.core.loadbalance.RoundRobinLoadBalancer;
import com.rover.gateway.core.loadbalance.StaticUpstreamCluster;
import com.rover.gateway.core.route.RouteConfig;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** 验证 ActiveHealthChecker 真实 TCP/HTTP 探活、故障摘除与恢复，以及 UpstreamSelector 热路径联动。 */
class ActiveHealthCheckerTest {

    @Test
    void tcpProbeDetectsDownServerAndRecoversWhenServerComesBack() throws Exception {
        ServerSocket tcpServer = bindLoopbackSocket(0);
        int port = tcpServer.getLocalPort();
        String hostPort = "127.0.0.1:" + port;
        ServiceInstance instance = instance("127.0.0.1", port);

        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .type(HealthCheckSettings.Type.TCP)
                .intervalMillis(100L)
                .timeoutMillis(200)
                .unhealthyThreshold(3)
                .healthyThreshold(2)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings);

        try (ActiveHealthChecker checker = new ActiveHealthChecker(settings, tracker, () -> List.of(instance))) {
            checker.start();
            assertTrue(checker.isRunning());
            awaitCondition(() -> tracker.snapshot().containsKey(hostPort), 3_000L);
            assertTrue(tracker.isHealthy(hostPort), "TCP 服务端存活时应保持 HEALTHY");

            // 停止服务端 -> 连续失败达到阈值后自动标记 UNHEALTHY
            tcpServer.close();
            awaitCondition(() -> !tracker.isHealthy(hostPort), 3_000L);
            assertEquals(InstanceHealthState.Status.UNHEALTHY, tracker.snapshot().get(hostPort).status());

            // 同端口重启 -> 连续成功达到阈值后自动恢复 HEALTHY
            tcpServer = bindLoopbackSocket(port);
            awaitCondition(() -> tracker.isHealthy(hostPort), 3_000L);
            assertEquals(InstanceHealthState.Status.HEALTHY, tracker.snapshot().get(hostPort).status());
        } finally {
            closeQuietly(tcpServer);
        }
    }

    @Test
    void httpProbeTracksStatusTransitionsAndTimeoutFailures() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(200);
        AtomicInteger delayMillis = new AtomicInteger(0);
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/healthz-upstream", exchange -> {
            int delay = delayMillis.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = "ok".getBytes();
            exchange.sendResponseHeaders(statusCode.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        httpServer.start();

        int port = httpServer.getAddress().getPort();
        String hostPort = "127.0.0.1:" + port;
        ServiceInstance instance = instance("127.0.0.1", port);

        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .type(HealthCheckSettings.Type.HTTP)
                .httpPath("/healthz-upstream")
                .intervalMillis(100L)
                .timeoutMillis(150)
                .unhealthyThreshold(3)
                .healthyThreshold(2)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings);

        try (ActiveHealthChecker checker = new ActiveHealthChecker(settings, tracker, () -> List.of(instance))) {
            checker.start();
            awaitCondition(() -> tracker.snapshot().containsKey(hostPort), 3_000L);
            assertTrue(tracker.isHealthy(hostPort), "HTTP 200 时应为 HEALTHY");

            // 切为 503 -> 达到阈值标记 UNHEALTHY
            statusCode.set(503);
            awaitCondition(() -> !tracker.isHealthy(hostPort), 3_000L);

            // 恢复 200 -> 达到阈值恢复 HEALTHY
            statusCode.set(200);
            awaitCondition(() -> tracker.isHealthy(hostPort), 3_000L);

            // 模拟慢响应超时（超过 timeoutMillis=150ms）-> 标记 UNHEALTHY
            delayMillis.set(400);
            awaitCondition(() -> !tracker.isHealthy(hostPort), 4_000L);
        } finally {
            delayMillis.set(0);
            httpServer.stop(0);
        }
    }

    @Test
    void upstreamSelectorAvoidsUnhealthyInstanceAndRestoresOnRecovery() throws Exception {
        ServerSocket server1 = bindLoopbackSocket(0);
        ServerSocket server2 = bindLoopbackSocket(0);
        int port1 = server1.getLocalPort();
        int port2 = server2.getLocalPort();
        String hp1 = "127.0.0.1:" + port1;
        String hp2 = "127.0.0.1:" + port2;

        RouteConfig route = new RouteConfig();
        route.setId("health-route");
        route.setBusinessPrefix("/api/health-test");
        route.setTargetUrls(List.of("http://" + hp1, "http://" + hp2));
        StaticUpstreamCluster.rebuild(List.of(route));

        HealthCheckSettings settings = HealthCheckSettings.builder()
                .enabled(true)
                .type(HealthCheckSettings.Type.TCP)
                .intervalMillis(100L)
                .timeoutMillis(200)
                .unhealthyThreshold(2)
                .healthyThreshold(2)
                .build();
        InstanceHealthTracker tracker = new InstanceHealthTracker(settings);
        UpstreamSelector selector = new UpstreamSelector(
                DiscoveryType.STATIC, null, new RoundRobinLoadBalancer(), null, null, tracker);

        ChannelContextHolder holder = ChannelContextHolder.open();
        try (ActiveHealthChecker checker = new ActiveHealthChecker(
                settings, tracker, () -> StaticUpstreamCluster.instancesOf(route))) {
            checker.start();
            GatewayRequestContext ctx = requestContext(holder);

            // 1. 两台都健康：轮询应命中两台
            Set<String> initialSeen = new HashSet<>();
            for (int i = 0; i < 4; i++) {
                ChosenUpstream chosen = selector.select(route, null, ctx, Set.of());
                assertNotNull(chosen);
                initialSeen.add(UpstreamSelector.hostPortOf(chosen.instance()));
            }
            assertEquals(Set.of(hp1, hp2), initialSeen);

            // 2. 下线 server1 -> 探活摘除后 UpstreamSelector 全部避开 server1，且 hasSibling 为 false
            server1.close();
            awaitCondition(() -> !tracker.isHealthy(hp1), 3_000L);
            for (int i = 0; i < 8; i++) {
                ChosenUpstream chosen = selector.select(route, null, ctx, Set.of());
                assertNotNull(chosen);
                assertEquals(hp2, UpstreamSelector.hostPortOf(chosen.instance()),
                        "不健康实例应被 UpstreamSelector 自动避开");
                assertFalse(selector.hasSibling(route, null, chosen.instance()),
                        "唯一兄弟节点已不健康时 hasSibling 应返回 false");
            }

            // 3. server2 也下线 -> 全部实例不健康时优雅拒绝（返回 null -> 503）
            server2.close();
            awaitCondition(() -> !tracker.isHealthy(hp2), 3_000L);
            assertNull(selector.select(route, null, ctx, Set.of()),
                    "全部候选实例不健康时应拒绝选点");

            // 4. 重启 server1 -> 探活恢复后 UpstreamSelector 自动恢复转发给 server1
            server1 = bindLoopbackSocket(port1);
            awaitCondition(() -> tracker.isHealthy(hp1), 3_000L);
            ChosenUpstream recovered = selector.select(route, null, ctx, Set.of());
            assertNotNull(recovered);
            assertEquals(hp1, UpstreamSelector.hostPortOf(recovered.instance()),
                    "实例恢复健康后 UpstreamSelector 应立即恢复调度");
        } finally {
            holder.close();
            closeQuietly(server1);
            closeQuietly(server2);
        }
    }

    @Test
    void disabledCheckerCreatesZeroThreadsAndCloseLeavesZeroLeakedThreads() throws Exception {
        HealthCheckSettings disabled = HealthCheckSettings.defaults();
        InstanceHealthTracker disabledTracker = new InstanceHealthTracker(disabled);
        try (ActiveHealthChecker checker = new ActiveHealthChecker(disabled, disabledTracker, List::of)) {
            checker.start();
            assertFalse(checker.isRunning(), "disabled 配置下不应启动调度器");
            assertEquals(0, countHealthThreads(), "disabled 配置下不得创建任何健康检查线程");
        }

        HealthCheckSettings enabled = HealthCheckSettings.builder()
                .enabled(true)
                .intervalMillis(100L)
                .timeoutMillis(100)
                .build();
        InstanceHealthTracker enabledTracker = new InstanceHealthTracker(enabled);
        ActiveHealthChecker checker = new ActiveHealthChecker(enabled, enabledTracker, List::of);
        checker.start();
        assertTrue(checker.isRunning());
        checker.close();
        assertFalse(checker.isRunning());
        awaitCondition(() -> countHealthThreads() == 0, 3_000L);
        assertEquals(0, countHealthThreads(), "close() 后不得遗留任何 rover-health-* 后台线程");
    }

    private static long countHealthThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .filter(t -> t.getName().startsWith("rover-health-"))
                .count();
    }

    private static ServerSocket bindLoopbackSocket(int port) throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress("127.0.0.1", port));
        return socket;
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private static ServiceInstance instance(String host, int port) {
        ServiceInstance inst = new ServiceInstance();
        inst.setServiceName("probe-svc");
        inst.setHost(host);
        inst.setPort(port);
        return inst;
    }

    private static GatewayRequestContext requestContext(ChannelContextHolder holder) {
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/health-test/ping");
        return new GatewayRequestContext(holder.ctx, req, "/api/health-test/ping");
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25L);
        }
        assertTrue(condition.getAsBoolean(), "等待条件在 " + timeoutMillis + "ms 内未满足");
    }

    private static final class ChannelContextHolder {
        final EmbeddedChannel channel;
        final ChannelHandlerContext ctx;

        private ChannelContextHolder(EmbeddedChannel channel, ChannelHandlerContext ctx) {
            this.channel = channel;
            this.ctx = ctx;
        }

        static ChannelContextHolder open() {
            AtomicReference<ChannelHandlerContext> ref = new AtomicReference<>();
            EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    ref.set(ctx);
                }
            });
            return new ChannelContextHolder(ch, ref.get());
        }

        void close() {
            channel.finishAndReleaseAll();
        }
    }
}
