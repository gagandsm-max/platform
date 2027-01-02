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

class AuthorizationRouteMapperNcmTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final String BASE = "/api/v1/tenants/" + TENANT;

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    private record Route(String method, String path, Permission permission, ResourceType type) {
    }

    private static final List<Route> ROUTES = List.of(
            route("GET", "/entities/" + ENTITY + "/ncm", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("PUT", "/entities/" + ENTITY + "/ncm", PlatformPermissions.NCM_BACKUP, ResourceType.TENANT),
            route("GET", "/entities/" + ENTITY + "/configs", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("GET", "/entities/1-1-1-1-1/configs/1-1-1-1-1", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("PUT", "/entities/1-1-1-1-1/ncm", PlatformPermissions.NCM_BACKUP, ResourceType.TENANT),
            route("GET", "/entities/" + ENTITY + "/configs/" + ENTITY, PlatformPermissions.NCM_READ,
                    ResourceType.TENANT),
            route("POST", "/ncm/jobs", PlatformPermissions.NCM_BACKUP, ResourceType.TENANT),
            route("GET", "/ncm/jobs", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("GET", "/ncm/changes", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("GET", "/ncm/diffs", PlatformPermissions.NCM_READ, ResourceType.TENANT),
            route("GET", "/credential-profiles", PlatformPermissions.CREDENTIAL_USE, ResourceType.CREDENTIAL),
            route("GET", "/ssh-monitors", PlatformPermissions.CREDENTIAL_USE, ResourceType.CREDENTIAL),
            route("PUT", "/entities/" + ENTITY + "/ssh-monitor", PlatformPermissions.CREDENTIAL_EDIT,
                    ResourceType.CREDENTIAL),
            route("POST", "/credential-profiles", PlatformPermissions.CREDENTIAL_EDIT, ResourceType.CREDENTIAL));

    private static Route route(String method, String path, Permission permission, ResourceType type) {
        return new Route(method, path, permission, type);
    }

    @Test
    void eachNcmRouteNeedsExactlyItsOwnPermission() {
        for (Route route : ROUTES) {
            assertTrue(evaluate(route, route.permission(), route.type()).allowed(),
                    route.method() + " " + route.path());
            for (Route other : ROUTES) {
                if (!other.permission().equals(route.permission())) {
                    assertFalse(evaluate(route, other.permission(), other.type()).allowed(),
                            route.method() + " " + route.path() + " with " + other.permission());
                }
            }
            assertFalse(evaluate(route, PlatformPermissions.ENTITY_READ, ResourceType.ENTITY).allowed(), route.path());
        }
    }

    @Test
    void dependencyRoutesUseTheEntityPermissions() {
        for (Route route : List.of(
                route("GET", "/entities/upstreams", PlatformPermissions.ENTITY_READ, ResourceType.ENTITY),
                route("GET", "/entities/" + ENTITY + "/upstream", PlatformPermissions.ENTITY_READ, ResourceType.ENTITY),
                route("PUT", "/entities/" + ENTITY + "/upstream", PlatformPermissions.ENTITY_UPDATE,
                        ResourceType.ENTITY))) {
            assertTrue(evaluate(route, route.permission(), route.type()).allowed(), route.path());
        }
        Route incident = route("GET", "/incidents", PlatformPermissions.ALERTS_READ, ResourceType.TENANT);
        assertTrue(evaluate(incident, incident.permission(), incident.type()).allowed());
        assertFalse(evaluate(incident, PlatformPermissions.ENTITY_READ, ResourceType.ENTITY).allowed());
        Route change = route("PUT", "/entities/" + ENTITY + "/upstream", PlatformPermissions.ENTITY_UPDATE,
                ResourceType.ENTITY);
        assertFalse(evaluate(change, PlatformPermissions.ENTITY_READ, ResourceType.ENTITY).allowed());
    }

    private AuthorizationDecision evaluate(Route route, Permission permission, ResourceType type) {
        PrincipalContext principal = new PrincipalContext(
                "subject", AuthenticationState.AUTHENTICATED, Set.of(TENANT),
                Set.of(new PermissionGrant(TENANT, permission, ResourceScope.tenantWide(type))));
        return mapper.evaluate(principal, route.method(), BASE + route.path()).orElseThrow();
    }
}
