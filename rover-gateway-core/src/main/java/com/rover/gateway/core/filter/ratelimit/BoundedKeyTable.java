package com.rover.gateway.core.filter.ratelimit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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

    private final int maxKeys;
    private final Map<String, Entry<V>> entries = new ConcurrentHashMap<>();

    BoundedKeyTable(int maxKeys) {
        this.maxKeys = Math.max(1, maxKeys);
    }

    int size() {
        return entries.size();
    }

    /** 取已有状态；不存在返回 null，不建键。 */
    V get(String key) {
        Entry<V> entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        entry.touch();
        return entry.value;
    }

    /**
     * 取状态，缺失时用工厂建一个。
     *
     * <p>腾出位置永远成功：先尝试淘汰最久未访问的一批键，实在腾不出（例如并发放置）
     * 就保留新键并让表短暂超限，下一次放置时继续收敛。宁可短时多占几十个键，
     * 也不能因为「表满」反过来拒绝正常请求。
     */
    V computeIfAbsent(String key, Supplier<V> factory) {
        Entry<V> existing = entries.get(key);
        if (existing != null) {
            existing.touch();
            return existing.value;
        }
        evictIfNeeded();
        Entry<V> created = new Entry<>(factory.get());
        Entry<V> raced = entries.putIfAbsent(key, created);
        if (raced != null) {
            raced.touch();
            return raced.value;
        }
        return created.value;
    }

    /** 只读快照式清理：移除空闲最久的一批键，直到表掉到上限以下。 */
    private void evictIfNeeded() {
        if (entries.size() < maxKeys) {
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
                }
            }
            if (!removedAny) {
                return;
            }
        }
    }

    /** 一个键的状态连同它的最近访问时刻。 */
    static final class Entry<V> {

        private final V value;
        private volatile long lastAccessNanos;

        Entry(V value) {
            this.value = value;
            this.lastAccessNanos = System.nanoTime();
        }

        void touch() {
            lastAccessNanos = System.nanoTime();
        }
    }
}