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

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OperationalIntelligenceAuthorizationTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER_TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ID_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    @Test
    void alertMutationsRequireGranularPermissionsAndRejectUnmappedCollectionPost() {
        String base = "/api/v1/tenants/" + TENANT + "/alerts";
        PrincipalContext ackOnly = principal(TENANT, PlatformPermissions.ALERTS_ACK);
        PrincipalContext closeOnly = principal(TENANT, PlatformPermissions.ALERTS_CLOSE);
        PrincipalContext readOnly = principal(TENANT, PlatformPermissions.ALERTS_READ);
        // Unmapped POST /alerts must remain denied even when caller holds ALERTS_ACK
        assertDenied(ackOnly, "POST", base);
        assertDenied(readOnly, "POST", base + ":bulk-action");
        assertAllowed(ackOnly, "POST", base + "/" + ID_1 + ":acknowledge");
        assertAllowed(ackOnly, "POST", base + ":bulk-action");
        assertAllowed(closeOnly, "POST", base + ":bulk-action");
        assertDenied(ackOnly, "POST", base + "/" + ID_1 + ":assign");
        assertDenied(ackOnly, "POST", base + "/" + ID_1 + ":close");
        assertDenied(ackOnly, "POST", base + "/" + ID_1 + ":mute");

        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_ASSIGN), "POST", base + "/" + ID_1 + ":assign");
        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_NOTE), "POST", base + "/" + ID_1 + ":note");
        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_CLOSE), "POST", base + "/" + ID_1 + ":resolve");
        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_CLOSE), "POST", base + "/" + ID_1 + ":close");
        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_MUTE), "POST", base + "/" + ID_1 + ":mute");
        assertAllowed(principal(TENANT, PlatformPermissions.ALERTS_MUTE), "DELETE", base + "/" + ID_1 + "/mute");
    }

    @Test
    void policyMaintenanceSuppressionIncidentAndRcaPermissionsAreStrictlySeparated() {
        String root = "/api/v1/tenants/" + TENANT;
        PrincipalContext policyReader = principal(TENANT, PlatformPermissions.POLICY_READ);
        PrincipalContext policyMgr = principal(TENANT, PlatformPermissions.POLICY_MANAGE);
        assertAllowed(policyReader, "GET", root + "/alert-policies");
        assertDenied(policyReader, "POST", root + "/alert-policies:evaluate");
        assertAllowed(policyMgr, "POST", root + "/alert-policies:evaluate");
        assertAllowed(policyReader, "GET", root + "/suppression-rules");
        assertDenied(policyReader, "POST", root + "/suppression-rules");
        assertAllowed(policyMgr, "POST", root + "/suppression-rules");

        PrincipalContext mntMgr = principal(TENANT, PlatformPermissions.MAINTENANCE_MANAGE);
        assertAllowed(mntMgr, "POST", root + "/maintenance-windows");
        assertAllowed(mntMgr, "PATCH", root + "/maintenance-windows/" + ID_1);
        assertAllowed(mntMgr, "POST", root + "/maintenance-windows:preview");
        assertDenied(policyMgr, "PATCH", root + "/maintenance-windows/" + ID_1);

        PrincipalContext incReader = principal(TENANT, PlatformPermissions.INCIDENTS_READ);
        PrincipalContext incMgr = principal(TENANT, PlatformPermissions.INCIDENTS_MANAGE);
        PrincipalContext incReopen = principal(TENANT, PlatformPermissions.INCIDENTS_REOPEN);
        assertAllowed(incReader, "GET", root + "/incidents/" + ID_1);
        assertDenied(incReader, "POST", root + "/incidents:correlate");
        assertAllowed(incMgr, "POST", root + "/incidents:correlate");
        assertDenied(incMgr, "POST", root + "/incidents/" + ID_1 + ":reopen");
        assertAllowed(incReopen, "POST", root + "/incidents/" + ID_1 + ":reopen");

        PrincipalContext rcaViewer = principal(TENANT, PlatformPermissions.RCA_VIEW);
        PrincipalContext rcaFeedback = principal(TENANT, PlatformPermissions.RCA_FEEDBACK);
        assertAllowed(rcaViewer, "GET", root + "/incidents/" + ID_1 + "/rca");
        assertDenied(rcaViewer, "POST", root + "/incidents/" + ID_1 + "/rca:evaluate");
        assertAllowed(rcaFeedback, "POST", root + "/incidents/" + ID_1 + "/rca:evaluate");
        assertAllowed(incMgr, "POST", root + "/incidents/" + ID_1 + "/rca:evaluate");
        assertDenied(rcaViewer, "POST", root + "/rca/" + ID_1 + ":rerun");
        assertAllowed(rcaFeedback, "POST", root + "/rca/" + ID_1 + ":rerun");
        assertAllowed(rcaFeedback, "POST", root + "/rca/" + ID_1 + "/revisions/1:feedback");
    }

    @Test
    void reportingPermissionsSeparateManageRunDownloadAndEnforceTenantBoundary() {
        String root = "/api/v1/tenants/" + TENANT;
        PrincipalContext mgr = principal(TENANT, PlatformPermissions.REPORTS_MANAGE);
        PrincipalContext runner = principal(TENANT, PlatformPermissions.REPORTS_RUN);
        PrincipalContext downloader = principal(TENANT, PlatformPermissions.REPORTS_DOWNLOAD);

        assertAllowed(mgr, "POST", root + "/report-definitions");
        assertAllowed(mgr, "GET", root + "/report-definitions");
        assertAllowed(mgr, "PATCH", root + "/report-definitions/" + ID_1);
        assertAllowed(mgr, "POST", root + "/report-obligations/" + ID_1 + ":pause");
        assertAllowed(mgr, "POST", root + "/report-runs/" + ID_1 + "/artifact:revoke");
        assertDenied(runner, "POST", root + "/report-definitions");
        assertDenied(runner, "POST", root + "/report-runs/" + ID_1 + "/artifact:revoke");

        assertAllowed(runner, "GET", root + "/report-definitions");
        assertAllowed(runner, "POST", root + "/report-runs");
        assertAllowed(runner, "GET", root + "/report-runs/" + ID_1);
        assertDenied(runner, "GET", root + "/report-runs/" + ID_1 + "/artifact");

        assertAllowed(downloader, "GET", root + "/report-runs/" + ID_1);
        assertAllowed(downloader, "GET", root + "/report-runs/" + ID_1 + "/artifact");
        assertDenied(downloader, "POST", root + "/report-runs");
        assertDenied(downloader, "GET", "/api/v1/tenants/" + OTHER_TENANT + "/report-runs/" + ID_1 + "/artifact");

        // Pipeline status, value-summary & run trigger authorization + flight-recorder & topology deactivation
        assertAllowed(principal(TENANT, PlatformPermissions.HEALTH_READ), "GET", root + "/operational-intelligence/status");
        assertAllowed(principal(TENANT, PlatformPermissions.HEALTH_READ), "GET", root + "/operational-intelligence/value-summary");
        assertDenied(principal(TENANT, PlatformPermissions.ALERTS_READ), "GET", root + "/operational-intelligence/status");
        assertDenied(principal(TENANT, PlatformPermissions.ALERTS_READ), "GET", root + "/operational-intelligence/value-summary");
        assertDenied(principal(TENANT, PlatformPermissions.HEALTH_READ), "GET", "/api/v1/tenants/" + OTHER_TENANT + "/operational-intelligence/status");
        assertAllowed(principal(TENANT, PlatformPermissions.POLICY_MANAGE), "POST", root + "/operational-intelligence:run");
        assertDenied(principal(TENANT, PlatformPermissions.POLICY_READ), "POST", root + "/operational-intelligence:run");

        assertAllowed(principal(TENANT, PlatformPermissions.INCIDENTS_READ), "GET", root + "/incidents/" + ID_1 + "/flight-recorder");
        assertDenied(principal(TENANT, PlatformPermissions.HEALTH_READ), "GET", root + "/incidents/" + ID_1 + "/flight-recorder");
        assertAllowed(principal(TENANT, PlatformPermissions.INCIDENTS_MANAGE), "POST", root + "/incidents/" + ID_1 + "/flight-recorder:pin");
        assertDenied(principal(TENANT, PlatformPermissions.INCIDENTS_READ), "POST", root + "/incidents/" + ID_1 + "/flight-recorder:pin");
        assertAllowed(principal(TENANT, PlatformPermissions.TOPOLOGY_READ), "GET", root + "/services");
        assertAllowed(principal(TENANT, PlatformPermissions.TOPOLOGY_READ), "GET", root + "/services/" + ID_1);
        assertAllowed(principal(TENANT, PlatformPermissions.ENTITY_UPDATE), "POST", root + "/topology/edges/" + ID_1 + ":deactivate");
        assertDenied(principal(TENANT, PlatformPermissions.TOPOLOGY_READ), "POST", root + "/topology/edges/" + ID_1 + ":deactivate");
    }

    private static PrincipalContext principal(UUID tenantScope, Permission... permissions) {
        Set<PermissionGrant> grants = new java.util.HashSet<>();
        for (Permission p : permissions) {
            grants.add(new PermissionGrant(tenantScope, p, ResourceScope.tenantWide(
                    com.platform.core.security.authorization.PermissionResourceBindings.requiredResourceType(p))));
        }
        return new PrincipalContext("subject", AuthenticationState.AUTHENTICATED, Set.of(tenantScope), grants);
    }

    private void assertAllowed(PrincipalContext principal, String method, String path) {
        Optional<AuthorizationDecision> decision = mapper.evaluate(principal, method, path);
        assertTrue(decision.isPresent() && decision.get().allowed(),
                () -> "Expected ALLOW for " + method + " " + path);
    }

    private void assertDenied(PrincipalContext principal, String method, String path) {
        Optional<AuthorizationDecision> decision = mapper.evaluate(principal, method, path);
        assertTrue(decision.isPresent());
        assertFalse(decision.get().allowed(), () -> "Expected DENY for " + method + " " + path);
    }
}
