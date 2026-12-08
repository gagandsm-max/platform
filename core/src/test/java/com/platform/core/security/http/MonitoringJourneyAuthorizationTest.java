package com.platform.core.security.http;
import com.platform.core.security.authorization.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class MonitoringJourneyAuthorizationTest {
    final UUID tenant = UUID.randomUUID(), other = UUID.randomUUID(), id = UUID.randomUUID();
    PrincipalContext principal(Permission permission) {
        return new PrincipalContext("reviewer", AuthenticationState.AUTHENTICATED, Set.of(tenant),
            Set.of(new PermissionGrant(tenant, permission, ResourceScope.named(ResourceType.TENANT, Set.of(tenant)))));
    }
    @Test void dedicatedPermissionsAuthorizeOnlyTheirTenantAndOperation() {
        var mapper = new AuthorizationRouteMapper();
        var operations = Map.of(
            "POST /discovery/requests", PlatformPermissions.DISCOVERY_RUN,
            "GET /monitoring-profiles/"+id+"/versions/1", PlatformPermissions.PROFILE_READ,
            "PUT /monitoring-profiles/"+id+"/versions/1", PlatformPermissions.PROFILE_MANAGE,
            "GET /onboarding/candidates", PlatformPermissions.ONBOARDING_REVIEW,
            "POST /onboarding/candidates/" + id + ":decide", PlatformPermissions.ONBOARDING_REVIEW,
            "GET /sensors/" + id + "/recurring-assignments", PlatformPermissions.MONITORING_SCHEDULE_READ,
            "PUT /sensors/" + id + "/recurring-assignments", PlatformPermissions.MONITORING_SCHEDULE_ASSIGN);
        operations.forEach((operation, permission) -> {
            String[] parts = operation.split(" ");
            assertTrue(mapper.evaluate(principal(permission),parts[0],"/api/v1/tenants/"+tenant+parts[1]).orElseThrow().allowed(), operation);
            assertFalse(mapper.evaluate(principal(permission),parts[0],"/api/v1/tenants/"+other+parts[1]).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(PlatformPermissions.TENANT_READ),parts[0],"/api/v1/tenants/"+tenant+parts[1]).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(permission),"DELETE","/api/v1/tenants/"+tenant+parts[1]).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(permission),parts[0],"/api/v1/tenants/"+tenant+parts[1]+"/unexpected").orElseThrow().allowed());
        });
    }
    @Test void browserGatewayAllowsOnlyExplicitJourneyOperations() {
        String root="/browser/api/v1/tenants/"+tenant;
        assertEquals(root.substring(8)+"/discovery/requests", BrowserApiPaths.target("POST",root+"/discovery/requests",null));
        assertNotNull(BrowserApiPaths.target("POST",root+"/onboarding/candidates/"+id+":decide",null));
        assertNotNull(BrowserApiPaths.target("PUT",root+"/sensors/"+id+"/recurring-assignments",null));
        assertNull(BrowserApiPaths.target("DELETE",root+"/onboarding/candidates/"+id,null));
        assertNull(BrowserApiPaths.target("POST",root+"/entities",null));
        assertFalse(BrowserApiPaths.coreRead("POST",root.substring(8)+"/discovery/requests",null));
    }
    @Test void immutableProfilesUseExactBrowserMethodsAndNoQueryOverrides() {
        String path="/browser/api/v1/tenants/"+tenant+"/monitoring-profiles/"+id+"/versions/1";
        assertNotNull(BrowserApiPaths.target("GET",path,null));
        assertNotNull(BrowserApiPaths.target("PUT",path,null));
        for(String method:List.of("POST","PATCH","DELETE"))assertNull(BrowserApiPaths.target(method,path,null));
        assertNull(BrowserApiPaths.target("PUT",path,"force=true"));
        assertNull(BrowserApiPaths.target("PUT",path+"/unexpected",null));
        assertNull(BrowserApiPaths.target("PUT",path.substring(0,path.length()-1)+"0",null));
    }

}
