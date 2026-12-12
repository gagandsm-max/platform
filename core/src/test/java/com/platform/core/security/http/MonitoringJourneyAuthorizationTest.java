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
        var operations = Map.ofEntries(
            Map.entry("GET /licence", PlatformPermissions.LICENCE_READ),
            Map.entry("POST /licence", PlatformPermissions.LICENCE_MANAGE),
            Map.entry("POST /licence:reconcile", PlatformPermissions.LICENCE_MANAGE),
            Map.entry("POST /discovery/requests", PlatformPermissions.DISCOVERY_RUN),
            Map.entry("GET /monitoring-profiles/"+id+"/versions/1", PlatformPermissions.PROFILE_READ),
            Map.entry("PUT /monitoring-profiles/"+id+"/versions/1", PlatformPermissions.PROFILE_MANAGE),
            Map.entry("GET /onboarding/candidates", PlatformPermissions.ONBOARDING_REVIEW),
            Map.entry("POST /onboarding/candidates/" + id + ":decide", PlatformPermissions.ONBOARDING_REVIEW),
            Map.entry("GET /sensors/" + id + "/recurring-assignments", PlatformPermissions.MONITORING_SCHEDULE_READ),
            Map.entry("PUT /sensors/" + id + "/recurring-assignments", PlatformPermissions.MONITORING_SCHEDULE_ASSIGN));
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

    @Test void licenceBrowserRoutesAreMethodSpecificAndRejectQueryOverrides(){
        String root="/browser/api/v1/tenants/"+tenant+"/licence";
        assertNotNull(BrowserApiPaths.target("GET",root,null));
        assertNotNull(BrowserApiPaths.target("POST",root,null));
        assertNotNull(BrowserApiPaths.target("POST",root+":reconcile",null));
        for(String method:List.of("PUT","PATCH","DELETE"))assertNull(BrowserApiPaths.target(method,root,null));
        assertNull(BrowserApiPaths.target("GET",root+":reconcile",null));
        assertNull(BrowserApiPaths.target("POST",root,"tenant=other"));
        assertNull(BrowserApiPaths.target("POST",root+"/unexpected",null));
    }
    @Test void browserNeverExposesSensorResourceObservationWrites(){
        assertNull(BrowserApiPaths.target("POST","/browser/api/v1/sensor/provisioning/resource-observations",null));
        assertNull(BrowserApiPaths.target("POST","/browser/api/v1/tenants/"+tenant+"/sensor/provisioning/resource-observations",null));
    }

    @Test void asynchronousBulkRoutesRequireExactMethodsAndTenantReviewAuthority(){
        var mapper=new AuthorizationRouteMapper();
        var routes=Map.of("POST /onboarding/candidates:bulk-decide",PlatformPermissions.ONBOARDING_REVIEW,
            "GET /operations/"+id,PlatformPermissions.ONBOARDING_REVIEW,
            "GET /onboarding/bulk-decisions/"+id,PlatformPermissions.ONBOARDING_REVIEW,
            "POST /operations/"+id+":cancel",PlatformPermissions.ONBOARDING_REVIEW,
            "POST /onboarding/bulk-decisions/"+id+":cancel",PlatformPermissions.ONBOARDING_REVIEW);
        routes.forEach((operation,permission)->{
            var parts=operation.split(" ");String path="/api/v1/tenants/"+tenant+parts[1];
            assertTrue(mapper.evaluate(principal(permission),parts[0],path).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(PlatformPermissions.TENANT_READ),parts[0],path).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(permission),parts[0],"/api/v1/tenants/"+other+parts[1]).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(permission),"DELETE",path).orElseThrow().allowed());
            assertFalse(mapper.evaluate(principal(permission),parts[0],path+"/unexpected").orElseThrow().allowed());
        });
    }
    @Test void browserBulkRoutesDoNotExposeOtherOperationsOrCadenceOverrides(){
        String root="/browser/api/v1/tenants/"+tenant;
        assertNotNull(BrowserApiPaths.target("POST",root+"/onboarding/candidates:bulk-decide",null));
        for(String family:List.of("/operations/","/onboarding/bulk-decisions/")){
            assertNotNull(BrowserApiPaths.target("GET",root+family+id,null));
            assertNotNull(BrowserApiPaths.target("POST",root+family+id+":cancel",null));
            assertNull(BrowserApiPaths.target("GET",root+family+id+":cancel",null));
            assertNull(BrowserApiPaths.target("POST",root+family+id,null));
            assertNull(BrowserApiPaths.target("GET",root+family+id,"tenant=other"));
        }
        assertNull(BrowserApiPaths.target("POST",root+"/onboarding/candidates:bulk-decide","bypassCadence=true"));
        assertNull(BrowserApiPaths.target("GET",root+"/operations",null));
    }

}
