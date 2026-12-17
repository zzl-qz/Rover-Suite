package com.rover.gateway.core.redis;

import com.rover.common.util.Checks;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 全局共享 Lettuce {@link ClientResources} 与按连接参数引用计数复用的 {@link AsyncRedisClient} 注册表。
 *
 * <p>核心防泄漏保证：
 * <ul>
 *   <li>进程内仅按需创建 1 份轻量共享 {@link DefaultClientResources}
 *       （{@code ioThreadPoolSize=2}, {@code computationThreadPoolSize=2}，全部 daemon 线程），
 *       彻底杜绝 N 条路由各自起线程组引发的线程爆炸；</li>
 *   <li>同连接参数的路由插件与配置同步总线共享同一个多路复用 {@link AsyncRedisClient}；</li>
 *   <li>通过 {@link Lease} 原子引用计数管理生命周期：引用归零时自动关闭底层客户端并从注册表移除，
 *       再次请求时透明重建。</li>
 * </ul>
 */
public final class SharedRedisClientRegistry {

    public static final int DEFAULT_SHARED_IO_THREADS = 2;
    public static final int DEFAULT_SHARED_COMPUTATION_THREADS = 2;

    private static final SharedRedisClientRegistry DEFAULT_INSTANCE = new SharedRedisClientRegistry();

    private final Object resourcesLock = new Object();
    private volatile ClientResources sharedResources;
    private final ConcurrentHashMap<PoolKey, SharedEntry> entries = new ConcurrentHashMap<>();

    SharedRedisClientRegistry() {
    }

    /** 返回全局默认注册表单例。 */
    public static SharedRedisClientRegistry defaultRegistry() {
        return DEFAULT_INSTANCE;
    }

    /** 从全局注册表获取指定连接参数的共享客户端租约（引用计数 +1）。 */
    public static Lease acquire(RedisClientOptions options) {
        return DEFAULT_INSTANCE.acquireClient(options);
    }

    /** 返回全局共享 {@link ClientResources}（按需懒初始化，固定 2 IO + 2 Computation daemon 线程）。 */
    public static ClientResources sharedClientResources() {
        return DEFAULT_INSTANCE.getOrCreateClientResources();
    }

    /** 从本注册表获取指定连接参数的共享客户端租约（引用计数 +1）。 */
    public Lease acquireClient(RedisClientOptions options) {
        Checks.isNotNull(options, () -> new IllegalArgumentException("RedisClientOptions 不能为空"));
        PoolKey key = PoolKey.from(options);
        ClientResources resources = getOrCreateClientResources();
        AtomicReference<SharedEntry> holder = new AtomicReference<>();
        entries.compute(key, (k, existing) -> {
            if (existing != null && !existing.closed && !existing.client.isClosed()) {
                existing.refCount++;
                holder.set(existing);
                return existing;
            }
            AsyncRedisClient client = new AsyncRedisClient(options, resources);
            SharedEntry created = new SharedEntry(k, client);
            created.refCount = 1;
            holder.set(created);
            return created;
        });
        return new Lease(this, holder.get());
    }

    /** 返回当前注册表中活跃共享客户端实例数量。 */
    public int activeClientCount() {
        return entries.size();
    }

    /** 返回指定连接参数当前的引用计数（未注册或已回收返回 0）。 */
    public int refCount(RedisClientOptions options) {
        if (options == null) {
            return 0;
        }
        SharedEntry entry = entries.get(PoolKey.from(options));
        return entry == null ? 0 : entry.refCount;
    }

    /** 返回当前注册表持有的共享 {@link ClientResources}（按需初始化）。 */
    public ClientResources getOrCreateClientResources() {
        ClientResources current = sharedResources;
        if (current != null) {
            return current;
        }
        synchronized (resourcesLock) {
            if (sharedResources == null) {
                sharedResources = DefaultClientResources.builder()
                        .ioThreadPoolSize(DEFAULT_SHARED_IO_THREADS)
                        .computationThreadPoolSize(DEFAULT_SHARED_COMPUTATION_THREADS)
                        .build();
            }
            return sharedResources;
        }
    }

    private void release(SharedEntry entry) {
        AtomicReference<AsyncRedisClient> toClose = new AtomicReference<>();
        entries.compute(entry.key, (k, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refCount--;
            if (existing.refCount <= 0) {
                existing.closed = true;
                toClose.set(existing.client);
                return null;
            }
            return existing;
        });
        AsyncRedisClient client = toClose.get();
        if (client != null) {
            client.close();
        }
    }

    /** 共享客户端引用计数租约：{@link #close()} 严格幂等，归零时自动关闭底层客户端。 */
    public static final class Lease implements AutoCloseable {

        private final SharedRedisClientRegistry registry;
        private final SharedEntry entry;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private Lease(SharedRedisClientRegistry registry, SharedEntry entry) {
            this.registry = registry;
            this.entry = entry;
        }

        public AsyncRedisClient client() {
            return entry.client;
        }

        public boolean isReleased() {
            return released.get();
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                registry.release(entry);
            }
        }
    }

    private static final class SharedEntry {
        private final PoolKey key;
        private final AsyncRedisClient client;
        private int refCount;
        private boolean closed;

        private SharedEntry(PoolKey key, AsyncRedisClient client) {
            this.key = key;
            this.client = client;
        }
    }

    /** 标识可共享同一 {@link AsyncRedisClient} 实例的规范连接键。 */
    record PoolKey(
            String uri,
            String host,
            int port,
            String username,
            String password,
            int database,
            boolean tls,
            String sentinelMasterId,
            List<String> clusterNodes,
            int connectTimeoutMs,
            int commandTimeoutMs,
            int maxPoolSize) {

        static PoolKey from(RedisClientOptions options) {
            return new PoolKey(
                    options.uri(),
                    options.host().toLowerCase(Locale.ROOT),
                    options.port(),
                    options.username(),
                    options.password(),
                    options.database(),
                    options.tls(),
                    options.sentinelMasterId(),
                    options.clusterNodes(),
                    options.connectTimeoutMillis(),
                    options.commandTimeoutMillis(),
                    options.maxConnections());
        }
    }
}
