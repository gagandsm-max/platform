package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProvisioningAssignmentInstallerTest {
    final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID();
    final Instant now=Instant.parse("2026-12-08T00:00:00Z");
    OnboardingCandidate candidate(){return new OnboardingCandidate(UUID.randomUUID(),tenant,"DISCOVERY","ref","key",UUID.randomUUID(),"192.0.2.1",entity,"PROVISIONING","NONE",null,null,null,2,now,now);}
    SensorRecurringAssignmentService.AssignmentInput planned(String id,String targetEntity){return new SensorRecurringAssignmentService.AssignmentInput(id,targetEntity,"icmp","LIVENESS","NETWORK_POLL",60000,60000,1,1000,null,"ICMP",null,"{}",null);}
    RecurringAssignment old(String targetEntity){return new RecurringAssignment(tenant,"sensor","old",targetEntity,"icmp","LIVENESS","NETWORK_POLL",60000,60000,1,1000,"","ICMP","{}","original",now);}
    @Test void unrelatedAssignmentsRemainByteEquivalentInputs(){var previous=old(UUID.randomUUID().toString());var result=ProvisioningAssignmentInstaller.merge(candidate(),List.of(previous),List.of(planned("new",entity.toString())));assertEquals(2,result.size());assertEquals(previous.assignmentId(),result.getFirst().assignmentId());assertEquals(previous.protocolParamsJson(),result.getFirst().protocolParamsJson());assertEquals(previous.entityId(),result.getFirst().entityId());}
    @Test void existingEntityAssignmentIsNeverSilentlyOverwritten(){assertThrows(DomainException.class,()->ProvisioningAssignmentInstaller.merge(candidate(),List.of(old(entity.toString())),List.of(planned("new",entity.toString()))));}
    @Test void duplicateOrForeignProfileAssignmentFailsClosed(){for(var plan:List.of(List.of(planned("old",entity.toString())),List.of(planned("new",UUID.randomUUID().toString())),List.of(planned("new",entity.toString()),planned("new",entity.toString()))))assertThrows(DomainException.class,()->ProvisioningAssignmentInstaller.merge(candidate(),List.of(old(UUID.randomUUID().toString())),plan));}
    @Test void staleGenerationDoesNotInvokeMutation(){var recurring=mock(SensorRecurringAssignmentService.class);when(recurring.getAssignments(tenant,"sensor")).thenReturn(new SensorRecurringAssignmentService.AssignmentView(List.of(),3,null,0,null,null));var installer=new ProvisioningAssignmentInstaller(recurring);assertThrows(DomainException.class,()->installer.install(candidate(),new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null),new ProvisioningDevicePreflightService.Verified(2,3,"receipt",now.plusSeconds(30)),List.of(planned("new",entity.toString()))));verify(recurring,never()).replaceAssignments(any(),any(),any(),any());}
    @Test void actualCanonicalServiceGenerationIsVerified(){var recurring=mock(SensorRecurringAssignmentService.class);when(recurring.getAssignments(tenant,"sensor")).thenReturn(new SensorRecurringAssignmentService.AssignmentView(List.of(),2,null,0,null,null));when(recurring.replaceAssignments(eq(tenant),eq("sensor"),eq(2L),any())).thenReturn(new SensorRecurringAssignmentService.AssignmentView(List.of(),2,null,0,null,null));assertThrows(DomainException.class,()->new ProvisioningAssignmentInstaller(recurring).install(candidate(),new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null),new ProvisioningDevicePreflightService.Verified(2,3,"receipt",now.plusSeconds(30)),List.of(planned("new",entity.toString()))));}
}
