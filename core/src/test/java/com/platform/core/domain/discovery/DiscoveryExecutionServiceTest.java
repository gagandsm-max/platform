package com.platform.core.domain.discovery;
import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.*;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class DiscoveryExecutionServiceTest {
 final UUID tenant=UUID.randomUUID(),certId=UUID.randomUUID();final SensorControlRepository sensors=mock(SensorControlRepository.class);final DiscoveryService discovery=mock(DiscoveryService.class);final DiscoveryExecutionService service=new DiscoveryExecutionService(sensors,discovery);
 final ResolvedSensorAuthority authority=new ResolvedSensorAuthority(new SensorScope("sensor",tenant,null,Set.of(),true),certId,"a".repeat(64));
 void identity(SensorLifecycleStatus state,SensorCredentialStatus certificateState){
  when(discovery.currentTime()).thenAnswer(call->Instant.now());
  when(sensors.lockPrincipalForShare(tenant,"sensor")).thenReturn(new SensorPrincipal("sensor",tenant,null,SensorRole.NETWORK,state,true,Instant.now(),Instant.now()));
  when(sensors.lockCredentialForShare(certId)).thenReturn(new SensorCertificateCredential(certId,tenant,"sensor","a".repeat(64),"b".repeat(64),"serial","issuer",null,Instant.now().minusSeconds(10),Instant.now().plusSeconds(60),certificateState,Instant.now(),null,Instant.now(),Instant.now()));
 }
 @Test void disabledSensorNeverClaimsOrRenews(){identity(SensorLifecycleStatus.DISABLED,SensorCredentialStatus.ACTIVE);assertThrows(DomainException.class,()->service.fetch(authority));assertThrows(DomainException.class,()->service.renew(authority,UUID.randomUUID(),1));verifyNoInteractions(discovery);}
 @Test void revokedCertificateNeverClaimsOrSubmits(){identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.REVOKED);assertThrows(DomainException.class,()->service.fetch(authority));assertThrows(DomainException.class,()->service.submit(authority,UUID.randomUUID(),1,List.of(),"COMPLETED",null));verifyNoInteractions(discovery);}
 @Test void missingCredentialAwareIdentityIsDenied(){assertThrows(DomainException.class,()->service.fetch(null));verifyNoInteractions(sensors,discovery);}
 @Test void lockOrderAndTenantArePreserved(){identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);when(discovery.fetchTaskForSensor(eq(tenant),eq("sensor"),any())).thenReturn(Optional.empty());assertTrue(service.fetch(authority).isEmpty());var order=inOrder(sensors,discovery);order.verify(sensors).lockPrincipalForShare(tenant,"sensor");order.verify(sensors).lockCredentialForShare(certId);order.verify(discovery).fetchTaskForSensor(eq(tenant),eq("sensor"),any());}
 @Test void taskDeadlineIsCappedToEnrolledCertificateAuthority(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);UUID request=UUID.randomUUID();Instant expiry=Instant.now().plusSeconds(30);
  when(discovery.fetchTaskForSensor(eq(tenant),eq("sensor"),any())).thenReturn(Optional.of(new DiscoveryService.DiscoveryTaskPayload(request.toString(),tenant.toString(),"corr",1,List.of("192.0.2.1"),List.of("ICMP"),null,161,3000,0,expiry)));
  assertEquals(expiry,service.fetch(authority).orElseThrow().leaseExpiresAt());
  verify(discovery).fetchTaskForSensor(eq(tenant),eq("sensor"),any());
 }
 @Test void databaseClockAheadRejectsCertificateStillValidOnJvm(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);when(discovery.currentTime()).thenReturn(Instant.now().plusSeconds(3600));
  assertThrows(DomainException.class,()->service.fetch(authority));verify(discovery,never()).fetchTaskForSensor(any(),any(),any());
 }
 @Test void certificateExpiryBoundaryIsExclusive(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);var cert=sensors.lockCredentialForShare(certId);when(discovery.currentTime()).thenReturn(cert.notAfter());
  assertThrows(DomainException.class,()->service.fetch(authority));verify(discovery,never()).fetchTaskForSensor(any(),any(),any());
 }
 @Test void databaseClockBehindDoesNotInventCertificateExpiry(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);Instant now=Instant.now().minusSeconds(3600);
  when(sensors.lockCredentialForShare(certId)).thenReturn(new SensorCertificateCredential(certId,tenant,"sensor","a".repeat(64),"b".repeat(64),"serial","issuer",null,now.minusSeconds(10),now.plusSeconds(60),SensorCredentialStatus.ACTIVE,now,null,now,now));
  when(discovery.currentTime()).thenReturn(now);when(discovery.fetchTaskForSensor(eq(tenant),eq("sensor"),any())).thenReturn(Optional.empty());
  assertTrue(service.fetch(authority).isEmpty());verify(discovery).fetchTaskForSensor(eq(tenant),eq("sensor"),any());
 }
 @Test void expiryDuringClaimCannotReturnTask(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);Instant now=Instant.now();when(discovery.currentTime()).thenReturn(now,now.plusSeconds(3600));
  when(discovery.fetchTaskForSensor(eq(tenant),eq("sensor"),any())).thenReturn(Optional.empty());
  assertThrows(DomainException.class,()->service.fetch(authority));
 }
 @Test void expiryAtCommitRejectsOtherwiseReturnedResult(){
  identity(SensorLifecycleStatus.ACTIVE,SensorCredentialStatus.ACTIVE);Instant now=Instant.now();when(discovery.currentTime()).thenReturn(now,now,now.plusSeconds(3600));
  when(discovery.fetchTaskForSensor(eq(tenant),eq("sensor"),any())).thenReturn(Optional.empty());
  org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
  try{assertTrue(service.fetch(authority).isEmpty());var callbacks=org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();assertFalse(callbacks.isEmpty());assertThrows(DomainException.class,()->callbacks.forEach(c->c.beforeCommit(false)));}
  finally{org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();}
 }

}
