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

class AuthorizationRouteMapperSensorAuthorityTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-000000000002");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void tenantUpdateAllowsPostAndDeniesGetDeleteAndOtherPermissions() {
        PrincipalContext admin = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        String route = "/api/v1/tenants/" + TENANT + "/sensor-enrollment-authorities";
        assertAllowed(admin, "POST", route);
        assertDenied(admin, "GET", route);
        assertDenied(admin, "DELETE", route);

        PrincipalContext reader = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(reader, "POST", route);

        PrincipalContext crossTenant = principal(
                OTHER,
                new PermissionGrant(OTHER, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(crossTenant, "POST", route);
    }

    @Test
    void agentAuthoritiesNeedTenantUpdateOfThatTenant() {
        String route = "/api/v1/tenants/" + TENANT + "/agent-enrollment-authorities";
        PrincipalContext admin = principal(TENANT, new PermissionGrant(
                TENANT, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT)));
        assertAllowed(admin, "POST", route);
        assertDenied(admin, "GET", route);
        assertDenied(principal(TENANT, new PermissionGrant(TENANT, PlatformPermissions.TENANT_READ,
                ResourceScope.tenantWide(ResourceType.TENANT))), "POST", route);
        assertDenied(principal(OTHER, new PermissionGrant(OTHER, PlatformPermissions.TENANT_UPDATE,
                ResourceScope.tenantWide(ResourceType.TENANT))), "POST", route);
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
