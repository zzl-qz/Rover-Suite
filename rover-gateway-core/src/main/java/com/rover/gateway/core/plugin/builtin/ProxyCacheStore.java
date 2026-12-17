package com.rover.gateway.core.plugin.builtin;

import com.rover.common.util.Checks;
import com.rover.gateway.core.redis.AsyncRedisClient;
import com.rover.gateway.core.redis.SharedRedisClientRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * {@code proxy-cache} 插件存储抽象与双后端实现：
 * <ul>
 *   <li>{@link MemoryStore}：有界 LRU + TTL 进程内高速缓存，热路径完全同步零异步跳转；</li>
 *   <li>{@link RedisStore}：复用 {@link AsyncRedisClient} 二进制读写 {@code (status, contentType, headers, body)}，
 *       Redis 异常时由调用方优雅旁路 {@code BYPASS}。</li>
 * </ul>
 */
@Slf4j
public final class ProxyCacheStore {

    private static final int CODEC_MAGIC = 0x52564301; // "RVC" + v1
    private static final int MAX_DECODED_HEADERS = 256;
    private static final int MAX_DECODED_STRING_BYTES = 16_384;
    private static final int MAX_DECODED_BODY_BYTES = 16 * 1024 * 1024;
    private static final long WARN_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private ProxyCacheStore() {
    }

    /** 缓存存储接口（内存同步快速路径 + Redis 异步非阻塞路径）。 */
    public interface Store extends AutoCloseable {

        /** 是否为异步存储（内存存储返回 {@code false} 以走零开销同步热路径）。 */
        default boolean isAsync() {
            return true;
        }

        /** 同步读取（仅 {@link #isAsync()} 为 {@code false} 时使用）。 */
        default CachedResponse getSync(String key) {
            return getAsync(key).join();
        }

        /** 异步读取缓存条目，未命中返回 {@code null}。 */
        CompletableFuture<CachedResponse> getAsync(String key);

        /** 异步写入缓存条目，TTL 为秒级正整数。 */
        CompletableFuture<Void> putAsync(String key, CachedResponse response, int ttlSeconds);

        @Override
        default void close() {
        }
    }

