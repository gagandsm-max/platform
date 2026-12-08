package com.platform.core.api;
import org.junit.jupiter.api.Test;
import com.platform.core.domain.DomainException;
import com.platform.core.security.authorization.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class AlertBulkAuthorizationTest {
    private final UUID tenant=UUID.randomUUID();
    private PrincipalContext principal(Permission permission) {
        return new PrincipalContext("operator",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of(new PermissionGrant(tenant,permission,ResourceScope.tenantWide(ResourceType.TENANT))));
    }
    @Test void acknowledgmentCannotAuthorizeBulkClosureOrAssignment() {
        var principal=principal(PlatformPermissions.ALERTS_ACK);
        assertDoesNotThrow(()->AlertBulkAuthorization.require(principal,tenant,"ACKNOWLEDGE"));
        for(String action:List.of("CLOSE","RESOLVE","ASSIGN"))assertThrows(DomainException.class,()->AlertBulkAuthorization.require(principal,tenant,action));
    }
    @Test void exactActionPermissionAndTenantAreRequired() {
        var principal=principal(PlatformPermissions.ALERTS_CLOSE);
        assertDoesNotThrow(()->AlertBulkAuthorization.require(principal,tenant,"RESOLVE"));
        assertThrows(DomainException.class,()->AlertBulkAuthorization.require(principal,UUID.randomUUID(),"CLOSE"));
        assertThrows(DomainException.class,()->AlertBulkAuthorization.require(principal,tenant,"MUTE"));
    }
    @Test void noteAndUnmuteUseTheirExactActionPermission() {
        assertDoesNotThrow(()->AlertBulkAuthorization.require(principal(PlatformPermissions.ALERTS_NOTE),tenant,"NOTE"));
        assertDoesNotThrow(()->AlertBulkAuthorization.require(principal(PlatformPermissions.ALERTS_MUTE),tenant,"UNMUTE"));
        assertThrows(DomainException.class,()->AlertBulkAuthorization.require(principal(PlatformPermissions.ALERTS_NOTE),tenant,"UNMUTE"));
        assertThrows(DomainException.class,()->AlertBulkAuthorization.require(principal(PlatformPermissions.ALERTS_ACK),tenant,"NOTE"));
    }
}
