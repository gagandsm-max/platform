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

class AuthorizationRouteMapperThresholdRuleTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID RULE = UUID.fromString("018f0e0a-0000-7000-8000-0000000000d1");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void alertsReadAllowsListingAndGetOnly() {
        PrincipalContext reader = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ALERTS_READ, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertAllowed(reader, "GET", base(TENANT));
        assertAllowed(reader, "GET", base(TENANT) + "/" + RULE);

        assertDenied(reader, "POST", base(TENANT));
        assertDenied(reader, "PUT", base(TENANT) + "/" + RULE);
        assertDenied(reader, "POST", base(TENANT) + "/" + RULE + "/enable");
        assertDenied(reader, "POST", base(TENANT) + "/" + RULE + "/disable");
    }

    @Test
    void tenantUpdateAllowsCreateEditEnableAndDisable() {
        PrincipalContext writer = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertAllowed(writer, "POST", base(TENANT));
        assertAllowed(writer, "PUT", base(TENANT) + "/" + RULE);
        assertAllowed(writer, "POST", base(TENANT) + "/" + RULE + "/enable");
        assertAllowed(writer, "POST", base(TENANT) + "/" + RULE + "/disable");

        assertDenied(writer, "DELETE", base(TENANT) + "/" + RULE);
        assertDenied(writer, "GET", base(TENANT) + "/" + RULE + "/enable");
        assertDenied(writer, "POST", base(TENANT) + "/not-a-uuid/enable");
    }

    @Test
    void otherTenantGrantAndUnrelatedPermissionsAreDenied() {
        PrincipalContext otherTenant = principal(
                OTHER,
                new PermissionGrant(OTHER, PlatformPermissions.TENANT_UPDATE, ResourceScope.tenantWide(ResourceType.TENANT))
        );
        assertDenied(otherTenant, "GET", base(TENANT));
        assertDenied(otherTenant, "POST", base(TENANT));
        assertDenied(otherTenant, "PUT", base(TENANT) + "/" + RULE);
        assertDenied(otherTenant, "POST", base(TENANT) + "/" + RULE + "/disable");

        PrincipalContext entityReader = principal(
                TENANT,
                new PermissionGrant(TENANT, PlatformPermissions.ENTITY_READ, ResourceScope.tenantWide(ResourceType.ENTITY))
        );
        assertDenied(entityReader, "GET", base(TENANT));
    }

    private static String base(UUID tenantId) {
        return "/api/v1/tenants/" + tenantId + "/threshold-rules";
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
