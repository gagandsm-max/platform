package com.platform.core.security.http;

import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.AuthorizationDecision;
import com.platform.core.security.authorization.Permission;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationRouteMapperPollingTest {

    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ENTITY_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID ENTITY_OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID CRED_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");
    private static final String BASE = "/api/v1/tenants/" + TENANT_A;

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    private record Route(String method, String path, Permission permission, ResourceType type) {
    }

    private static final List<Route> ROUTES = List.of(
            new Route("GET", "/snmp-credentials", PlatformPermissions.CREDENTIAL_USE, ResourceType.CREDENTIAL),
            new Route("POST", "/snmp-credentials", PlatformPermissions.CREDENTIAL_EDIT, ResourceType.CREDENTIAL),
            new Route("DELETE", "/snmp-credentials/" + CRED_A, PlatformPermissions.CREDENTIAL_EDIT, ResourceType.CREDENTIAL),
            new Route("GET", "/sensors", PlatformPermissions.TENANT_READ, ResourceType.TENANT),
            new Route("GET", "/poll-devices", PlatformPermissions.ENTITY_READ, ResourceType.ENTITY),
            new Route("POST", "/poll-devices", PlatformPermissions.ENTITY_CREATE, ResourceType.ENTITY),
            new Route("PUT", "/poll-devices/" + ENTITY_A, PlatformPermissions.ENTITY_UPDATE, ResourceType.ENTITY),
            new Route("POST", "/poll-devices/" + ENTITY_A + "/disable", PlatformPermissions.ENTITY_UPDATE, ResourceType.ENTITY),
            new Route("POST", "/poll-devices/" + ENTITY_A + "/enable", PlatformPermissions.ENTITY_UPDATE, ResourceType.ENTITY));

    @Test
    void pollingRoutesEnforceExactFoundationPermissionsAndTenantIsolation() {
        for (Route route : ROUTES) {
            assertTrue(evaluate(TENANT_A, route, route.permission(), route.type()).allowed(),
                    route.method() + " " + route.path());
            assertFalse(evaluate(TENANT_B, route, route.permission(), route.type()).allowed(),
                    "cross-tenant " + route.method() + " " + route.path());
            assertFalse(evaluate(TENANT_A, route, PlatformPermissions.NCM_READ, ResourceType.TENANT).allowed(),
                    "wrong permission " + route.method() + " " + route.path());
        }
    }

    @Test
    void entityScopedUpdateGrantAppliesOnlyToMatchingPollDevice() {
        PrincipalContext scoped = new PrincipalContext(
                "user-scoped",
                AuthenticationState.AUTHENTICATED,
                Set.of(TENANT_A),
                Set.of(new PermissionGrant(
                        TENANT_A,
                        PlatformPermissions.ENTITY_UPDATE,
                        new ResourceScope(ResourceType.ENTITY, ResourceScope.Kind.NAMED_RESOURCES, Set.of(ENTITY_A)))));
        assertTrue(mapper.evaluate(scoped, "PUT", BASE + "/poll-devices/" + ENTITY_A).orElseThrow().allowed());
        assertFalse(mapper.evaluate(scoped, "PUT", BASE + "/poll-devices/" + ENTITY_OTHER).orElseThrow().allowed());
        assertTrue(mapper.evaluate(scoped, "POST", BASE + "/poll-devices/" + ENTITY_A + "/disable").orElseThrow().allowed());
        assertFalse(mapper.evaluate(scoped, "POST", BASE + "/poll-devices/" + ENTITY_OTHER + "/disable").orElseThrow().allowed());
    }

    @Test
    void credentialScopedGrantDeletesOnlyThatProfile() {
        PrincipalContext scoped = new PrincipalContext("user-scoped", AuthenticationState.AUTHENTICATED,
                Set.of(TENANT_A), Set.of(new PermissionGrant(TENANT_A, PlatformPermissions.CREDENTIAL_EDIT,
                        new ResourceScope(ResourceType.CREDENTIAL, ResourceScope.Kind.NAMED_RESOURCES, Set.of(CRED_A)))));
        assertTrue(mapper.evaluate(scoped, "DELETE", BASE + "/snmp-credentials/" + CRED_A).orElseThrow().allowed());
        assertFalse(mapper.evaluate(scoped, "DELETE", BASE + "/snmp-credentials/" + ENTITY_A).orElseThrow().allowed());
    }

    private AuthorizationDecision evaluate(UUID grantedTenant, Route route, Permission permission, ResourceType type) {
        PrincipalContext principal = new PrincipalContext(
                "user-1",
                AuthenticationState.AUTHENTICATED,
                Set.of(grantedTenant),
                Set.of(new PermissionGrant(grantedTenant, permission, ResourceScope.tenantWide(type))));
        return mapper.evaluate(principal, route.method(), BASE + route.path()).orElseThrow();
    }
}
