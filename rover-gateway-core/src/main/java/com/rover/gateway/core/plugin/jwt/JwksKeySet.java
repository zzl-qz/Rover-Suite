package com.rover.gateway.core.plugin.jwt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 不可变非对称验签公钥集合快照：支持按 {@code kid} 进行 O(1) 无锁查找，
 * 并通过版本号 {@link #version()} 通知令牌缓存在密钥集变更时自动失效已缓存条目。
 */
public final class JwksKeySet {

    public static final JwksKeySet EMPTY = new JwksKeySet(List.of(), Map.of(), 0L);

    private final List<JwkKey> allKeys;
    private final Map<String, List<JwkKey>> byKid;
    private final long version;

    private JwksKeySet(List<JwkKey> allKeys, Map<String, List<JwkKey>> byKid, long version) {
        this.allKeys = allKeys;
        this.byKid = byKid;
        this.version = version;
    }

    /** 基于解析出的公钥列表构建不可变快照。 */
    public static JwksKeySet of(List<JwkKey> keys, long version) {
        if (keys == null || keys.isEmpty()) {
            return new JwksKeySet(List.of(), Map.of(), version);
        }
        List<JwkKey> immutableAll = List.copyOf(keys);
        Map<String, List<JwkKey>> grouped = new HashMap<>();
        for (JwkKey key : immutableAll) {
            if (key.kid() != null && !key.kid().isEmpty()) {
                grouped.computeIfAbsent(key.kid(), ignored -> new ArrayList<>(1)).add(key);
            }
        }
        Map<String, List<JwkKey>> immutableByKid;
        if (grouped.isEmpty()) {
            immutableByKid = Map.of();
        } else {
            Map<String, List<JwkKey>> frozen = new HashMap<>(grouped.size());
            for (Map.Entry<String, List<JwkKey>> entry : grouped.entrySet()) {
                frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            immutableByKid = Collections.unmodifiableMap(frozen);
        }
        return new JwksKeySet(immutableAll, immutableByKid, version);
    }

    /** O(1) 按 {@code kid} 查找匹配公钥列表；未命中时返回空列表。 */
    public List<JwkKey> lookupByKid(String kid) {
        if (kid == null || kid.isEmpty() || byKid.isEmpty()) {
            return List.of();
        }
        return byKid.getOrDefault(kid, List.of());
    }

    public List<JwkKey> allKeys() {
        return allKeys;
    }

    public long version() {
        return version;
    }

    public boolean isEmpty() {
        return allKeys.isEmpty();
    }

    public int size() {
        return allKeys.size();
    }

    /** 返回与当前集合拥有相同公钥内容、但版本号更新后的新快照。 */
    public JwksKeySet withVersion(long newVersion) {
        return new JwksKeySet(allKeys, byKid, newVersion);
    }

    /** 结构化比对两组密钥内容是否完全一致（忽略版本号），用于避免无变更刷新触发不必要的缓存失效。 */
    public boolean hasSameKeys(JwksKeySet other) {
        if (this == other) {
            return true;
        }
        if (other == null || this.allKeys.size() != other.allKeys.size()) {
            return false;
        }
        for (int i = 0; i < this.allKeys.size(); i++) {
            JwkKey left = this.allKeys.get(i);
            JwkKey right = other.allKeys.get(i);
            if (!Objects.equals(left.kid(), right.kid())
                    || left.family() != right.family()
                    || left.pinnedAlgorithm() != right.pinnedAlgorithm()
                    || left.ecCurve() != right.ecCurve()
                    || !Arrays.equals(left.publicKey().getEncoded(), right.publicKey().getEncoded())) {
                return false;
            }
        }
        return true;
    }
}
