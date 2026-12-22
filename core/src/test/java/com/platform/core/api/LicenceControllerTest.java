package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.*;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.*;
import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class LicenceControllerTest {
    final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID();
    final String version="a".repeat(64);
    final LicenceLifecycleService lifecycle=mock(LicenceLifecycleService.class);
    final LicenceController controller=new LicenceController(lifecycle);
    final EntitlementAdmissionService.LicenceView view=new EntitlementAdmissionService.LicenceView(tenant,"LICENCE_MISSING",version,null,null,false,false,List.of(),0,"LICENCE_MISSING");
    @AfterEach void clear(){SecurityContextHolder.clearContext();}
    void authenticate(UUID scope,Permission... permissions){
        var grants=new HashSet<PermissionGrant>();for(var permission:permissions)grants.add(new PermissionGrant(scope,permission,ResourceScope.tenantWide(ResourceType.TENANT)));
        var principal=new PrincipalContext("canonical-actor",AuthenticationState.AUTHENTICATED,Set.of(scope),grants);
        var identity=ResolvedAuthenticatedIdentity.current(new PlatformSubject(UUID.randomUUID()),new AuthenticatedExternalIdentity(IdentityProviderType.OIDC,new ProviderInstanceId("platform-oidc"),new ExternalSubject("external"),Instant.now(),AuthenticationAssurance.withoutVerifiedMfa(),Instant.parse("2099-01-01T00:00:00Z")),Instant.now());
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(identity,principal));
    }
    @Test void readRequiresOwnTenantPermissionAndReturnsOpaqueVersionWithoutCaching(){
        authenticate(tenant,PlatformPermissions.LICENCE_READ);when(lifecycle.get(tenant)).thenReturn(view);
        var result=controller.get(tenant);assertEquals("\""+version+"\"",result.getHeaders().getETag());assertEquals("no-store",result.getHeaders().getCacheControl());assertEquals(view,result.getBody());
    }
    @Test void foreignGrantCannotReadOrImport(){
        authenticate(UUID.randomUUID(),PlatformPermissions.LICENCE_READ,PlatformPermissions.LICENCE_MANAGE);
        assertThrows(DomainException.class,()->controller.get(tenant));assertThrows(DomainException.class,()->controller.load(tenant,new LicenceController.Load("signed"),"\""+version+"\""));verifyNoInteractions(lifecycle);
    }
    @Test void importBindsAuthenticatedActorAndExactIfMatch(){
        authenticate(tenant,PlatformPermissions.LICENCE_MANAGE);when(lifecycle.load(tenant,"signed",version,"canonical-actor")).thenReturn(view);
        controller.load(tenant,new LicenceController.Load("signed"),"\""+version+"\"");verify(lifecycle).load(tenant,"signed",version,"canonical-actor");
    }
    @Test void weakUnquotedAndWildcardVersionsAreRejectedBeforeImport(){
        authenticate(tenant,PlatformPermissions.LICENCE_MANAGE);
        for(String match:Arrays.asList(null,"*",version,"W/\""+version+"\""))assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->controller.load(tenant,new LicenceController.Load("signed"),match)).getCode());verifyNoInteractions(lifecycle);
    }
    @Test void reconciliationRequiresBothLicenceAndAssignmentAuthority(){
        authenticate(tenant,PlatformPermissions.LICENCE_MANAGE);
        assertThrows(DomainException.class,()->controller.reconcile(tenant,new LicenceController.Reconcile(entity,"Reviewed"),"\""+version+"\"","key"));verifyNoInteractions(lifecycle);
    }
    @Test void explicitReconciliationPreservesActorReasonEntityAndKey(){
        authenticate(tenant,PlatformPermissions.LICENCE_MANAGE,PlatformPermissions.PROFILE_ASSIGN);
        when(lifecycle.reconcile(tenant,entity,version,"key","canonical-actor","Reviewed")).thenReturn(view);
        controller.reconcile(tenant,new LicenceController.Reconcile(entity,"Reviewed"),"\""+version+"\"","key");verify(lifecycle).reconcile(tenant,entity,version,"key","canonical-actor","Reviewed");
    }
}
