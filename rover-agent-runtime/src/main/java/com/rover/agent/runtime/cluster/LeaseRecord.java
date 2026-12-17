package com.rover.agent.runtime.cluster;

import com.rover.common.util.Checks;

/**
 * 分布式租约快照记录。
 *
 * @param leaseName       租约名称（主键）
 * @param ownerId         当前持有该租约的节点 ID
 * @param fencingToken    单调递增防脑裂令牌（每次抢占或过期重获均严格自增）
 * @param expiresAtMillis 租约过期截止时间戳（毫秒；小于等于当前时间即失效）
 * @param updatedAtMillis 最近一次抢占/续租/释放时间戳（毫秒）
 */
public record LeaseRecord(
        String leaseName,
        String ownerId,
        long fencingToken,
        long expiresAtMillis,
        long updatedAtMillis) {

    public LeaseRecord {
        leaseName = Checks.isNotBlank(leaseName, () -> new IllegalArgumentException("leaseName 不能为空"));
        ownerId = Checks.isNotBlank(ownerId, () -> new IllegalArgumentException("ownerId 不能为空"));
        Checks.isTrue(fencingToken >= 0L,
                () -> new IllegalArgumentException("fencingToken 不能为负数: " + fencingToken));
        Checks.isTrue(expiresAtMillis >= 0L,
                () -> new IllegalArgumentException("expiresAtMillis 不能为负数: " + expiresAtMillis));
        Checks.isTrue(updatedAtMillis >= 0L,
                () -> new IllegalArgumentException("updatedAtMillis 不能为负数: " + updatedAtMillis));
    }

    /** 判断租约在指定时刻是否已过期。 */
    public boolean isExpiredAt(long nowMillis) {
        return expiresAtMillis <= nowMillis;
    }

    /** 判断租约在指定时刻是否由目标节点有效持有。 */
    public boolean isOwnedBy(String nodeId, long nowMillis) {
        return nodeId != null && nodeId.equals(ownerId) && !isExpiredAt(nowMillis);
    }
}
