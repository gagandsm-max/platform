package com.platform.core.security.http;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class BrowserOperationalRoutesContractTest {
    private static final String ROOT="/browser/api/v1/tenants/018f0e0a-0000-7000-8000-0000000000a1";
    private static final String ID="018f0e0a-0000-7000-8000-0000000000a2";
    @Test void exactOperationalReadsAreAvailable() {
        for(String route:new String[]{"/alerts/"+ID+"/events","/alert-policies","/alert-policies/"+ID+"/versions/1","/maintenance-windows","/suppression-rules","/incidents/"+ID+"/events","/incidents/"+ID+"/rca","/incidents/"+ID+"/flight-recorder","/rca/"+ID+"/revisions/1","/query/topology:graph","/services","/services/"+ID,"/services/"+ID+"/impact","/operational-intelligence/status","/operational-intelligence/value-summary","/report-definitions/"+ID,"/report-obligations","/report-runs/"+ID+"/artifact"}) {
            assertNotNull(BrowserApiPaths.target("GET",ROOT+route,null),route);
            assertNull(BrowserApiPaths.target("DELETE",ROOT+route,null),route);
        }
    }
    @Test void mutationsRequireTheirExactMethodAndPath() {
        for(String route:new String[]{"/alerts/"+ID+":acknowledge","/alert-policies/"+ID+"/versions/1:validate","/maintenance-windows:preview","/suppression-rules/"+ID+":enable","/incidents/"+ID+":reopen","/incidents/"+ID+"/rca:evaluate","/incidents/"+ID+"/flight-recorder:pin","/rca/"+ID+"/revisions/1:feedback","/operational-intelligence:run","/report-runs/"+ID+"/artifact:revoke","/topology/edges","/topology/edges/"+ID+":deactivate","/services","/report-obligations/"+ID+":resume","/report-runs/"+ID+":cancel"}) {
            assertNotNull(BrowserApiPaths.target("POST",ROOT+route,null),route);
            assertNull(BrowserApiPaths.target("PUT",ROOT+route,null),route);
            assertNull(BrowserApiPaths.target("POST",ROOT+route,"privileged=true"),route);
        }
        assertNotNull(BrowserApiPaths.target("PATCH",ROOT+"/maintenance-windows/"+ID,null));
        assertNotNull(BrowserApiPaths.target("DELETE",ROOT+"/alerts/"+ID+"/mute",null));
    }
    @Test void provisioningAndSiteReadsUseExactRoutes() {
        for(String suffix:new String[]{"","/primary"}) {
            assertNotNull(BrowserApiPaths.target("GET",ROOT+"/entities/"+ID+"/management-endpoints"+suffix,null));
            assertNull(BrowserApiPaths.target("POST",ROOT+"/entities/"+ID+"/management-endpoints"+suffix,null));
            assertNull(BrowserApiPaths.target("GET",ROOT+"/entities/"+ID+"/management-endpoints"+suffix+"/credentials",null));
        }
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/entities/"+ID+"/typed-evidence", "family=ICMP&limit=10"));
        assertNull(BrowserApiPaths.target("POST",ROOT+"/entities/"+ID+"/typed-evidence",null));
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/sensors/sensor-1/recurring-assignments/execution-admission",null));
        assertNull(BrowserApiPaths.target("PUT",ROOT+"/sensors/sensor-1/recurring-assignments/execution-admission",null));
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/sensors",null));
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/sensors/sensor-1",null));
        assertNull(BrowserApiPaths.target("PUT",ROOT+"/sensors/sensor-1",null));
        assertNull(BrowserApiPaths.target("POST",ROOT+"/sensors",null));
        assertNotNull(BrowserApiPaths.target("POST",ROOT+"/discovery/"+ID+"/cancel",null));
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/sites",null));
        assertNotNull(BrowserApiPaths.target("GET",ROOT+"/sites/"+ID,null));
        assertNull(BrowserApiPaths.target("POST",ROOT+"/sites",null));
        assertNotNull(BrowserApiPaths.target("POST",ROOT+"/onboarding/candidates/"+ID+":activate",null));
        assertNull(BrowserApiPaths.target("GET",ROOT+"/onboarding/candidates/"+ID+":activate",null));
    }
    @Test void inventoryRequiresItsTenantPermission() {
        var tenant=java.util.UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
        var principal=new com.platform.core.security.authorization.PrincipalContext("operator",com.platform.core.security.authorization.AuthenticationState.AUTHENTICATED,java.util.Set.of(tenant),java.util.Set.of(new com.platform.core.security.authorization.PermissionGrant(tenant,com.platform.core.security.authorization.PlatformPermissions.MONITORING_SCHEDULE_READ,com.platform.core.security.authorization.ResourceScope.tenantWide(com.platform.core.security.authorization.ResourceType.TENANT))));
        var mapper=new AuthorizationRouteMapper();
        assertTrue(mapper.evaluate(principal,"GET",ROOT.substring("/browser".length())+"/sensors").orElseThrow().allowed());
        assertFalse(mapper.evaluate(principal,"POST",ROOT.substring("/browser".length())+"/sensors").orElseThrow().allowed());
        assertFalse(mapper.evaluate(principal,"GET","/api/v1/tenants/018f0e0a-0000-7000-8000-0000000000b1/sensors").orElseThrow().allowed());
    }
    @Test void unknownOrAmbiguousPathsRemainDenied() {
        for(String route:new String[]{"/incidents/"+ID+":destroy","/report-runs/"+ID+"/credentials","/services/../impact","/alerts/%2e%2e","/incidents/not-a-uuid","/alert-policies/"+ID+"/versions/0","/rca/"+ID+":feedback"})
            for(String method:new String[]{"GET","POST","PATCH","DELETE"}) assertNull(BrowserApiPaths.target(method,ROOT+route,null),route);
    }
    @Test void intelligenceRoutesRequireSpecificPermissionsAndTenantScope() {
        var tenant=java.util.UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
        var mapper=new AuthorizationRouteMapper();
        var auth=com.platform.core.security.authorization.AuthenticationState.AUTHENTICATED;
        var scope=com.platform.core.security.authorization.ResourceScope.tenantWide(com.platform.core.security.authorization.ResourceType.TENANT);
        var permissions=java.util.List.of(com.platform.core.security.authorization.PlatformPermissions.HEALTH_READ,
                com.platform.core.security.authorization.PlatformPermissions.POLICY_MANAGE,
                com.platform.core.security.authorization.PlatformPermissions.REPORTS_MANAGE);
        String[] methods={"GET","POST","POST"};
        String[] paths={"/operational-intelligence/status","/operational-intelligence:run","/report-runs/"+ID+"/artifact:revoke"};
        for(int i=0;i<paths.length;i++) {
            var principal=new com.platform.core.security.authorization.PrincipalContext("operator",auth,java.util.Set.of(tenant),
                java.util.Set.of(new com.platform.core.security.authorization.PermissionGrant(tenant,permissions.get(i),scope)));
            assertTrue(mapper.evaluate(principal,methods[i],ROOT.substring(8)+paths[i]).orElseThrow().allowed());
            for(int j=0;j<paths.length;j++) if(i!=j)
                assertFalse(mapper.evaluate(principal,methods[j],ROOT.substring(8)+paths[j]).orElseThrow().allowed());
        }
        assertNull(BrowserApiPaths.target("POST",ROOT+"/operational-intelligence/status",null));
        assertNull(BrowserApiPaths.target("GET",ROOT+"/operational-intelligence:run",null));
        assertNull(BrowserApiPaths.target("POST",ROOT+"/operational-intelligence:destroy",null));
    }
}
