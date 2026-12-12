package com.platform.core.api;

import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.*;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OnboardingControllerTest {
    private final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
    private OnboardingService service;private OnboardingController controller;
    @BeforeEach void setup() {service=mock(OnboardingService.class);controller=new OnboardingController(service);authenticate(tenant,false);}
    @AfterEach void clear() {SecurityContextHolder.clearContext();}
    private void authenticate(UUID scope,boolean admin) {
        Set<PermissionGrant> grants=admin ? Set.of(new PermissionGrant(scope,PlatformPermissions.EXCLUSION_REOPEN,ResourceScope.tenantWide(ResourceType.TENANT))) : Set.of();
        var principal=new PrincipalContext("reviewer",AuthenticationState.AUTHENTICATED,Set.of(scope),grants);
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(ResolvedAuthenticatedIdentity.current(new PlatformSubject(UUID.randomUUID()),
            new AuthenticatedExternalIdentity(IdentityProviderType.OIDC,new ProviderInstanceId("platform-oidc"),new ExternalSubject("reviewer"),
            Instant.now(),AuthenticationAssurance.withoutVerifiedMfa(),Instant.parse("2099-01-01T00:00:00Z")),Instant.now()),principal));
    }
    @Test void detailReturnsQuotedRevisionETag() {
        Instant now=Instant.now();
        when(service.get(tenant,id)).thenReturn(new OnboardingCandidate(id,tenant,"NETWORK_DISCOVERY","source","key",id,"10.0.0.1",null,"PENDING_APPROVAL","NONE","router",null,null,7,now,now));
        assertEquals("\"7\"",controller.get(tenant,id).getHeaders().getETag());
    }
    @Test void ifMatchMustExactlyAgreeWithExpectedRevision() {
        for (String match:new String[]{"1","W/\"1\"","\"2\"","*"})
            assertThrows(DomainException.class,()->controller.decide(tenant,id,new DecideRequest("APPROVE",1,"Reviewed",null),"key",match));
        verifyNoInteractions(service);
    }
    @Test void decisionUsesAuthenticatedActorAndPreservesIdempotencyKey() {
        var request=new DecideRequest("APPROVE",1,"Reviewed",null);
        controller.decide(tenant,id,request,"exact-key","\"1\"");
        verify(service).decide(tenant,id,request,"exact-key","reviewer");
    }
    @Test void reopenRequiresSeparateAdministrativePermission() {
        var error=assertThrows(DomainException.class,()->controller.decide(tenant,id,new DecideRequest("REOPEN",1,"Authorized reversal",null),"key","\"1\""));
        assertEquals("SCOPE_NOT_AUTHORIZED",error.getCode());verifyNoInteractions(service);
    }
    @Test void crossTenantAdministrativeGrantCannotReopen() {
        authenticate(UUID.randomUUID(),true);
        assertThrows(DomainException.class,()->controller.decide(tenant,id,new DecideRequest("REOPEN",1,"Authorized reversal",null),"key","\"1\""));
        verifyNoInteractions(service);
    }
    @Test void authorizedReopenReachesGovernedDecisionService() {
        authenticate(tenant,true);var request=new DecideRequest("REOPEN",1,"Authorized reversal",null);
        controller.decide(tenant,id,request,"key","\"1\"");
        verify(service).decide(tenant,id,request,"key","reviewer");
    }
    @Test void activationRequiresIndependentProfileAssignmentAuthority() {
        var provisioning=mock(com.platform.core.domain.onboarding.ProvisioningPreflightService.class);
        var controller=new OnboardingController(service,provisioning,null);
        var input=new com.platform.core.domain.onboarding.ProvisioningPreflightService.Request(1,"Reviewed",
                new com.platform.core.domain.onboarding.ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null));
        // The authenticated onboarding reviewer alone cannot assign monitoring profiles.
        var principal=new PrincipalContext("reviewer",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of(
                new PermissionGrant(tenant,PlatformPermissions.ONBOARDING_REVIEW,ResourceScope.tenantWide(ResourceType.TENANT))));
        var identity=ResolvedAuthenticatedIdentity.current(new PlatformSubject(UUID.randomUUID()),
                new AuthenticatedExternalIdentity(IdentityProviderType.OIDC,new ProviderInstanceId("platform-oidc"),new ExternalSubject("reviewer"),
                Instant.now(),AuthenticationAssurance.withoutVerifiedMfa(),Instant.parse("2099-01-01T00:00:00Z")),Instant.now());
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(identity,principal));
        assertEquals("SCOPE_NOT_AUTHORIZED",assertThrows(DomainException.class,()->controller.activate(tenant,id,input,"key","\"1\"")).getCode());
        verifyNoInteractions(provisioning);
    }

}
