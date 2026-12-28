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

import static org.junit.jupiter.api.Assertions.*;

class FlowAuthorizationRouteTest {

    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void flowReadGrantAllowsGetForMatchingTenantOnly() {
        PrincipalContext principal = new PrincipalContext(
                "operator-1",
                AuthenticationState.AUTHENTICATED,
                Set.of(TENANT_A),
                Set.of(new PermissionGrant(
                        TENANT_A,
                        PlatformPermissions.FLOW_READ,
                        ResourceScope.tenantWide(ResourceType.TENANT)
                ))
        );

        Optional<AuthorizationDecision> topTalkers = mapper.evaluate(
                principal, "GET", "/api/v1/tenants/" + TENANT_A + "/flows/top-talkers");
        assertTrue(topTalkers.isPresent());
        assertTrue(topTalkers.get().allowed());

        Optional<AuthorizationDecision> conversations = mapper.evaluate(
                principal, "GET", "/api/v1/tenants/" + TENANT_A + "/flows/conversations");
        assertTrue(conversations.isPresent());
        assertTrue(conversations.get().allowed());

        Optional<AuthorizationDecision> crossTenant = mapper.evaluate(
                principal, "GET", "/api/v1/tenants/" + TENANT_B + "/flows/top-talkers");
        assertTrue(crossTenant.isPresent());
        assertFalse(crossTenant.get().allowed());
    }

    @Test
    void nonFlowPermissionAndUnsupportedFlowMethodFailClosed() {
        PrincipalContext entityOnly = new PrincipalContext(
                "operator-2",
                AuthenticationState.AUTHENTICATED,
                Set.of(TENANT_A),
                Set.of(new PermissionGrant(
                        TENANT_A,
                        PlatformPermissions.ENTITY_READ,
                        ResourceScope.tenantWide(ResourceType.ENTITY)
                ))
        );

        Optional<AuthorizationDecision> deniedWithoutFlowPerm = mapper.evaluate(
                entityOnly, "GET", "/api/v1/tenants/" + TENANT_A + "/flows/top-talkers");
        assertTrue(deniedWithoutFlowPerm.isPresent());
        assertFalse(deniedWithoutFlowPerm.get().allowed());

        PrincipalContext flowPrincipal = new PrincipalContext(
                "operator-1",
                AuthenticationState.AUTHENTICATED,
                Set.of(TENANT_A),
                Set.of(new PermissionGrant(
                        TENANT_A,
                        PlatformPermissions.FLOW_READ,
                        ResourceScope.tenantWide(ResourceType.TENANT)
                ))
        );

        Optional<AuthorizationDecision> deniedPost = mapper.evaluate(
                flowPrincipal, "POST", "/api/v1/tenants/" + TENANT_A + "/flows/top-talkers");
        assertTrue(deniedPost.isPresent());
        assertFalse(deniedPost.get().allowed());
    }
}
