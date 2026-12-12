package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.domain.inventory.*;
import com.platform.core.domain.recurring.*;
import com.platform.core.ingestion.authority.*;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.sensorcontrol.*;
import com.platform.core.sensorcontrol.incarnation.*;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
class SensorPollExecutionServiceTest {
 final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),endpointId=UUID.randomUUID(),credentialId=UUID.randomUUID(),incarnationId=UUID.randomUUID(),grantId=UUID.randomUUID(),owner=UUID.randomUUID(),token=UUID.randomUUID(),leaseId=UUID.randomUUID();
 final String checksum="a".repeat(64),fingerprint="b".repeat(64),sensor="sensor-1";
 final Instant now=Instant.parse("2026-12-07T12:00:00Z");
 SensorPollLeaseRepository leases=mock(SensorPollLeaseRepository.class);SensorPollGrantBindingRepository bindings=mock(SensorPollGrantBindingRepository.class);SensorControlRepository sensors=mock(SensorControlRepository.class);SensorExecutionIncarnationRepository incarnations=mock(SensorExecutionIncarnationRepository.class);EntityManagementEndpointRepository endpoints=mock(EntityManagementEndpointRepository.class);SensorPollGrantIssuer issuer=mock(SensorPollGrantIssuer.class);SensorBoundPollGrantService bound=mock(SensorBoundPollGrantService.class);
 com.platform.core.domain.licensing.EntitlementAdmissionService licensing=mock(com.platform.core.domain.licensing.EntitlementAdmissionService.class);
 ResolvedSensorAuthority authority;RecurringAssignment assignment;SensorPollGrant grant;SensorExecutionIncarnation incarnation;SensorPollExecutionService service;SensorPollLease row;
 @BeforeEach void setup(){
  authority=new ResolvedSensorAuthority(new SensorScope(sensor,tenant,null,Set.of(entity),false),credentialId,fingerprint);
  assignment=new RecurringAssignment(tenant,sensor,"assignment",entity.toString(),"icmp-live","LIVENESS","NETWORK_POLL",60000,90000,1,3000,"","ICMP",RecurringScheduleBounds.canonicalizeIcmpJson(new IcmpParams("192.0.2.1",4,1,1000)),"core",now);
  incarnation=new SensorExecutionIncarnation(incarnationId,tenant,sensor,1,SensorExecutionIncarnation.Status.ACTIVE,now.minusSeconds(60),null,now.minusSeconds(60),now.minusSeconds(60));
  grant=new SensorPollGrant(grantId,tenant,sensor,entity,endpointId,1,2,SensorPollGrant.Protocol.ICMP,SensorPollGrant.AddressType.IPV4,"192.0.2.1","icmp-live",checksum,now,now.minusSeconds(1),now.plusSeconds(60),"core",SensorPollGrant.Status.ISSUED,null,null,null,null,now);
  row=new SensorPollLease(leaseId,tenant,sensor,entity,"icmp-live","ICMP",grantId,owner,token,1,SensorPollExecutionService.currentDue(assignment,now),now.plusSeconds(3),"HELD");
  service=new SensorPollExecutionService(leases,bindings,sensors,incarnations,endpoints,issuer,bound,licensing);
  org.mockito.Mockito.lenient().when(licensing.requirePolling(tenant,entity)).thenReturn(now.plusSeconds(3600));
  when(leases.now()).thenReturn(now);when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.empty());when(leases.find(tenant,sensor,leaseId)).thenReturn(Optional.of(row));
  when(sensors.lockPrincipalForUpdate(tenant,sensor)).thenReturn(new SensorPrincipal(sensor,tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,now,now));
  when(sensors.lockPrincipalForShare(tenant,sensor)).thenReturn(new SensorPrincipal(sensor,tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,now,now));
  when(sensors.lockCredentialForShare(credentialId)).thenReturn(new SensorCertificateCredential(credentialId,tenant,sensor,fingerprint,null,"serial","issuer",null,now.minusSeconds(60),now.plusSeconds(60),SensorCredentialStatus.ACTIVE,now,null,now,now));
  when(bindings.lockCurrentAssignment(any())).thenReturn(Optional.of(assignment));when(bindings.lockActiveEntity(tenant,entity)).thenReturn(true);
  var endpoint=new EntityManagementEndpoint(endpointId,tenant,entity,ManagementEndpointAddressType.IPV4,"192.0.2.1",ManagementEndpointState.ACTIVE,ManagementEndpointSource.MANUAL,true,"core",now,"core",now);
  when(endpoints.findActivePrimary(tenant,entity)).thenReturn(Optional.of(endpoint));when(endpoints.findByTenantEntityAndIdForShare(tenant,entity,endpointId)).thenReturn(Optional.of(endpoint));
  when(incarnations.findActiveForShare(tenant,sensor)).thenReturn(Optional.of(incarnation));when(issuer.issue(any())).thenReturn(grant);
  when(bound.requireBoundGrant(authority,grantId)).thenReturn(new SensorBoundPollGrantService.BoundGrant(grant,incarnation,assignment,checksum));
 }
 SensorPollExecutionService.Claim input(){return new SensorPollExecutionService.Claim("assignment",2,checksum,owner,SensorPollExecutionService.currentDue(assignment,now));}
 SensorPollExecutionService.Proof proof(){return new SensorPollExecutionService.Proof(owner,token);}
 @Test void issuanceAndBindingAndExclusiveLeaseShareCallerTransaction(){var claimed=service.claim(authority,input());assertEquals(1,claimed.fence());assertTrue(claimed.expiresAt().isAfter(now));verify(bindings,never()).insertBinding(any());verify(bound).bindIssuedGrant(authority,grantId,"assignment",checksum);verify(leases).insert(claimed);var order=inOrder(leases,sensors);order.verify(leases).lockTenant(tenant);order.verify(sensors).lockPrincipalForUpdate(tenant,sensor);}
 @Test void liveOtherOwnerCannotMintCompetingGrant(){when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.of(row));assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);}
 @Test void cancelledLeaseRetainsPhysicalExclusion(){when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.of(row.withStatus("CANCELLED")));assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);}
 @Test void expiredSameOccurrenceCannotBeReissuedEvenToSameOwner(){var expired=new SensorPollLease(leaseId,tenant,sensor,entity,"icmp-live","ICMP",grantId,owner,token,1,row.slotDue(),now.minusMillis(1),"HELD");when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.of(expired));assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);}
 @Test void expiredPriorOwnerWithoutCompletionStillExcludesReplacement(){var old=new SensorPollLease(leaseId,tenant,sensor,entity,"icmp-live","ICMP",grantId,owner,token,9,row.slotDue().minusSeconds(60),now.minusSeconds(1),"HELD");when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.of(old));assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);}
 @Test void cancellationReceiptAfterExpiryDoesNotReauthorizeWork(){when(leases.now()).thenReturn(now.plusSeconds(4));var canceled=service.cancel(authority,leaseId,proof());assertEquals("CANCELLED",canceled.status());assertEquals(row.expiresAt(),canceled.expiresAt());verifyNoInteractions(bound);}
 @Test void laterOccurrenceAllocatesMonotonicFenceAfterRestart(){var old=new SensorPollLease(leaseId,tenant,sensor,entity,"icmp-live","ICMP",grantId,owner,token,9,row.slotDue().minusSeconds(60),now.minusSeconds(1),"CANCELLED");when(leases.latest(any(),any(),any(),any())).thenReturn(Optional.of(old));assertEquals(10,service.claim(authority,input()).fence());}
 @Test void approvedButProvisioningEntityCannotExecute(){when(bindings.lockActiveEntity(tenant,entity)).thenReturn(false);assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);verify(incarnations,never()).issueInitial(any(),any());}
 @Test void staleDesiredStateNeverIssuesGrant(){when(bindings.lockCurrentAssignment(any())).thenReturn(Optional.empty());assertThrows(SensorControlException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);}
 @Test void futureOrHistoricalSlotNeverIssuesGrant(){var i=input();assertThrows(SensorControlException.class,()->service.claim(authority,new SensorPollExecutionService.Claim(i.assignmentId(),i.assignmentGeneration(),i.planChecksum(),owner,i.slotDue().plusSeconds(60))));verifyNoInteractions(issuer);}
 @Test void wrongProofNeverReadsBoundPlan(){assertThrows(SensorControlException.class,()->service.authorize(authority,grantId,leaseId,new SensorPollExecutionService.Proof(owner,UUID.randomUUID())));verifyNoInteractions(bound);}
 @Test void expiredExecutionCannotRenew(){when(leases.now()).thenReturn(row.expiresAt());assertThrows(SensorControlException.class,()->service.renew(authority,leaseId,proof()));verify(leases,never()).update(any());}
 @Test void generationRevocationFailsClosed(){when(bound.requireBoundGrant(authority,grantId)).thenThrow(new SensorControlException("ERR_BOUND_POLL_GRANT_UNAVAILABLE","unavailable"));assertThrows(SensorControlException.class,()->service.authorize(authority,grantId,leaseId,proof()));}
 @Test void expiryDuringValidationFailsClosed(){when(leases.now()).thenReturn(now,row.expiresAt());assertThrows(SensorControlException.class,()->service.authorize(authority,grantId,leaseId,proof()));}
 @Test void cancellationPreservesExclusionExpiry(){var canceled=service.cancel(authority,leaseId,proof());assertEquals("CANCELLED",canceled.status());assertEquals(row.expiresAt(),canceled.expiresAt());verify(leases).update(canceled);}
 @Test void explicitClaimCreatesOnlyMissingInitialIncarnation(){when(incarnations.findActiveForShare(tenant,sensor)).thenReturn(Optional.empty());service.claim(authority,input());verify(incarnations).issueInitial(tenant,sensor);}
 @Test void phaseMatchesExistingSensorIndependentNanosecondVector(){var a=new RecurringAssignment(UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1"),sensor,"assign-icmp","018f0e0a-0000-7000-8000-0000000000e1","icmp-availability","LIVENESS","NETWORK_POLL",60000,90000,1,3000,"","ICMP",assignment.protocolParamsJson(),"core",now);assertEquals(Instant.ofEpochSecond(1796644762L,615733000),SensorPollExecutionService.currentDue(a,now));}
 @Test void leaseProofDiagnosticsRedacted(){assertFalse(proof().toString().contains(token.toString()));}
 @Test void commercialDenialCannotIssueOrBindExecution(){
  when(licensing.requirePolling(tenant,entity)).thenThrow(new com.platform.core.domain.DomainException("LICENCE_EXPIRED","expired"));
  assertThrows(com.platform.core.domain.DomainException.class,()->service.claim(authority,input()));verifyNoInteractions(issuer);verify(leases,never()).insert(any());
 }
 @Test void cancellationStillReleasesCustodyAfterCommercialDenial(){
  org.mockito.Mockito.lenient().doThrow(new com.platform.core.domain.DomainException("LICENCE_TRUST_UNAVAILABLE","missing")).when(licensing).lockAuthority();
  assertEquals("CANCELLED",service.cancel(authority,leaseId,proof()).status());verifyNoInteractions(licensing);
 }
 @Test void admissionObservationNeverAcquiresExecutionWriteLocksOrGrantsAuthority(){
  when(leases.heldObservations(tenant,sensor,101)).thenReturn(List.of());
  var status=service.admissionStatus(tenant,sensor);assertEquals("CORE_LEASE_REQUIRED",status.get("state"));
  verify(leases).requireTenant(tenant);verify(leases,never()).lockTenant(any());
  verifyNoInteractions(issuer,bound,incarnations,licensing);verify(leases,never()).insert(any());
 }

}
