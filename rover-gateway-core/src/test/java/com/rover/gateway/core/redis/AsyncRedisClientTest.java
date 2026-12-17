package com.rover.gateway.core.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 基于内嵌 Netty Mock Redis 验证异步客户端全能力：AUTH/SELECT、二进制 KV、NOSCRIPT 回退、Pub/Sub 重连与超时驱逐。 */
class AsyncRedisClientTest {

    @Test
    void supportsPingAuthSelectAndBinarySafeGetSetExDel() throws Exception {
        try (EmbeddedMockRedisServer server = new EmbeddedMockRedisServer()) {
            server.requireAuth("rover-user", "s3cr3t!");

            RedisClientOptions db0Options = RedisClientOptions.builder()
                    .host("127.0.0.1")
                    .port(server.port())
                    .username("rover-user")
                    .password("s3cr3t!")
                    .database(0)
                    .commandTimeoutMillis(500)
                    .build();
            RedisClientOptions db2Options = RedisClientOptions.builder()
                    .host("127.0.0.1")
                    .port(server.port())
                    .username("rover-user")
                    .password("s3cr3t!")
                    .database(2)
                    .commandTimeoutMillis(500)
                    .build();

            try (AsyncRedisClient db0 = new AsyncRedisClient(db0Options);
                 AsyncRedisClient db2 = new AsyncRedisClient(db2Options)) {

                assertEquals("PONG", db0.ping().get(3, TimeUnit.SECONDS));

                byte[] binary = new byte[] {0x00, 0x0A, 0x0D, (byte) 0xFF, 0x11, 0x22, 0x33};
                assertTrue(db0.setExBytes("cache:k1", 30, binary).get(3, TimeUnit.SECONDS));
                assertArrayEquals(binary, db0.getBytes("cache:k1").get(3, TimeUnit.SECONDS));

                // 验证 SELECT db 隔离性
                assertNull(db2.getBytes("cache:k1").get(3, TimeUnit.SECONDS));
                assertTrue(db2.setExBytes("cache:k1", 30, "db2-val".getBytes(StandardCharsets.UTF_8))
                        .get(3, TimeUnit.SECONDS));
                assertEquals("db2-val", new String(db2.getBytes("cache:k1").get(3, TimeUnit.SECONDS),
                        StandardCharsets.UTF_8));
                assertArrayEquals(binary, db0.getBytes("cache:k1").get(3, TimeUnit.SECONDS));

                // DEL 验证
                assertEquals(1L, db0.del("cache:k1").get(3, TimeUnit.SECONDS));
                assertEquals(0L, db0.del("cache:k1").get(3, TimeUnit.SECONDS));
                assertNull(db0.getBytes("cache:k1").get(3, TimeUnit.SECONDS));
            }

            // 错误密码应返回服务端认证错误
            RedisClientOptions badAuthOptions = RedisClientOptions.builder()
                    .host("127.0.0.1")
                    .port(server.port())
                    .username("rover-user")
                    .password("wrong-password")
                    .commandTimeoutMillis(500)
                    .build();
            try (AsyncRedisClient badClient = new AsyncRedisClient(badAuthOptions)) {
                CompletionException ex = assertThrows(CompletionException.class, () -> badClient.ping().join());
                RedisException redisEx = assertInstanceOf(RedisException.class, ex.getCause());
                assertTrue(redisEx.isServerError());
            }
        }
    }

    @Test
    void evalShaAutomaticallyFallsBackToEvalOnNoScriptAndRecoversAfterScriptFlush() throws Exception {
        try (EmbeddedMockRedisServer server = new EmbeddedMockRedisServer();
             AsyncRedisClient client = new AsyncRedisClient(RedisClientOptions.builder()
                     .host("127.0.0.1")
                     .port(server.port())
                     .commandTimeoutMillis(500)
                     .build())) {

            String script = "return {KEYS[1], ARGV[1]}";
            String sha = AsyncRedisClient.sha1Hex(script);

            // 1. 首次调用：EVALSHA -> NOSCRIPT -> 自动回退 EVAL 并缓存
            RespValue first = client.evalShaOrLoad(sha, script, List.of("k-1"), List.of("v-1"))
                    .get(3, TimeUnit.SECONDS);
            assertEquals("k-1", first.asList().get(0).asString());
            assertEquals("v-1", first.asList().get(1).asString());
            assertEquals(1, server.evalShaCalls());
            assertEquals(1, server.noScriptResponses());
            assertEquals(1, server.evalCalls());

            // 2. 二次调用：直接命中 EVALSHA，不再触发 EVAL
            RespValue second = client.evalShaOrLoad(sha, script, List.of("k-2"), List.of("v-2"))
                    .get(3, TimeUnit.SECONDS);
            assertEquals("k-2", second.asList().get(0).asString());
            assertEquals("v-2", second.asList().get(1).asString());
            assertEquals(2, server.evalShaCalls());
            assertEquals(1, server.noScriptResponses());
            assertEquals(1, server.evalCalls());

            // 3. 模拟 Redis SCRIPT FLUSH / 重启清缓存后，再次自动回退 EVAL 重载
            server.flushScripts();
            RespValue third = client.evalShaOrLoad(sha, script, List.of("k-3"), List.of("v-3"))
                    .get(3, TimeUnit.SECONDS);
            assertEquals("k-3", third.asList().get(0).asString());
            assertEquals(3, server.evalShaCalls());
            assertEquals(2, server.noScriptResponses());
            assertEquals(2, server.evalCalls());
        }
    }

