package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.List;

/** Calls the real governed installer; capacity authority below remains a discriminating refusal fixture. */
class GovernedRecurringGuardControlTest {
    ProductionProvisioningAuthorityTest fixture;SensorRecurringAssignmentService recurring;ProductionProvisioningAuthority service;
    @BeforeEach void setup(){
        fixture=new ProductionProvisioningAuthorityTest();fixture.setup();recurring=mock(SensorRecurringAssignmentService.class);
        when(recurring.getAssignments(fixture.tenant,"sensor")).thenReturn(view(2));
        when(recurring.replaceAssignments(any(),anyString(),anyLong(),anyList())).thenReturn(view(3));
        service=new ProductionProvisioningAuthority(fixture.profiles,fixture.capacity,fixture.device,new ProvisioningAssignmentInstaller(recurring),fixture.licensing,fixture.probe,fixture.endpoints,fixture.jdbc);
    }
    static SensorRecurringAssignmentService.AssignmentView view(long generation){return new SensorRecurringAssignmentService.AssignmentView(List.of(),generation,"a".repeat(64),0,null,null);}
    @AfterEach void cleanup(){fixture.cleanup();}
    @Test void governedAuthorityMustPassBeforeTheRealInstallerCanReachReplacement(){
        var candidate=fixture.candidate();var reservation=service.inspect(candidate,fixture.selection);service.install(candidate,fixture.selection,reservation);
        var order=inOrder(fixture.licensing,fixture.capacity,recurring);
        order.verify(fixture.licensing).reserve(any(),anyString(),eq("provisioning-activation"));
        order.verify(fixture.capacity).reserve(eq(fixture.tenant),eq(fixture.entity),eq("sensor"),any(),eq("provisioning-activation"));
        order.verify(recurring).getAssignments(fixture.tenant,"sensor");
        order.verify(recurring).replaceAssignments(eq(fixture.tenant),eq("sensor"),eq(2L),argThat(plan->plan.size()==1&&plan.getFirst().entityId().equals(fixture.entity.toString())));
    }
    @Test void staleAuthorityStopsBeforeRecurringMutation(){
        var c=fixture.candidate();var reservation=service.inspect(c,fixture.selection);
        when(fixture.profiles.lockedProfile(fixture.tenant,fixture.profileId,1)).thenReturn(fixture.profile("stale-profile"));
        assertEquals("PREFLIGHT_PROFILE_CHANGED",assertThrows(DomainException.class,()->service.install(c,fixture.selection,reservation)).getCode());verifyNoInteractions(recurring);
    }
    @Test void scopeRefusalStopsBeforeTheRealInstallerOrItsRepositoryCanBeReached(){
        var c=fixture.candidate();var reservation=service.inspect(c,fixture.selection);
        when(fixture.capacity.reserve(any(),any(),anyString(),any(),anyString())).thenThrow(new DomainException("SCOPE_NOT_AUTHORIZED","mismatched AdmissionScope fixture"));
        assertEquals("SCOPE_NOT_AUTHORIZED",assertThrows(DomainException.class,()->service.install(c,fixture.selection,reservation)).getCode());verifyNoInteractions(recurring);
    }
}
