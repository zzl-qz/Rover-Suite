package com.rover.admin.web;

import com.rover.agent.runtime.cluster.DistributedLeaseManager;
import com.rover.agent.runtime.cluster.LeaseRecord;
import com.rover.common.util.Checks;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin 控制面高可用分布式租约只读查询接口（{@code GET /api/cluster/lease}）。
 *
 * <p>复用 Admin 既有 {@code /api/*} 登录态与 {@code READ} RBAC 鉴权，
 * 展示当前节点 ID、是否为 Leader、当前持主节点、租约过期时间戳与防脑裂 {@code fencingToken}。
 */
@RestController
@RequestMapping(AdminApiPaths.PREFIX)
public class ClusterLeaseController {

    public static final String CLUSTER_LEASE_PATH = "/cluster/lease";

    private final DistributedLeaseManager leaseManager;

    public ClusterLeaseController(DistributedLeaseManager leaseManager) {
        this.leaseManager = Checks.isNotNull(
                leaseManager, () -> new IllegalArgumentException("DistributedLeaseManager 不能为空"));
    }

    /** 查询指定或默认主租约的当前集群状态。 */
    @GetMapping(CLUSTER_LEASE_PATH)
    public Map<String, Object> leaseStatus(
            @RequestParam(name = "leaseName", required = false) String leaseName) {
        String effectiveLeaseName = (leaseName == null || leaseName.isBlank())
                ? leaseManager.defaultLeaseName()
                : leaseName.strip();
        long observedAtMillis = System.currentTimeMillis();
        Optional<LeaseRecord> snapshot = leaseManager.snapshot(effectiveLeaseName);
        boolean leader = snapshot
                .map(record -> record.isOwnedBy(leaseManager.nodeId(), observedAtMillis))
                .orElse(false);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("leaseName", effectiveLeaseName);
        result.put("nodeId", leaseManager.nodeId());
        result.put("leader", leader);
        result.put("ownerId", snapshot.map(LeaseRecord::ownerId).orElse(""));
        result.put("fencingToken", snapshot.map(LeaseRecord::fencingToken).orElse(0L));
        result.put("expiresAtMillis", snapshot.map(LeaseRecord::expiresAtMillis).orElse(0L));
        result.put("updatedAtMillis", snapshot.map(LeaseRecord::updatedAtMillis).orElse(0L));
        result.put("expired", snapshot.map(record -> record.isExpiredAt(observedAtMillis)).orElse(true));
        result.put("observedAtMillis", observedAtMillis);
        return result;
    }
}
