package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.security.authorization.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BulkOnboardingServiceTest {
    final UUID tenant=UUID.randomUUID(),candidate=UUID.randomUUID();
    final OnboardingService onboarding=mock(OnboardingService.class);
    final ProvisioningPreflightService provisioning=mock(ProvisioningPreflightService.class);
    final CredentialProfileService credentials=mock(CredentialProfileService.class);
    final BulkOnboardingService service=new BulkOnboardingService(mock(NamedParameterJdbcTemplate.class),new ObjectMapper(),onboarding,provisioning,credentials,mock(PlatformTransactionManager.class));
    PrincipalContext actor(UUID scope,Permission...permissions){return new PrincipalContext("reviewer",AuthenticationState.AUTHENTICATED,Set.of(scope),Arrays.stream(permissions).map(p->new PermissionGrant(scope,p,ResourceScope.tenantWide(ResourceType.TENANT))).toList());}
    BulkOnboardingService.Item decision(String operation){return new BulkOnboardingService.Item(candidate,"DECIDE",new DecideRequest(operation,2,null,null),null);}
    BulkOnboardingService.Item activation(){return new BulkOnboardingService.Item(candidate,"ACTIVATE",null,new ProvisioningPreflightService.Request(3,"Reason",new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",UUID.randomUUID().toString())));}
    @Test void commonReasonIsNormalizedAndExplicitOverridePreserved(){var normalized=BulkOnboardingService.normalize(new BulkOnboardingService.Input("Common review",List.of(decision("APPROVE"))));assertEquals("Common review",normalized.items().getFirst().decision().reason());var override=new BulkOnboardingService.Item(candidate,"DECIDE",new DecideRequest("REJECT",2,"Specific reason",null),null);assertEquals("Specific reason",BulkOnboardingService.normalize(new BulkOnboardingService.Input("Common review",List.of(override))).items().getFirst().decision().reason());}
    @Test void boundUsesExistingTechnicalPageLimitAndRejectsEmptyOrOversizedBatches(){assertEquals(com.platform.core.api.PageResult.MAX_LIMIT,BulkOnboardingService.MAX_ITEMS);assertThrows(DomainException.class,()->BulkOnboardingService.normalize(new BulkOnboardingService.Input("Review",List.of())));var items=new ArrayList<BulkOnboardingService.Item>();for(int i=0;i<=BulkOnboardingService.MAX_ITEMS;i++)items.add(new BulkOnboardingService.Item(UUID.randomUUID(),"DECIDE",new DecideRequest("APPROVE",1,"Review",null),null));assertThrows(DomainException.class,()->BulkOnboardingService.normalize(new BulkOnboardingService.Input("Review",items)));}
    @Test void duplicateCandidateOperationAndAmbiguousPayloadAreRejected(){assertThrows(DomainException.class,()->BulkOnboardingService.normalize(new BulkOnboardingService.Input("Review",List.of(decision("APPROVE"),decision("APPROVE")))));var invalid=new BulkOnboardingService.Item(candidate,"DECIDE",decision("APPROVE").decision(),activation().activation());assertThrows(DomainException.class,()->BulkOnboardingService.normalize(new BulkOnboardingService.Input("Review",List.of(invalid))));}
    @Test void explicitApproveAndLaterActivationMayPreserveSeparateExpectedRevisions(){var normalized=BulkOnboardingService.normalize(new BulkOnboardingService.Input("Review",List.of(decision("APPROVE"),activation())));assertEquals(2,normalized.items().getFirst().decision().expectedRevision());assertEquals(3,normalized.items().getLast().activation().expectedRevision());}
    @Test void secretReasonCannotEnterDurableBulkPayload(){assertEquals("SECRET_MATERIAL_PROHIBITED",assertThrows(DomainException.class,()->BulkOnboardingService.normalize(new BulkOnboardingService.Input("password=canary",List.of(decision("APPROVE"))))).getCode());}
    @Test void everyDecisionRequiresCurrentTenantScopedReviewAuthority(){assertEquals("SCOPE_NOT_AUTHORIZED",assertThrows(DomainException.class,()->service.executeItem(tenant,decision("APPROVE"),"key",actor(tenant))).getCode());verifyNoInteractions(onboarding,provisioning,credentials);}
    @Test void anotherTenantGrantCannotAuthorizeBulkItem(){assertThrows(DomainException.class,()->service.executeItem(tenant,decision("APPROVE"),"key",actor(UUID.randomUUID(),PlatformPermissions.ONBOARDING_REVIEW)));verifyNoInteractions(onboarding,provisioning,credentials);}
    @Test void reopenRequiresIndependentAdministrativeAuthority(){assertThrows(DomainException.class,()->service.executeItem(tenant,decision("REOPEN"),"key",actor(tenant,PlatformPermissions.ONBOARDING_REVIEW)));verifyNoInteractions(onboarding);}
    @Test void approvedDecisionDelegatesExactExistingAuthorityAndActor(){var item=decision("APPROVE");service.executeItem(tenant,item,"derived-key",actor(tenant,PlatformPermissions.ONBOARDING_REVIEW));verify(onboarding).decide(tenant,candidate,item.decision(),"derived-key","reviewer");}
    @Test void activationRequiresProfileAssignmentBeforeCredentialOrProvisioningWork(){assertThrows(DomainException.class,()->service.executeItem(tenant,activation(),"key",actor(tenant,PlatformPermissions.ONBOARDING_REVIEW)));verifyNoInteractions(credentials,provisioning);}
    @Test void credentialAuthorizationFailurePreventsActualActivation(){var item=activation();doThrow(new DomainException("CREDENTIAL_ACCESS_DENIED","private message")).when(credentials).authorizeReferenceForUse(any(),eq(tenant),eq(item.activation().selection().credentialProfileRef()));assertThrows(DomainException.class,()->service.executeItem(tenant,item,"key",actor(tenant,PlatformPermissions.ONBOARDING_REVIEW,PlatformPermissions.PROFILE_ASSIGN)));verifyNoInteractions(provisioning);}
    @Test void authorizedActivationUsesCanonicalCredentialAndProvisioningServices(){var item=activation();var principal=actor(tenant,PlatformPermissions.ONBOARDING_REVIEW,PlatformPermissions.PROFILE_ASSIGN);service.executeItem(tenant,item,"key",principal);var ordered=inOrder(credentials,provisioning);ordered.verify(credentials).authorizeReferenceForUse(principal,tenant,item.activation().selection().credentialProfileRef());ordered.verify(provisioning).activate(tenant,candidate,item.activation(),"key","reviewer");}
}