    /** 不可变缓存响应快照（二进制安全编解码，供内存与 Redis 共享）。 */
    public record CachedResponse(
            int status,
            String contentType,
            Map<String, String> headers,
            byte[] body) {

        public CachedResponse {
            headers = headers == null || headers.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            body = body == null ? new byte[0] : body.clone();
        }

        /** 返回只读防御拷贝或原始字节视图（内部读取使用）。 */
        byte[] bodyBytes() {
            return body;
        }

        /** 编码为紧凑二进制字节流，适配 Redis {@code SETEX} 存储。 */
        public byte[] encode() {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + body.length);
            try (DataOutputStream out = new DataOutputStream(baos)) {
                out.writeInt(CODEC_MAGIC);
                out.writeInt(status);
                writeNullableUtf8(out, contentType);
                out.writeInt(headers.size());
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    writeNullableUtf8(out, entry.getKey());
                    writeNullableUtf8(out, entry.getValue());
                }
                out.writeInt(body.length);
                out.write(body);
            } catch (IOException ex) {
                throw new IllegalStateException("编码代理缓存响应失败", ex);
            }
            return baos.toByteArray();
        }

        /** 从二进制字节流解码缓存响应；数据损坏或版本不匹配时返回 {@code null}。 */
        public static CachedResponse decode(byte[] raw) {
            if (raw == null || raw.length < 16) {
                return null;
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
                if (in.readInt() != CODEC_MAGIC) {
                    return null;
                }
                int status = in.readInt();
                if (status < 100 || status > 599) {
                    return null;
                }
                String contentType = readNullableUtf8(in);
                int headerCount = in.readInt();
                if (headerCount < 0 || headerCount > MAX_DECODED_HEADERS) {
                    return null;
                }
                Map<String, String> headers = headerCount == 0
                        ? Map.of()
                        : new LinkedHashMap<>(headerCount);
                for (int i = 0; i < headerCount; i++) {
                    String name = readNullableUtf8(in);
                    String value = readNullableUtf8(in);
                    if (name == null || value == null) {
                        return null;
                    }
                    headers.put(name, value);
                }
                int bodyLen = in.readInt();
                if (bodyLen < 0 || bodyLen > MAX_DECODED_BODY_BYTES || bodyLen > in.available()) {
                    return null;
                }
                byte[] body = new byte[bodyLen];
                in.readFully(body);
                return new CachedResponse(status, contentType, headers, body);
            } catch (IOException ex) {
                return null;
            }
        }

        private static void writeNullableUtf8(DataOutputStream out, String text) throws IOException {
            if (text == null) {
                out.writeInt(-1);
                return;
            }
            byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
            out.writeInt(encoded.length);
            out.write(encoded);
        }

        private static String readNullableUtf8(DataInputStream in) throws IOException {
            int len = in.readInt();
            if (len < 0) {
                return null;
            }
            if (len > MAX_DECODED_STRING_BYTES || len > in.available()) {
                throw new IOException("缓存字符串字段长度非法: " + len);
            }
            byte[] buf = new byte[len];
            in.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    /** 有界 LRU + TTL 内存存储（线程安全、零后台线程、支持注入时钟以便单测确定性验证）。 */
    public static final class MemoryStore implements Store {

        private final int maxEntries;
        private final LongSupplier nanoClock;
        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<String, Entry> lru;

        public MemoryStore(int maxEntries) {
            this(maxEntries, System::nanoTime);
        }

        public MemoryStore(int maxEntries, LongSupplier nanoClock) {
            this.maxEntries = Checks.isPositive(
                    maxEntries, () -> new IllegalArgumentException("maxEntries 必须大于 0"));
            this.nanoClock = Checks.isNotNull(
                    nanoClock, () -> new IllegalArgumentException("nanoClock 不能为空"));
            int initialCap = Math.min(maxEntries, 64);
            this.lru = new LinkedHashMap<>(initialCap, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                    return size() > MemoryStore.this.maxEntries;
                }
            };
        }

        @Override
        public boolean isAsync() {
            return false;
        }

        @Override
        public CachedResponse getSync(String key) {
            long now = nanoClock.getAsLong();
            lock.lock();
            try {
                Entry entry = lru.get(key);
                if (entry == null) {
                    return null;
                }
                if (entry.expiresAtNanos - now <= 0L) {
                    lru.remove(key);
                    return null;
                }
                return entry.response;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public CompletableFuture<CachedResponse> getAsync(String key) {
            return CompletableFuture.completedFuture(getSync(key));
        }

        @Override
        public CompletableFuture<Void> putAsync(String key, CachedResponse response, int ttlSeconds) {
            putSync(key, response, ttlSeconds);
            return CompletableFuture.completedFuture(null);
        }

        public void putSync(String key, CachedResponse response, int ttlSeconds) {
            if (key == null || response == null || ttlSeconds <= 0) {
                return;
            }
            long expiresAt = nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(ttlSeconds);
            lock.lock();
            try {
                lru.put(key, new Entry(response, expiresAt));
            } finally {
                lock.unlock();
            }
        }

        /** 返回当前缓存条目数（供单测验证有界淘汰）。 */
        public int size() {
            lock.lock();
            try {
                return lru.size();
            } finally {
                lock.unlock();
            }
        }

        private record Entry(CachedResponse response, long expiresAtNanos) {
        }
    }

    /** 基于 {@link AsyncRedisClient} 的异步分布式缓存存储；故障时节流告警并向上游透传错误以触发 BYPASS。 */
    public static final class RedisStore implements Store {

        private final AsyncRedisClient redisClient;
        private final SharedRedisClientRegistry.Lease redisLease;
        private final boolean ownsClient;
        private final String keyPrefix;
        private final AtomicLong lastWarnNanos = new AtomicLong();

        /** 通过共享客户端租约构造：关闭时仅归还租约（引用计数归零时自动关闭底层客户端）。 */
        public RedisStore(SharedRedisClientRegistry.Lease redisLease, String keyPrefix) {
            this.redisLease = Checks.isNotNull(
                    redisLease, () -> new IllegalArgumentException("redisLease 不能为空"));
            this.redisClient = redisLease.client();
            this.ownsClient = false;
            this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        }

        public RedisStore(AsyncRedisClient redisClient, boolean ownsClient, String keyPrefix) {
            this.redisClient = Checks.isNotNull(
                    redisClient, () -> new IllegalArgumentException("redisClient 不能为空"));
            this.redisLease = null;
            this.ownsClient = ownsClient;
            this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        }

        AsyncRedisClient redisClient() {
            return redisClient;
        }

        @Override
        public CompletableFuture<CachedResponse> getAsync(String key) {
            return redisClient.getBytes(keyPrefix + key)
                    .thenApply(bytes -> bytes == null ? null : CachedResponse.decode(bytes));
        }

        @Override
        public CompletableFuture<Void> putAsync(String key, CachedResponse response, int ttlSeconds) {
            if (key == null || response == null || ttlSeconds <= 0) {
                return CompletableFuture.completedFuture(null);
            }
            byte[] encoded = response.encode();
            return redisClient.setExBytes(keyPrefix + key, ttlSeconds, encoded)
                    .handle((ignored, err) -> {
                        if (err != null) {
                            logRedisFailure("写入", err);
                        }
                        return null;
                    });
        }

        void logRedisFailure(String op, Throwable err) {
            long now = System.nanoTime();
            long prev = lastWarnNanos.get();
            if ((prev == 0L || now - prev >= WARN_LOG_INTERVAL_NANOS)
                    && lastWarnNanos.compareAndSet(prev, now)) {
                log.warn(
                        "proxy-cache Redis {}失败，已优雅旁路 ({}): {}",
                        op,
                        redisClient.options().displayTarget(),
                        err == null ? "unknown" : err.getMessage());
            } else {
                log.debug("proxy-cache Redis {}失败: {}", op, err == null ? "unknown" : err.getMessage());
            }
        }

        @Override
        public void close() {
            if (redisLease != null) {
                redisLease.close();
            } else if (ownsClient) {
                redisClient.close();
            }
        }
    }
}
