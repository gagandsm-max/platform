package com.platform.core.domain.discovery;
import com.platform.core.persistence.DiscoveryRepository;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class DiscoveryLeaseMissingAuthorityTest {
 @Test void historicalRunningStatusWithoutLeaseIsNotExecutionAuthority(){
  var repository=mock(DiscoveryRepository.class);when(repository.currentTime()).thenAnswer(call->Instant.now());var service=new DiscoveryService(repository,mock(TenantService.class));UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
  var req=new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.RUNNING,"corr",null,null,null,"s",List.of(DiscoveryMethod.ICMP),null,161,3000,2,"actor",Instant.now(),Instant.now(),null,Map.of(),null);
  when(repository.findAssignedForUpdate("s",id)).thenReturn(Optional.of(new DiscoveryRepository.AssignedRequest(req,1)));
  assertEquals("DISCOVERY_LEASE_EXPIRED",assertThrows(DomainException.class,()->service.ingestResultsFromSensor("s",id,1,List.of(),"COMPLETED",null)).getCode());
  verify(repository,never()).recordEvidence(any(),any(),any());
 }
}
