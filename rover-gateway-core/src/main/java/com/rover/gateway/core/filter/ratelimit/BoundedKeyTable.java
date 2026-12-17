package com.rover.gateway.core.filter.ratelimit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 限流状态的键表：容量有上限，满时淘汰最久未访问的键。
 *
 * <p>限流器按请求路径这类高基数维度建键（`/orders/12345`、`/files/xxx`），
 * 键表只增不删会带来两个问题：内存无界增长；更重要的是表满之后新键一律被拒，
 * 限流器退化成「4096 条路径白名单」——老路径继续放行、所有新路径 429。
 *
 * <p>这里的容量上限只用于保护内存，绝不作为限流判据：淘汰掉一个空闲键，
 * 下次它再来时重新建状态即可，语义上等价于「这段时间没有它的流量」。
 */
final class BoundedKeyTable<V> {

    private static final int DEFAULT_EVICTION_SAMPLE = 64;
    /** 仅在距上次记录超过 1ms 时更新最近访问时间，消除高频热键的跨核写扩散。 */
    private static final long TOUCH_INTERVAL_NANOS = 1_000_000L;

    private final int maxKeys;
    private final int halfCapacity;
    private final Map<String, Entry<V>> entries = new ConcurrentHashMap<>();
    private final AtomicInteger approxSize = new AtomicInteger();
    private volatile boolean aboveHalf;

    BoundedKeyTable(int maxKeys) {
        this.maxKeys = Math.max(1, maxKeys);
        this.halfCapacity = Math.max(1, this.maxKeys >>> 1);
    }

    int size() {
        return entries.size();
    }

    boolean isAboveHalf() {
        return aboveHalf;
    }

    /** 取已有状态；不存在返回 null，不建键。 */
    V get(String key) {
        Entry<V> entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (aboveHalf) {
            entry.touch();
        }
        return entry.value;
    }

    /**
     * 取状态，缺失时用工厂建一个。
     *
     * <p>表未过半时跳过热路径 {@code nanoTime()} 与 {@code lastAccessNanos} 写操作；
     * 过半后按节流间隔更新，兼顾近似 LRU 淘汰与多核缓存友好性。
     */
    V computeIfAbsent(String key, Supplier<V> factory) {
        Entry<V> entry = resolveEntry(key, factory);
        if (aboveHalf) {
            entry.touch();
        }
        return entry.value;
    }

    /** 解析或创建条目而不触发时钟读取，供调用方在读取一次 {@code nanoTime()} 后复用时间戳更新访问时间。 */
    Entry<V> resolveEntry(String key, Supplier<V> factory) {
        Entry<V> existing = entries.get(key);
        if (existing != null) {
            return existing;
        }
        evictIfNeeded();
        Entry<V> created = new Entry<>(factory.get());
        Entry<V> raced = entries.putIfAbsent(key, created);
        if (raced != null) {
            return raced;
        }
        int currentSize = approxSize.incrementAndGet();
        if (!aboveHalf && currentSize >= halfCapacity) {
            aboveHalf = true;
        }
        return created;
    }

    /** 只读快照式清理：移除空闲最久的一批键，直到表掉到上限以下。 */
    private void evictIfNeeded() {
        if (approxSize.get() < maxKeys && entries.size() < maxKeys) {
            return;
        }
        int target = Math.max(1, maxKeys - Math.max(1, maxKeys / 16));
        // 固定大小的候选集：挑选最久未访问的若干键删掉，避免全表排序。
        String[] oldest = new String[DEFAULT_EVICTION_SAMPLE];
        long[] oldestAt = new long[DEFAULT_EVICTION_SAMPLE];
        while (entries.size() > target) {
            java.util.Arrays.fill(oldest, null);
            java.util.Arrays.fill(oldestAt, Long.MAX_VALUE);
            for (Map.Entry<String, Entry<V>> entry : entries.entrySet()) {
                long at = entry.getValue().lastAccessNanos;
                int slot = -1;
                long worst = Long.MIN_VALUE;
                for (int i = 0; i < oldest.length; i++) {
                    if (oldestAt[i] > worst) {
                        worst = oldestAt[i];
                        slot = i;
                    }
                }
                if (at < worst) {
                    oldest[slot] = entry.getKey();
                    oldestAt[slot] = at;
                }
            }
            boolean removedAny = false;
            for (String candidate : oldest) {
                if (candidate != null && entries.remove(candidate) != null) {
                    removedAny = true;
                    approxSize.decrementAndGet();
                }
            }
            if (!removedAny) {
                break;
            }
        }
        int exactSize = entries.size();
        approxSize.set(exactSize);
        aboveHalf = exactSize >= halfCapacity;
    }

    /** 一个键的状态连同它的最近访问时刻。 */
    static final class Entry<V> {

        private final V value;
        private volatile long lastAccessNanos;

        Entry(V value) {
            this.value = value;
            this.lastAccessNanos = System.nanoTime();
        }

        V value() {
            return value;
        }

        void touch() {
            touch(System.nanoTime());
        }

        void touch(long nowNanos) {
            if (nowNanos - lastAccessNanos >= TOUCH_INTERVAL_NANOS) {
                lastAccessNanos = nowNanos;
            }
        }
    }
}