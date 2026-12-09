package com.platform.core.domain.onboarding;

import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.*;
import com.platform.core.persistence.OnboardingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OnboardingServiceTest {
    private final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
    private OnboardingRepository repository;
    private EntityService entities;
    private EntityManagementEndpointService endpoints;
    private OnboardingService service;
    @BeforeEach void setup() {
        repository=mock(OnboardingRepository.class);entities=mock(EntityService.class);endpoints=mock(EntityManagementEndpointService.class);
        service=new OnboardingService(repository,entities,endpoints);
        when(repository.find(eq(tenant),eq(id),anyBoolean())).thenReturn(Optional.of(candidate("PENDING_APPROVAL","NONE",1)));
        when(repository.findDecision(any(),anyString())).thenReturn(Optional.empty());
        when(entities.create(any(),anyString(),anyString(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any()))
            .thenAnswer(call -> new Entity(UUID.randomUUID(),call.getArgument(0),call.getArgument(1),call.getArgument(2),null,
                call.getArgument(4),call.getArgument(5),call.getArgument(6),call.getArgument(7),null,null,null,
                Instant.now(),Instant.now(),call.getArgument(11),Instant.now(),Instant.now()));
    }
    private OnboardingCandidate candidate(String state,String conflict,long version) {
        return new OnboardingCandidate(id,tenant,"NETWORK_DISCOVERY","site:none|address:10.0.0.1","key",UUID.randomUUID(),
            "10.0.0.1",null,state,conflict,"router",null,null,version,Instant.now(),Instant.now());
    }
    @Test void secretBearingDecisionReasonsAreRejectedBeforeRepositoryAccess() {
        for (String reason : java.util.List.of("password=not-a-real-password", "community=fixture-only",
                "secret=fixture-only", "private_key fixture", "auth_pass fixture", "priv_pass fixture",
                "api_key fixture", "token=fixture-only")) {
            DomainException error=assertThrows(DomainException.class,()->service.decide(tenant,id,
                new DecideRequest("REJECT",1,reason,null),"key","operator"),reason);
            assertEquals("SECRET_MATERIAL_PROHIBITED",error.getCode());
        }
        verifyNoInteractions(repository,entities,endpoints);
    }
    @Test void everyDecisionPathRejectsSecretBearingAuditReason() {
        for (String decision : java.util.List.of("APPROVE","REJECT","EXCLUDE","UNMANAGED","REOPEN")) {
            DomainException error=assertThrows(DomainException.class,()->service.decide(tenant,id,
                new DecideRequest(decision,1,"PASSWORD = fixture-only",null),"key","operator"),decision);
            assertEquals("SECRET_MATERIAL_PROHIBITED",error.getCode());
        }
        verifyNoInteractions(repository,entities,endpoints);
    }
    @Test void ordinaryCredentialWorkflowReasonIsPreservedExactlyInAudit() {
        String reason="Credential profile reviewed through the approved workflow";
        var result=service.decide(tenant,id,new DecideRequest("REJECT",1,reason,null),"key","operator");
        assertEquals("REJECTED",result.lifecycleState());
        verify(repository).appendDecision(any(),eq(result),eq("operator"),eq(reason),eq("key"),anyString());
        verifyNoInteractions(entities,endpoints);
    }
    @Test void approvalCreatesRealInventoryAndEndpointWithoutActivatingMonitoring() {
        var result=service.decide(tenant,id,new DecideRequest("APPROVE",1,"Verified discovery evidence","Branch Router"),"key","operator");
        assertEquals("PROVISIONING",result.lifecycleState());assertEquals("PENDING_PREFLIGHT",result.provisioningStatus());
        var order=inOrder(repository);order.verify(repository).lockTenant(tenant);order.verify(repository).find(tenant,id,true);
        assertNotNull(result.entityId());
        verify(entities).create(eq(tenant),eq("NETWORK_DEVICE"),eq("Branch Router"),isNull(),eq("router"),
            eq(LifecycleState.DISCOVERED),isNull(),eq("NORMAL"),isNull(),isNull(),isNull(),eq("operator"),
            argThat(identifiers->identifiers.size()==1 && identifiers.getFirst().namespace().equals("NETWORK_DISCOVERY")));
        verify(endpoints).createFromApprovedSource(tenant,result.entityId(),ManagementEndpointAddressType.IPV4,"10.0.0.1",ManagementEndpointSource.DISCOVERY,true);
        verify(repository).appendDecision(any(),eq(result),eq("operator"),eq("Verified discovery evidence"),eq("key"),anyString());
    }
    @Test void staleRevisionCannotCreateInventoryOrAuditDecision() {
        DomainException error=assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("APPROVE",2,"Reviewed",null),"key","operator"));
        assertEquals("STALE_VERSION",error.getCode());verifyNoInteractions(entities,endpoints);verify(repository,never()).appendDecision(any(),any(),any(),any(),any(),any());
    }
    @Test void crossTenantCandidateIsNotVisible() {
        UUID other=UUID.randomUUID();when(repository.find(other,id,false)).thenReturn(Optional.empty());
        assertEquals("RESOURCE_NOT_FOUND",assertThrows(DomainException.class,()->service.get(other,id)).getCode());
    }
    @Test void excludeIsDurableDecisionAndDoesNotProvision() {
        var result=service.decide(tenant,id,new DecideRequest("EXCLUDE",1,"Do not manage this device",null),"exclude","operator");
        assertEquals("EXCLUDED",result.lifecycleState());assertNull(result.entityId());verifyNoInteractions(entities,endpoints);
        verify(repository).updateDecision(any(),eq("EXCLUDED"),isNull(),isNull());
    }
    @Test void conflictBlocksApprovalBeforeAnyInventoryWrite() {
        when(repository.find(tenant,id,true)).thenReturn(Optional.of(candidate("PENDING_APPROVAL","SECURITY_HOLD",1)));
        assertEquals("IDENTITY_CONFLICT_REVIEW_REQUIRED",assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("APPROVE",1,"Reviewed",null),"key","operator")).getCode());
        verifyNoInteractions(entities,endpoints);
    }
    @Test void missingActorKeyOrReasonCannotBeAuditedAsDecision() {
        assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("REJECT",1,"Reviewed",null),null,"operator"));
        assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("REJECT",1,"Reviewed",null),"key",null));
        assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("REJECT",1,"",null),"key","operator"));
        verify(repository,never()).updateDecision(any(),any(),any(),any());
    }
    @Test void replayReturnsOriginalOutcomeEvenAfterRevisionChanged() {
        var first=service.decide(tenant,id,new DecideRequest("REJECT",1,"Reviewed",null),"key","operator");
        var hash=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(repository).appendDecision(any(),eq(first),any(),any(),eq("key"),hash.capture());
        when(repository.find(tenant,id,true)).thenReturn(Optional.of(candidate("REJECTED","NONE",2)));
        when(repository.findDecision(tenant,"key")).thenReturn(Optional.of(new OnboardingRepository.SavedDecision(hash.getValue(),first)));
        assertEquals(first,service.decide(tenant,id,new DecideRequest("REJECT",1,"Reviewed",null),"key","operator"));
        verify(repository,times(1)).updateDecision(any(),any(),any(),any());
    }
    @Test void reusedKeyWithChangedInputFailsClosed() {
        var existing=new DecisionResult(UUID.randomUUID(),id,"EXCLUDE",2,"EXCLUDED",null,"NOT_REQUESTED");
        when(repository.findDecision(tenant,"key")).thenReturn(Optional.of(new OnboardingRepository.SavedDecision("different",existing)));
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(DomainException.class,()->service.decide(tenant,id,new DecideRequest("APPROVE",1,"Reviewed",null),"key","operator")).getCode());
        verifyNoInteractions(entities,endpoints);
    }
    @Test void pageBoundsFailBeforeRepositoryAccess() {
        assertThrows(DomainException.class,()->service.list(tenant,null,0,50));
        assertThrows(DomainException.class,()->service.list(tenant,null,1,201));
        assertThrows(DomainException.class,()->service.list(tenant,"TYPO",1,50));
        verify(repository,never()).list(any(),any(),anyInt(),anyInt());
    }
}
