package com.rover.gateway.core.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.lettuce.core.RedisURI;
import io.lettuce.core.resource.ClientResources;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * 验证 Lettuce {@link AsyncRedisClient} 配置解析（单机 / TLS / Sentinel / Cluster）、
 * {@link SharedRedisClientRegistry} 全局资源与引用计数生命周期、以及故障/关闭语义。
 */
class AsyncRedisClientTest {

    @Test
    void optionsBuildStandaloneTlsSentinelAndClusterUrisAndValidateInputs() {
        RedisClientOptions standalone = RedisClientOptions.builder()
                .host("10.0.0.10")
                .port(6380)
                .username("gw-user")
                .password("s3cr3t")
                .database(3)
                .tls(true)
                .commandTimeoutMillis(250)
                .connectTimeoutMillis(800)
                .build();
        assertFalse(standalone.isCluster());
        assertFalse(standalone.isSentinel());
        assertTrue(standalone.hasAuth());
        RedisURI standaloneUri = standalone.toRedisUri();
        assertEquals("10.0.0.10", standaloneUri.getHost());
        assertEquals(6380, standaloneUri.getPort());
        assertEquals(3, standaloneUri.getDatabase());
        assertTrue(standaloneUri.isSsl());
        assertEquals(250L, standaloneUri.getTimeout().toMillis());
        assertEquals("rediss://10.0.0.10:6380/3", standalone.displayTarget());

        RedisClientOptions byUri = RedisClientOptions.builder()
                .uri("rediss://redis.internal:6381/5")
                .commandTimeoutMillis(400)
                .build();
        RedisURI parsedUri = byUri.toRedisUri();
        assertEquals("redis.internal", parsedUri.getHost());
        assertEquals(6381, parsedUri.getPort());
        assertEquals(5, parsedUri.getDatabase());
        assertTrue(parsedUri.isSsl());
        assertEquals(400L, parsedUri.getTimeout().toMillis());

        RedisClientOptions sentinel = RedisClientOptions.builder()
                .host("10.0.0.20")
                .port(26379)
                .sentinelMasterId("mymaster")
                .password("sent-pass")
                .database(1)
                .build();
        assertTrue(sentinel.isSentinel());
        assertFalse(sentinel.isCluster());
        RedisURI sentinelUri = sentinel.toRedisUri();
        assertEquals("mymaster", sentinelUri.getSentinelMasterId());
        assertEquals(1, sentinelUri.getDatabase());

        RedisClientOptions cluster = RedisClientOptions.builder()
                .clusterNodes(List.of("10.0.0.31:7000", "rediss://10.0.0.32:7001"))
                .password("cluster-pass")
                .commandTimeoutMillis(300)
                .build();
        assertTrue(cluster.isCluster());
        List<RedisURI> clusterUris = cluster.toClusterUris();
        assertEquals(2, clusterUris.size());
        assertEquals("10.0.0.31", clusterUris.get(0).getHost());
        assertEquals(7000, clusterUris.get(0).getPort());
        assertEquals("10.0.0.32", clusterUris.get(1).getHost());
        assertEquals(7001, clusterUris.get(1).getPort());
        assertTrue(clusterUris.get(1).isSsl());

        // 非法参数快速失败
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().host("  ").build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().port(0).build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().port(70_000).build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().database(-1).build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().commandTimeoutMillis(0).build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().connectTimeoutMillis(0).build());
        assertThrows(IllegalArgumentException.class, () -> RedisClientOptions.builder().uri("http://bad-scheme").build());
        assertThrows(IllegalArgumentException.class,
                () -> RedisClientOptions.builder().clusterNodes(List.of("missing-port")).build());
    }

    @Test
    void sharedRegistryReusesSingleClientResourcesAndRefCountedClient() {
        SharedRedisClientRegistry registry = new SharedRedisClientRegistry();
        RedisClientOptions optsA = RedisClientOptions.builder()
                .host("127.0.0.1")
                .port(16379)
                .database(0)
                .connectTimeoutMillis(500)
                .commandTimeoutMillis(100)
                .build();
        RedisClientOptions optsB = RedisClientOptions.builder()
                .host("127.0.0.1")
                .port(16379)
                .database(2)
                .connectTimeoutMillis(500)
                .commandTimeoutMillis(100)
                .build();

        List<SharedRedisClientRegistry.Lease> leases = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            leases.add(registry.acquireClient(optsA));
        }

        AsyncRedisClient sharedClient = leases.get(0).client();
        ClientResources sharedResources = sharedClient.clientResources();
        assertEquals(SharedRedisClientRegistry.DEFAULT_SHARED_IO_THREADS, sharedResources.ioThreadPoolSize());
        assertEquals(SharedRedisClientRegistry.DEFAULT_SHARED_COMPUTATION_THREADS,
                sharedResources.computationThreadPoolSize());
        assertEquals(1, registry.activeClientCount());
        assertEquals(20, registry.refCount(optsA));

        for (SharedRedisClientRegistry.Lease lease : leases) {
            assertSame(sharedClient, lease.client(), "同连接参数必须共享同一个 AsyncRedisClient 实例");
            assertSame(sharedResources, lease.client().clientResources(), "必须共享同一份全局 ClientResources");
        }

        // 不同 db 产生独立 AsyncRedisClient，但仍共享同一份 ClientResources
        SharedRedisClientRegistry.Lease leaseB = registry.acquireClient(optsB);
        assertNotSame(sharedClient, leaseB.client());
        assertSame(sharedResources, leaseB.client().clientResources());
        assertEquals(2, registry.activeClientCount());

        // 关闭前 19 个租约不得关闭底层客户端；重复 close 必须幂等
        for (int i = 0; i < 19; i++) {
            leases.get(i).close();
            leases.get(i).close();
            assertFalse(sharedClient.isClosed(), "仍有活跃租约时不得关闭底层客户端");
            assertEquals(19 - i, registry.refCount(optsA));
        }

        // 关闭最后一个租约后自动回收底层客户端
        leases.get(19).close();
        assertTrue(sharedClient.isClosed(), "引用计数归零后必须自动关闭底层客户端");
        assertEquals(0, registry.refCount(optsA));
        assertEquals(1, registry.activeClientCount());

        // 归零后再次 acquire 应重建全新可用客户端，仍复用同一份 ClientResources
        try (SharedRedisClientRegistry.Lease recreated = registry.acquireClient(optsA)) {
            assertNotSame(sharedClient, recreated.client());
            assertFalse(recreated.client().isClosed());
            assertSame(sharedResources, recreated.client().clientResources());
            assertEquals(1, registry.refCount(optsA));
        }
        assertEquals(0, registry.refCount(optsA));

        leaseB.close();
        assertTrue(leaseB.client().isClosed());
        assertEquals(0, registry.activeClientCount());
    }

    @Test
    void closedClientAndUnreachableServerFailCleanlyWithRedisException() throws Exception {
        // 校验标准 SHA-1 计算与异常类型判断
        assertEquals("a94a8fe5ccb19ba61c4c0873d391e987982fbbd3", AsyncRedisClient.sha1Hex("test"));
        assertTrue(RedisException.serverError("NOSCRIPT No matching script").isNoScript());
        assertFalse(RedisException.serverError("ERR syntax error").isNoScript());
        assertTrue(RedisException.timeout("timed out").isTimeout());

        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }

        RedisClientOptions deadOpts = RedisClientOptions.builder()
                .host("127.0.0.1")
                .port(unusedPort)
                .connectTimeoutMillis(150)
                .commandTimeoutMillis(150)
                .build();

        try (AsyncRedisClient client = new AsyncRedisClient(deadOpts)) {
            CompletionException ex = assertThrows(CompletionException.class, () -> client.ping().join());
            assertInstanceOf(RedisException.class, ex.getCause());

            client.close();
            client.close();
            assertTrue(client.isClosed());

            CompletionException closedPing = assertThrows(CompletionException.class, () -> client.ping().join());
            assertInstanceOf(RedisException.class, closedPing.getCause());
            CompletionException closedGet = assertThrows(CompletionException.class, () -> client.getBytes("k").join());
            assertInstanceOf(RedisException.class, closedGet.getCause());
            CompletionException closedSub = assertThrows(CompletionException.class,
                    () -> client.subscribe("ch", msg -> { }).join());
            assertInstanceOf(RedisException.class, closedSub.getCause());
        }
    }
}
