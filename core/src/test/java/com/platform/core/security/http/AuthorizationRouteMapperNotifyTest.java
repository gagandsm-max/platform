package com.platform.core.security.http;

import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.AuthorizationDecision;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationRouteMapperNotifyTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void tenantUpdateAllowsReadSaveAndTest() {
        PrincipalContext principal = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertAllowed(principal, "GET", path(TENANT));
        assertAllowed(principal, "PUT", path(TENANT));
        assertAllowed(principal, "POST", path(TENANT) + "/test");
    }

    @Test
    void alertsReadAndTenantReadCannotManageNotifications() {
        PrincipalContext reader = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ALERTS_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        PrincipalContext tenantReader = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(reader, "GET", path(TENANT));
        assertDenied(reader, "PUT", path(TENANT));
        assertDenied(tenantReader, "GET", path(TENANT));
        assertDenied(tenantReader, "POST", path(TENANT) + "/test");
    }

    @Test
    void otherTenantGrantDoesNotAuthorizeNotificationSettings() {
        PrincipalContext principal = principal(
                OTHER,
                new PermissionGrant(OTHER, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(principal, "GET", path(TENANT));
        assertDenied(principal, "PUT", path(TENANT));
        assertDenied(principal, "POST", path(TENANT) + "/test");
    }

    @Test
    void unknownNotificationMethodIsDenied() {
        PrincipalContext principal = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(principal, "DELETE", path(TENANT));
        assertDenied(principal, "GET", path(TENANT) + "/test");
    }

    private static String path(UUID tenantId) {
        return "/api/v1/tenants/" + tenantId + "/alert-notifications";
    }

    private void assertAllowed(PrincipalContext principal, String method, String path) {
        Optional<AuthorizationDecision> decision = mapper.evaluate(principal, method, path);
        assertTrue(decision.isPresent());
        assertTrue(decision.get().allowed());
    }

    private void assertDenied(PrincipalContext principal, String method, String path) {
        Optional<AuthorizationDecision> decision = mapper.evaluate(principal, method, path);
        assertTrue(decision.isPresent());
        assertEquals(AuthorizationDecision.Outcome.DENY, decision.get().outcome());
        assertTrue(!decision.get().allowed());
    }

    private static PrincipalContext principal(UUID tenantId, PermissionGrant grant) {
        return new PrincipalContext(
                "018f0e0a-0000-7000-8000-0000000000aa",
                AuthenticationState.AUTHENTICATED,
                Set.of(tenantId),
                Set.of(grant)
        );
    }
}
