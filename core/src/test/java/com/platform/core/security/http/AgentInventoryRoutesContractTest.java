package com.platform.core.security.http;

import com.platform.core.security.authorization.*;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AgentInventoryRoutesContractTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final String ROOT = "/api/v1/tenants/" + TENANT;

    @Test
    void browserAllowsOnlyExactReadPaths() {
        for (String route : new String[]{"/agents", "/agents/agent-1"}) {
            assertEquals(ROOT + route + "?page=1&limit=10",
                    BrowserApiPaths.target("GET", "/browser" + ROOT + route, "page=1&limit=10"));
            for (String method : new String[]{"POST", "PUT", "PATCH", "DELETE"}) {
                assertNull(BrowserApiPaths.target(method, "/browser" + ROOT + route, null));
            }
        }
        for (String route : new String[]{"/agents/agent-1/credentials", "/agents/../agent-1",
                "/agents/%2e%2e", "/agents//agent-1", "/agents/agent-1:activate"}) {
            assertNull(BrowserApiPaths.target("GET", "/browser" + ROOT + route, null));
        }
        assertEquals(ROOT + "/agents?agentId=branch%2F%40%20node",
                BrowserApiPaths.target("GET", "/browser" + ROOT + "/agents", "agentId=branch%2F%40%20node"));
    }

    @Test
    void bearerRequiresExplicitAgentReadWithinTheExactTenant() {
        var mapper = new AuthorizationRouteMapper();
        var reader = principal(PlatformPermissions.AGENT_READ);
        for (String suffix : new String[]{"/agents", "/agents/agent-1"}) {
            assertTrue(mapper.evaluate(reader, "GET", ROOT + suffix).orElseThrow().allowed());
            assertFalse(mapper.evaluate(reader, "GET", "/api/v1/tenants/" + OTHER + suffix).orElseThrow().allowed());
            assertFalse(mapper.evaluate(reader, "POST", ROOT + suffix).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(PlatformPermissions.TENANT_READ), "GET", ROOT + suffix)
                    .orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(PlatformPermissions.MONITORING_SCHEDULE_READ), "GET", ROOT + suffix)
                    .orElseThrow().allowed());
        }
    }

    @Test
    void unrelatedResourceGrantCannotEnumerateAgentInventory() {
        var principal = new PrincipalContext("operator", AuthenticationState.AUTHENTICATED, Set.of(TENANT),
                Set.of(new PermissionGrant(TENANT, PlatformPermissions.ENTITY_READ,
                        ResourceScope.named(ResourceType.ENTITY, Set.of(UUID.randomUUID())))));
        assertFalse(new AuthorizationRouteMapper().evaluate(principal, "GET", ROOT + "/agents")
                .orElseThrow().allowed());
        assertEquals(ResourceType.TENANT, PermissionResourceBindings.requiredResourceType(PlatformPermissions.AGENT_READ));
        assertThrows(IllegalArgumentException.class,
                () -> PermissionResourceBindings.requireCompatible(PlatformPermissions.AGENT_READ, ResourceType.ENTITY));
    }

    private static PrincipalContext principal(Permission permission) {
        return new PrincipalContext("operator", AuthenticationState.AUTHENTICATED, Set.of(TENANT),
                Set.of(new PermissionGrant(TENANT, permission, ResourceScope.tenantWide(ResourceType.TENANT))));
    }
}
