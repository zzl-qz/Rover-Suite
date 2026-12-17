package com.rover.admin.web;

import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rover.admin.security.AdminUserStore;
import com.rover.agent.core.port.RouteControlPort;
import com.rover.agent.runtime.cluster.DistributedLeaseManager;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 验证 Admin 控制面 HA 分布式租约只读接口（{@code GET /api/cluster/lease}）的鉴权与 JSON 响应契约。 */
@SpringBootTest
@TestPropertySource(properties = {
        "rover.admin.log-store-path=./target/test-data/ClusterLeaseControllerTest/rover",
        "rover.cluster.lease.node-id=admin-ha-test-node",
        "rover.cluster.lease.name=rover-admin-leader",
        "rover.cluster.lease.ttl-seconds=15",
        "rover.cluster.lease.renew-interval-seconds=5"
})
@AutoConfigureMockMvc
class ClusterLeaseControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DistributedLeaseManager leaseManager;

    @Autowired
    private AdminUserStore userStore;

    @Autowired
    private RouteControlPort control;

    @BeforeEach
    void setUp() {
        userStore.saveAccount(
                "lease-viewer", "test-viewer-password", Set.of("VIEWER"), control.resourceNamespace(), true);
    }

    @Test
    void requiresAuthenticationForClusterLeaseEndpoint() throws Exception {
        mockMvc.perform(get("/api/cluster/lease"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void returnsCurrentNodeLeaderStateAndFencingToken() throws Exception {
        mockMvc.perform(get("/api/cluster/lease").with(user(AdminUserStore.DEFAULT_USERNAME)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leaseName").value("rover-admin-leader"))
                .andExpect(jsonPath("$.nodeId").value("admin-ha-test-node"))
                .andExpect(jsonPath("$.leader").value(true))
                .andExpect(jsonPath("$.ownerId").value("admin-ha-test-node"))
                .andExpect(jsonPath("$.fencingToken").value(greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.expiresAtMillis").value(greaterThan(0L)))
                .andExpect(jsonPath("$.expired").value(false));

        // VIEWER 具备 READ 权限，可只读查询集群租约状态
        mockMvc.perform(get("/api/cluster/lease").with(user("lease-viewer")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leader").value(true))
                .andExpect(jsonPath("$.nodeId").value("admin-ha-test-node"));
    }

    @Test
    void supportsQueryingNamedLeaseSnapshot() throws Exception {
        String customLease = "ops-scheduler-job-" + System.nanoTime();
        mockMvc.perform(get("/api/cluster/lease")
                        .param("leaseName", customLease)
                        .with(user(AdminUserStore.DEFAULT_USERNAME)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leaseName").value(customLease))
                .andExpect(jsonPath("$.leader").value(false))
                .andExpect(jsonPath("$.ownerId").value(""))
                .andExpect(jsonPath("$.fencingToken").value(0))
                .andExpect(jsonPath("$.expired").value(true));

        leaseManager.tryAcquireOrRenew(customLease);

        mockMvc.perform(get("/api/cluster/lease")
                        .param("leaseName", customLease)
                        .with(user(AdminUserStore.DEFAULT_USERNAME)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leaseName").value(customLease))
                .andExpect(jsonPath("$.leader").value(true))
                .andExpect(jsonPath("$.ownerId").value("admin-ha-test-node"))
                .andExpect(jsonPath("$.fencingToken").value(1))
                .andExpect(jsonPath("$.expired").value(false));
    }
}
