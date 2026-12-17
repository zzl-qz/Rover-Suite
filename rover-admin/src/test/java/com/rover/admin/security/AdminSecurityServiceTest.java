package com.rover.admin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rover.admin.config.AdminProperties;
import com.rover.admin.security.AdminAccess.Permission;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class AdminSecurityServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void mapsRolesToPermissionsAndEnforcesIsolationManager() {
        AdminProperties props = new AdminProperties();
        props.setLogStorePath(tempDir.resolve("security-rbac").toString());
        AdminUserStore store = new AdminUserStore(props, new BCryptPasswordEncoder());
        try {
            AdminSecurityService service = new AdminSecurityService(store);
            assertTrue(service.usingDefaultPassword());
            assertTrue(service.permissions(AdminUserStore.DEFAULT_USERNAME).contains(Permission.MANAGE_SYSTEM));
            service.requireInstanceIsolationManager(AdminUserStore.DEFAULT_USERNAME);

            store.saveAccount("viewer-1", "viewer-strong-password", Set.of("VIEWER"), "default", true);
            assertEquals(Set.of(Permission.READ), service.permissions("viewer-1"));
            assertThrows(AdminAccess.Denied.class, () -> service.requireInstanceIsolationManager("viewer-1"));
            assertNull(service.acquireWritePermit("viewer-1"));

            try (var permit = service.acquireWritePermit(AdminUserStore.DEFAULT_USERNAME)) {
                assertNotNull(permit);
            }

            service.changeOwnPassword(
                    AdminUserStore.DEFAULT_USERNAME,
                    AdminUserStore.DEFAULT_PASSWORD,
                    "new-strong-admin-password-2026");
            assertFalse(service.usingDefaultPassword());

            service.beginClosing();
            assertTrue(service.writesStopped());
            assertNull(service.acquireWritePermit(AdminUserStore.DEFAULT_USERNAME));
            assertThrows(AdminAccess.Denied.class,
                    () -> service.requireInstanceIsolationManager(AdminUserStore.DEFAULT_USERNAME));
        } finally {
            store.close();
        }
    }

    @Test
    void mapsControlPlaneEndpointsToReadAndManageSystemPermissions() {
        assertEquals(Permission.READ, AdminSecurityFilters.permission("/api/overview", "GET"));
        assertEquals(Permission.READ, AdminSecurityFilters.permission("/api/plugins", "GET"));
        assertEquals(Permission.READ, AdminSecurityFilters.permission("/api/cluster/lease", "GET"));
        assertEquals(Permission.READ, AdminSecurityFilters.permission("/api/auth/password", "POST"));
        assertEquals(Permission.MANAGE_SYSTEM, AdminSecurityFilters.permission("/api/routes", "POST"));
        assertEquals(Permission.MANAGE_SYSTEM, AdminSecurityFilters.permission("/api/routes/plugins", "PUT"));
        assertEquals(Permission.MANAGE_SYSTEM, AdminSecurityFilters.permission("/api/plugin-configs", "PUT"));
        assertEquals(Permission.MANAGE_SYSTEM,
                AdminSecurityFilters.permission("/api/routes/instances/isolations", "POST"));
    }
}
