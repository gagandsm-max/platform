package com.platform.core.domain.credential;
import com.platform.core.domain.recurring.*;
import com.platform.core.ingestion.authority.*;
import com.platform.core.sensorcontrol.pollgrant.*;
import com.platform.core.sensorcontrol.SensorControlException;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
class RecurringCredentialResolutionServiceTest {
 SensorPollExecutionService execution=mock(SensorPollExecutionService.class);CredentialProfileService profiles=mock(CredentialProfileService.class);CredentialProfileRepository repository=mock(CredentialProfileRepository.class);
 RecurringCredentialResolutionService service=new RecurringCredentialResolutionService(execution,profiles,repository);
 UUID tenant=UUID.randomUUID(),grantId=UUID.randomUUID(),leaseId=UUID.randomUUID(),owner=UUID.randomUUID(),token=UUID.randomUUID(),profileId=UUID.randomUUID();String sensor="sensor-1",checksum="a".repeat(64);ResolvedSensorAuthority authority;CredentialProfileRepository.Snapshot snapshot;
 @BeforeEach void setup(){
  authority=new ResolvedSensorAuthority(new SensorScope(sensor,tenant,null,Set.of(),true),UUID.randomUUID(),"b".repeat(64));
  var assignment=mock(RecurringAssignment.class);when(assignment.protocol()).thenReturn("SNMP");when(assignment.credentialProfileRef()).thenReturn(profileId.toString());when(assignment.protocolParamsJson()).thenReturn(RecurringScheduleBounds.canonicalizeSnmpJson(new SnmpParams("192.0.2.1",161,"2c","GET",List.of("1.3.6.1.2.1.1.3.0"),500,new SnmpParams.SnmpLimits(8,32,8,32,65536))));
  var grant=mock(SensorPollGrant.class);when(grant.assignmentGeneration()).thenReturn(2L);when(grant.issuedAddress()).thenReturn("192.0.2.1");
  var lease=new SensorPollLease(leaseId,tenant,sensor,UUID.randomUUID(),"monitor","SNMP",grantId,owner,token,1,Instant.now(),Instant.now().plusSeconds(10),"HELD");
  var bound=new SensorBoundPollGrantService.BoundGrant(grant,null,assignment,checksum);when(execution.authorize(eq(authority),eq(grantId),eq(leaseId),any())).thenReturn(new SensorPollExecutionService.Authorized(lease,bound));
  var profile=new CredentialProfile(profileId,tenant,"SNMP","credential","ACTIVE",1,Set.of(sensor),Map.of(),"core",Instant.now());snapshot=new CredentialProfileRepository.Snapshot(profile,UUID.randomUUID(),1,null);
  when(profiles.activeSnapshot(tenant,profileId,CredentialProfileRepository.Lock.SHARE)).thenReturn(snapshot);when(profiles.unseal(snapshot)).thenReturn(new SnmpCredentialMaterial("2c","secret-canary",null,null,null,null,null,null,null,true));
 }
 @Test void liveProofAndCurrentProfileRequiredBeforeDecryptionAndAudit(){var value=service.resolve(authority,grantId,leaseId,owner,token);assertEquals(leaseId,value.leaseId());assertFalse(value.toString().contains("secret-canary"));verify(execution,times(2)).authorize(any(),any(),any(),any());verify(repository).audit(eq(snapshot.profile()),eq("RESOLVE_RECURRING"),eq(sensor),eq(leaseId.toString()),any());}
 @Test void invalidLeaseNeverDecryptsOrAudits(){when(execution.authorize(any(),any(),any(),any())).thenThrow(new SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","unavailable"));assertThrows(SensorControlException.class,()->service.resolve(authority,grantId,leaseId,owner,token));verifyNoInteractions(profiles,repository);}
 @Test void revokedProfileOrSensorScopeNeverDecryptsOrAudits(){var denied=new CredentialProfile(profileId,tenant,"SNMP","credential","ACTIVE",1,Set.of("foreign"),Map.of(),"core",Instant.now());when(profiles.activeSnapshot(any(),any(),any())).thenReturn(new CredentialProfileRepository.Snapshot(denied,UUID.randomUUID(),1,null));assertThrows(RuntimeException.class,()->service.resolve(authority,grantId,leaseId,owner,token));verify(profiles,never()).unseal(any());verifyNoInteractions(repository);}
 @Test void expiryAfterDecryptionDoesNotEmitSuccessOrMaterial(){var eligible=execution.authorize(authority,grantId,leaseId,new SensorPollExecutionService.Proof(owner,token));when(execution.authorize(any(),any(),any(),any())).thenReturn(eligible).thenThrow(new SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","expired"));assertThrows(SensorControlException.class,()->service.resolve(authority,grantId,leaseId,owner,token));verifyNoInteractions(repository);}
}
