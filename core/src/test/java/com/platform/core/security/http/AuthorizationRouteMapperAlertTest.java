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

class AuthorizationRouteMapperAlertTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void tenantWideAlertsReadAllowsListAndGet() {
        PrincipalContext principal = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ALERTS_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertAllowed(principal, "GET", "/api/v1/tenants/" + TENANT + "/alerts");
        assertAllowed(principal, "GET", "/api/v1/tenants/" + TENANT + "/alerts/" + ALERT);
    }

    @Test
    void missingAlertsReadIsDenied() {
        PrincipalContext principal = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ENTITY_READ, ResourceScope.tenantWide(ResourceType.ENTITY))
        );
        assertDenied(principal, "GET", "/api/v1/tenants/" + TENANT + "/alerts");
    }

    @Test
    void otherTenantGrantDoesNotAuthorizeAlertRead() {
        PrincipalContext principal = principal(
                OTHER,
                new PermissionGrant(OTHER, PlatformPermissions.ALERTS_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(principal, "GET", "/api/v1/tenants/" + TENANT + "/alerts");
    }

    @Test
    void alertWriteIsDenied() {
        PrincipalContext principal = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ALERTS_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(principal, "POST", "/api/v1/tenants/" + TENANT + "/alerts");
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
                "alert-reader",
                AuthenticationState.AUTHENTICATED,
                Set.of(tenantId),
                Set.of(grant)
        );
    }
}