    @Test
    void pubSubDeliversMessagesAndAutoResubscribesAfterReconnect() throws Exception {
        try (EmbeddedMockRedisServer server = new EmbeddedMockRedisServer();
             AsyncRedisClient client = new AsyncRedisClient(RedisClientOptions.builder()
                     .host("127.0.0.1")
                     .port(server.port())
                     .commandTimeoutMillis(500)
                     .reconnectInitialDelayMillis(30L)
                     .reconnectMaxDelayMillis(200L)
                     .build())) {

            List<String> received = new CopyOnWriteArrayList<>();
            CountDownLatch firstMsg = new CountDownLatch(1);
            CountDownLatch afterReconnectMsg = new CountDownLatch(1);

            RedisPubSubSubscriber subscriber = client.subscribe("rover:config:sync", payload -> {
                received.add(payload);
                if ("v1".equals(payload)) {
                    firstMsg.countDown();
                } else if ("v2-after-reconnect".equals(payload)) {
                    afterReconnectMsg.countDown();
                }
            }).get(3, TimeUnit.SECONDS);

            assertTrue(subscriber.isConnected());
            assertEquals(1L, client.publish("rover:config:sync", "v1").get(3, TimeUnit.SECONDS));
            assertTrue(firstMsg.await(3, TimeUnit.SECONDS));

            // 模拟 Redis 重启：先确认订阅器感知断连，再同端口重启验证自动重连并重新 SUBSCRIBE
            server.stopAccepting();
            long disconnectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < disconnectDeadline && subscriber.isConnected()) {
                Thread.sleep(15L);
            }
            assertFalse(subscriber.isConnected(), "Redis 停止后订阅器应感知断连");

            server.restart();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !subscriber.isConnected()) {
                Thread.sleep(25L);
            }
            assertTrue(subscriber.isConnected(), "Pub/Sub 订阅器应在 Redis 重启后自动重连并恢复订阅");

            assertEquals(1L, client.publish("rover:config:sync", "v2-after-reconnect").get(3, TimeUnit.SECONDS));
            assertTrue(afterReconnectMsg.await(3, TimeUnit.SECONDS));
            assertEquals(List.of("v1", "v2-after-reconnect"), received);

            subscriber.close();
            assertTrue(subscriber.isClosed());
        }
    }

    @Test
    void enforcesCommandTimeoutBoundedPoolAndRecovery() throws Exception {
        try (EmbeddedMockRedisServer server = new EmbeddedMockRedisServer();
             AsyncRedisClient client = new AsyncRedisClient(RedisClientOptions.builder()
                     .host("127.0.0.1")
                     .port(server.port())
                     .maxConnections(2)
                     .commandTimeoutMillis(60)
                     .connectTimeoutMillis(200)
                     .build())) {

            // 1. 并发超过连接池上限（20 并发共享 2 连接）应无阻塞全部成功
            List<CompletableFuture<String>> batch = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                batch.add(client.ping());
            }
            for (CompletableFuture<String> future : batch) {
                assertEquals("PONG", future.get(3, TimeUnit.SECONDS));
            }

            // 2. 注入服务端慢响应触发命令超时并驱逐慢连接
            server.setArtificialDelayMillis(300L);
            CompletionException timeoutErr = assertThrows(CompletionException.class, () -> client.ping().join());
            RedisException redisEx = assertInstanceOf(RedisException.class, timeoutErr.getCause());
            assertTrue(redisEx.isTimeout());

            // 3. 恢复正常延迟后立即重建连接成功
            server.setArtificialDelayMillis(0L);
            assertEquals("PONG", client.ping().get(3, TimeUnit.SECONDS));

            // 3.5 服务端主动断开空闲连接后，复用连接遇陈旧断开应自动无感重试一次新连接
            server.dropAllClientConnections();
            assertEquals("PONG", client.ping().get(3, TimeUnit.SECONDS));

            // 4. 关闭后幂等且拒绝后续命令
            client.close();
            client.close();
            assertTrue(client.isClosed());
            assertFalse(client.ping().handle((v, e) -> e == null).join());
        }
    }

    @Test
    void supportsPasswordOnlyAuthAndTtlExpiry() throws Exception {
        try (EmbeddedMockRedisServer server = new EmbeddedMockRedisServer()) {
            server.requireAuth(null, "legacy-pass");
            try (AsyncRedisClient client = new AsyncRedisClient(RedisClientOptions.builder()
                    .host("127.0.0.1")
                    .port(server.port())
                    .password("legacy-pass")
                    .commandTimeoutMillis(300)
                    .build())) {
                assertEquals("PONG", client.ping().get(3, TimeUnit.SECONDS));
                assertTrue(client.setExBytes("short:ttl", 1, "temp".getBytes(StandardCharsets.UTF_8))
                        .get(3, TimeUnit.SECONDS));
                assertArrayEquals("temp".getBytes(StandardCharsets.UTF_8),
                        client.getBytes("short:ttl").get(3, TimeUnit.SECONDS));
                Thread.sleep(1_100L);
                assertNull(client.getBytes("short:ttl").get(3, TimeUnit.SECONDS));
            }
        }
    }
}
