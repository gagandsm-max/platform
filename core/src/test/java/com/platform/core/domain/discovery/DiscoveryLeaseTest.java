package com.platform.core.domain.discovery;
import com.platform.core.persistence.DiscoveryRepository;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class DiscoveryLeaseTest {
 @Test void expiredRunningAssignmentRejectsResultsBeforeEvidenceMutation(){
  var repository=mock(DiscoveryRepository.class);var service=new DiscoveryService(repository,mock(TenantService.class));
  UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();var req=request(tenant,id);
  when(repository.findAssignedForUpdate("s",id)).thenReturn(Optional.of(new DiscoveryRepository.AssignedRequest(req,1,Instant.now().minusSeconds(1))));
  assertEquals("DISCOVERY_LEASE_EXPIRED",assertThrows(DomainException.class,()->service.ingestResultsFromSensor("s",id,1,List.of(),"COMPLETED",null)).getCode());
  verify(repository,never()).recordEvidence(any(),any(),any());
 }
 @Test void missingLeaseIsNotLegacyAuthority(){
  var repository=mock(DiscoveryRepository.class);var service=new DiscoveryService(repository,mock(TenantService.class));UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
  when(repository.findAssignedForUpdate("s",id)).thenReturn(Optional.of(new DiscoveryRepository.AssignedRequest(request(tenant,id),1,null)));
  assertEquals("DISCOVERY_LEASE_EXPIRED",assertThrows(DomainException.class,()->service.ingestResultsFromSensor("s",id,1,List.of(),"COMPLETED",null)).getCode());
 }
 @Test void changedTerminalSubmissionDoesNotBecomeSuccessfulReplay(){
  var repository=mock(DiscoveryRepository.class);var service=new DiscoveryService(repository,mock(TenantService.class));UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();var running=request(tenant,id);
  var completed=new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.COMPLETED,"corr",null,null,null,"s",List.of(DiscoveryMethod.ICMP),null,161,3000,2,"actor",Instant.now(),Instant.now(),Instant.now(),Map.of(),null);
  when(repository.findAssignedForUpdate("s",id)).thenReturn(Optional.of(new DiscoveryRepository.AssignedRequest(completed,1,Instant.now().minusSeconds(1))));
  when(repository.findResultHash(tenant,id)).thenReturn(Optional.of("different"));
  assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(DomainException.class,()->service.ingestResultsFromSensor("s",id,1,List.of(),"COMPLETED",null)).getCode());
  verify(repository,never()).recordEvidence(any(),any(),any());
 }
 @Test void cancellationReasonAndActorAreDurableAndBlankReasonCannotWrite(){
  var repository=mock(DiscoveryRepository.class);var service=new DiscoveryService(repository,mock(TenantService.class));UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
  when(repository.findByIdForUpdate(tenant,id)).thenReturn(Optional.of(request(tenant,id)));when(repository.findById(tenant,id)).thenReturn(Optional.of(request(tenant,id)));
  service.cancelRequest(tenant,id,"Stop approved scan","operator");
  verify(repository).updateStatus(eq(tenant),eq(id),eq(DiscoveryStatus.CANCELLED),isNull(),any(),eq("Stop approved scan"),eq(Map.of("cancellationReason","Stop approved scan","cancelledBy","operator")));
  clearInvocations(repository);
  assertThrows(DomainException.class,()->service.cancelRequest(tenant,id," ","operator"));verifyNoInteractions(repository);
 }
 static DiscoveryRequest request(UUID tenant,UUID id){return new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.RUNNING,"corr",null,null,null,"s",List.of(DiscoveryMethod.ICMP),null,161,3000,2,"actor",Instant.now(),Instant.now(),null,Map.of(),null);}
}
