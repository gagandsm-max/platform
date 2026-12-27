package com.platform.core.domain.credential;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.discovery.*;
import com.platform.core.ingestion.authority.*;
import com.platform.core.persistence.DiscoveryRepository;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class SensorCredentialResolutionServiceTest {
 UUID tenant=UUID.randomUUID(),request=UUID.randomUUID(),profile=UUID.randomUUID(),credential=UUID.randomUUID();
 SensorControlRepository sensors=mock(SensorControlRepository.class);DiscoveryRepository discovery=mock(DiscoveryRepository.class);
 CredentialProfileService profiles=mock(CredentialProfileService.class);CredentialProfileRepository repository=mock(CredentialProfileRepository.class);
 SensorCredentialResolutionService service=new SensorCredentialResolutionService(sensors,discovery,profiles,repository);
 ResolvedSensorAuthority authority=new ResolvedSensorAuthority(new SensorScope("sensor",tenant,null,Set.of(),false),credential,"a".repeat(64));
 SensorCredentialResolutionService.Request input(){return new SensorCredentialResolutionService.Request(request,3,"192.0.2.1");}
 DiscoveryRequest task(UUID tenant,DiscoveryStatus status){return new DiscoveryRequest(request,tenant,"discovery",status,"correlation","key",null,null,"sensor",List.of(DiscoveryMethod.SNMP),profile.toString(),161,10000,0,"actor",Instant.now(),Instant.now(),null,Map.of(),null);}
 void identity(){
  when(sensors.lockPrincipalForShare(tenant,"sensor")).thenReturn(new SensorPrincipal("sensor",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,Instant.now(),Instant.now()));
  when(sensors.lockCredentialForShare(credential)).thenReturn(new SensorCertificateCredential(credential,tenant,"sensor","a".repeat(64),null,"serial","issuer",null,Instant.now().minusSeconds(60),Instant.now().plusSeconds(60),SensorCredentialStatus.ACTIVE,Instant.now().minusSeconds(60),null,Instant.now(),Instant.now()));
 }
 void assigned(UUID taskTenant,DiscoveryStatus status,long version){when(discovery.findAssignedForUpdate(tenant,"sensor",request)).thenReturn(Optional.of(new DiscoveryRepository.AssignedRequest(task(taskTenant,status),version,Instant.now().plusSeconds(300))));when(discovery.listTargets(tenant,request)).thenReturn(List.of(new DiscoveryTarget(UUID.randomUUID(),tenant,request,"192.0.2.1",TargetType.IPV4,"PENDING",Instant.now(),Instant.now())));}
 @Test void validAssignedTargetResolvesOnlyAllowedProfileAndAudits(){
  identity();assigned(tenant,DiscoveryStatus.RUNNING,3);
  var p=new CredentialProfile(profile,tenant,"SNMP","router","ACTIVE",1,Set.of("sensor"),Map.of(),"actor",Instant.now());
  var snapshot=new CredentialProfileRepository.Snapshot(p,UUID.randomUUID(),1,new CredentialCipher.Sealed("a",new byte[12],new byte[32]));
  when(profiles.activeSnapshot(tenant,profile,CredentialProfileRepository.Lock.SHARE)).thenReturn(snapshot);
  when(profiles.unseal(snapshot)).thenReturn(new SnmpCredentialMaterial("2c","synthetic",null,null,null,null,null,null,null,true));
  var result=service.resolveDiscovery(authority,input());assertEquals(profile.toString(),result.profileRef());assertEquals(3,result.assignmentVersion());assertTrue(result.expiresAt().isAfter(Instant.now()));assertTrue(result.expiresAt().isBefore(Instant.now().plusSeconds(11)));assertFalse(result.toString().contains("synthetic"));
  var order=inOrder(sensors,discovery,profiles,repository);order.verify(sensors).lockPrincipalForShare(tenant,"sensor");order.verify(sensors).lockCredentialForShare(credential);order.verify(discovery).findAssignedForUpdate(tenant,"sensor",request);order.verify(discovery).listTargets(tenant,request);order.verify(profiles).activeSnapshot(tenant,profile,CredentialProfileRepository.Lock.SHARE);order.verify(profiles).unseal(snapshot);order.verify(repository).audit(eq(p),eq("RESOLVE_DISCOVERY"),eq("sensor"),eq(request+":3"),any());
 }
 @Test void foreignTenantAssignmentNeverDecrypts(){identity();assigned(UUID.randomUUID(),DiscoveryStatus.RUNNING,3);assertThrows(DomainException.class,()->service.resolveDiscovery(authority,input()));verifyNoInteractions(profiles,repository);}
 @Test void staleAssignmentNeverDecrypts(){identity();assigned(tenant,DiscoveryStatus.RUNNING,2);assertThrows(DomainException.class,()->service.resolveDiscovery(authority,input()));verifyNoInteractions(profiles,repository);}
 @Test void unclaimedRequestNeverDecrypts(){identity();assigned(tenant,DiscoveryStatus.PENDING,3);assertThrows(DomainException.class,()->service.resolveDiscovery(authority,input()));verifyNoInteractions(profiles,repository);}
 @Test void arbitraryTargetNeverDecrypts(){identity();assigned(tenant,DiscoveryStatus.RUNNING,3);assertThrows(DomainException.class,()->service.resolveDiscovery(authority,new SensorCredentialResolutionService.Request(request,3,"192.0.2.2")));verifyNoInteractions(profiles,repository);}
 @Test void missingIdentityNeverDecrypts(){assertThrows(DomainException.class,()->service.resolveDiscovery(null,input()));verifyNoInteractions(sensors,discovery,profiles,repository);}
}
