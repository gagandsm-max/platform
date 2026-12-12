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
class SensorBoundPollGrantServiceTest {
 static final UUID TENANT=UUID.randomUUID(),GRANT=UUID.randomUUID(),ENTITY=UUID.randomUUID(),ENDPOINT=UUID.randomUUID(),INC=UUID.randomUUID(),CREDENTIAL=UUID.randomUUID();
 static final Instant NOW=Instant.parse("2026-12-07T12:00:00Z");
 static final String CHECKSUM="a".repeat(64),FINGERPRINT="b".repeat(64),SENSOR="sensor-1";
 SensorPollGrantAccess access=mock(SensorPollGrantAccess.class);
 SensorPollGrantBindingRepository bindings=mock(SensorPollGrantBindingRepository.class);
 SensorExecutionIncarnationRepository incarnations=mock(SensorExecutionIncarnationRepository.class);
 EntityManagementEndpointRepository endpoints=mock(EntityManagementEndpointRepository.class);
 SensorControlRepository sensors=mock(SensorControlRepository.class);
 ResolvedSensorAuthority authority=new ResolvedSensorAuthority(new SensorScope(SENSOR,TENANT,null,Set.of(ENTITY),false),CREDENTIAL,FINGERPRINT);
 SensorPollGrant grant=new SensorPollGrant(GRANT,TENANT,SENSOR,ENTITY,ENDPOINT,1,2,SensorPollGrant.Protocol.ICMP,
  SensorPollGrant.AddressType.IPV4,"192.0.2.1","icmp-availability",CHECKSUM,NOW.minusSeconds(10),NOW.minusSeconds(10),NOW.plusSeconds(10),"core",SensorPollGrant.Status.ISSUED,null,null,null,null,NOW);
 SensorPollGrantBindingRepository.Binding binding=new SensorPollGrantBindingRepository.Binding(GRANT,TENANT,SENSOR,INC,3,"assignment-1",2,CHECKSUM);
 SensorBoundPollGrantService service;
 @BeforeEach void setup() {
  service=new SensorBoundPollGrantService(access,bindings,incarnations,endpoints,sensors,Clock.fixed(NOW,ZoneOffset.UTC));
  when(access.evaluateForNewExecution(any())).thenReturn(SensorPollGrantEligibility.eligible(grant,NOW));
  when(bindings.findForShare(TENANT,SENSOR,GRANT)).thenReturn(Optional.of(binding));
  when(incarnations.findActiveForShare(TENANT,SENSOR)).thenReturn(Optional.of(new SensorExecutionIncarnation(INC,TENANT,SENSOR,3,SensorExecutionIncarnation.Status.ACTIVE,NOW.minusSeconds(60),null,NOW.minusSeconds(60),NOW.minusSeconds(60))));
  when(bindings.lockCurrentAssignment(binding)).thenReturn(Optional.of(new RecurringAssignment(TENANT,SENSOR,"assignment-1",ENTITY.toString(),"icmp-availability","LIVENESS","NETWORK_POLL",60000,90000,1,3000,"","ICMP",RecurringScheduleBounds.canonicalizeIcmpJson(new IcmpParams("192.0.2.1",4,2,1000)),"core",NOW)));
  when(sensors.findPrincipalByTenantAndId(TENANT,SENSOR)).thenReturn(Optional.of(new SensorPrincipal(SENSOR,TENANT,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,NOW,NOW)));
  when(bindings.lockActiveEntity(TENANT,ENTITY)).thenReturn(true);
  when(endpoints.findByTenantEntityAndIdForShare(TENANT,ENTITY,ENDPOINT)).thenReturn(Optional.of(new EntityManagementEndpoint(ENDPOINT,TENANT,ENTITY,ManagementEndpointAddressType.IPV4,"192.0.2.1",ManagementEndpointState.ACTIVE,ManagementEndpointSource.MANUAL,true,"core",NOW,"core",NOW)));
  when(sensors.lockCredentialForShare(CREDENTIAL)).thenReturn(new SensorCertificateCredential(CREDENTIAL,TENANT,SENSOR,FINGERPRINT,null,"serial","issuer",null,NOW.minusSeconds(60),NOW.plusSeconds(60),SensorCredentialStatus.ACTIVE,NOW,null,NOW,NOW));
 }
 @Test void exactBindingValidatesWithoutIssuingOrMutatingAuthority() {
  var result=service.requireBoundGrant(authority,GRANT);
  assertEquals(grant,result.grant());assertEquals(INC,result.incarnation().incarnationId());
  var order=inOrder(bindings,access,incarnations,endpoints,sensors);
  order.verify(bindings).lockTenant(TENANT);order.verify(access).evaluateForNewExecution(any());
  order.verify(bindings).findForShare(TENANT,SENSOR,GRANT);order.verify(incarnations).findActiveForShare(TENANT,SENSOR);
  order.verify(bindings).lockCurrentAssignment(binding);
 }
 @Test void legacyUnboundGrantDeniedBeforeIncarnationLookup() {
  when(bindings.findForShare(TENANT,SENSOR,GRANT)).thenReturn(Optional.empty());
  denied();verifyNoInteractions(incarnations);
 }
 @Test void staleIncarnationDenied() {
  when(incarnations.findActiveForShare(TENANT,SENSOR)).thenReturn(Optional.of(new SensorExecutionIncarnation(UUID.randomUUID(),TENANT,SENSOR,4,SensorExecutionIncarnation.Status.ACTIVE,NOW,null,NOW,NOW)));
  denied();verify(bindings,never()).lockCurrentAssignment(any());
 }
 @Test void changedDesiredPlanDenied() { when(bindings.lockCurrentAssignment(binding)).thenReturn(Optional.empty());denied(); }
 @Test void wrongRoleDenied() {
  when(sensors.findPrincipalByTenantAndId(TENANT,SENSOR)).thenReturn(Optional.of(new SensorPrincipal(SENSOR,TENANT,null,SensorRole.CLOUD_API,SensorLifecycleStatus.ACTIVE,false,NOW,NOW)));denied();
 }
 @Test void changedEndpointDenied() {
  when(endpoints.findByTenantEntityAndIdForShare(TENANT,ENTITY,ENDPOINT)).thenReturn(Optional.of(new EntityManagementEndpoint(ENDPOINT,TENANT,ENTITY,ManagementEndpointAddressType.IPV4,"192.0.2.2",ManagementEndpointState.ACTIVE,ManagementEndpointSource.MANUAL,true,"core",NOW,"core",NOW)));denied();
 }
 @Test void expiryWhileWaitingForLaterLocksDenied() {
  service=new SensorBoundPollGrantService(access,bindings,incarnations,endpoints,sensors,Clock.fixed(NOW.plusSeconds(11),ZoneOffset.UTC));denied();
 }
 @Test void revokedCredentialAfterInitialEligibilityDenied() {
  when(sensors.lockCredentialForShare(CREDENTIAL)).thenReturn(new SensorCertificateCredential(CREDENTIAL,TENANT,SENSOR,FINGERPRINT,null,"serial","issuer",null,NOW.minusSeconds(60),NOW.plusSeconds(60),SensorCredentialStatus.REVOKED,NOW,NOW,NOW,NOW));denied();
 }
 @Test void scopeMismatchDenied() {
  when(bindings.findForShare(TENANT,SENSOR,GRANT)).thenReturn(Optional.of(new SensorPollGrantBindingRepository.Binding(GRANT,UUID.randomUUID(),SENSOR,INC,3,"assignment-1",2,CHECKSUM)));denied();
 }
 @Test void initialEligibilityRefusalDoesNotDiscloseBinding() {
  when(access.evaluateForNewExecution(any())).thenReturn(SensorPollGrantEligibility.denied(SensorPollGrantEligibility.Decision.NOT_VISIBLE));denied();verify(bindings,never()).findForShare(any(),any(),any());
 }
 @Test void boundSnapshotNeverSubstitutesForExecutionAdmission() {
  assertEquals("ERR_POLL_EXECUTION_ADMISSION_UNAVAILABLE",assertThrows(SensorControlException.class,
      ()->service.requireExecutionAuthorizedBoundGrant(authority,GRANT)).getCode());
  verifyNoInteractions(access,bindings,incarnations,endpoints,sensors);
 }
 @Test void explicitExistingGrantBindingDoesNotCreateIncarnationOrOverwrite() {
  var result=service.bindIssuedGrant(authority,GRANT,"assignment-1",CHECKSUM);
  assertEquals(GRANT,result.grant().grantId());verify(bindings).insertBinding(binding);
  verify(incarnations,never()).issueInitial(any(),any());verify(incarnations,never()).rollover(any(),any());
 }
 @Test void bindingWithoutExistingIncarnationRefused() {
  when(incarnations.findActiveForShare(TENANT,SENSOR)).thenReturn(Optional.empty());
  assertThrows(SensorControlException.class,()->service.bindIssuedGrant(authority,GRANT,"assignment-1",CHECKSUM));
  verify(bindings,never()).insertBinding(any());
 }
 @Test void inconsistentPlanCannotCreateBinding() {
  assertThrows(SensorControlException.class,()->service.bindIssuedGrant(authority,GRANT,"assignment-1","c".repeat(64)));
  verify(bindings,never()).insertBinding(any());
 }
 void denied() { assertEquals("ERR_BOUND_POLL_GRANT_UNAVAILABLE",assertThrows(SensorControlException.class,()->service.requireBoundGrant(authority,GRANT)).getCode()); }
}
