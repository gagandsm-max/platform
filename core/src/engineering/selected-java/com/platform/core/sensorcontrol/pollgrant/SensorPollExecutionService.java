package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.domain.recurring.*;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.sensorcontrol.*;
import com.platform.core.sensorcontrol.incarnation.*;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
/** Core-owned durable scheduling/lease transitions. Sensor cannot mint offline authority. */
public class SensorPollExecutionService {
 private final com.platform.core.domain.licensing.EntitlementAdmissionService licensing;
 private final EngineeringGrantAssociations associations;
 public record Claim(String assignmentId,long assignmentGeneration,String planChecksum,UUID ownerId,Instant slotDue){}
 public record Proof(UUID ownerId,UUID token){@Override public String toString(){return "LeaseProof[REDACTED]";}}
 public record Authorized(SensorPollLease lease,SensorBoundPollGrantService.BoundGrant bound){}
 private final SensorPollLeaseRepository leases;private final SensorPollGrantBindingRepository bindings;
 private final SensorControlRepository sensors;private final SensorExecutionIncarnationRepository incarnations;
 private final EntityManagementEndpointRepository endpoints;private final SensorPollGrantIssuer issuer;private final SensorBoundPollGrantService bound;
 public SensorPollExecutionService(SensorPollLeaseRepository leases,SensorPollGrantBindingRepository bindings,SensorControlRepository sensors,SensorExecutionIncarnationRepository incarnations,EntityManagementEndpointRepository endpoints,SensorPollGrantIssuer issuer,SensorBoundPollGrantService bound,com.platform.core.domain.licensing.EntitlementAdmissionService licensing,EngineeringGrantAssociations associations){this.associations=java.util.Objects.requireNonNull(associations);this.licensing=java.util.Objects.requireNonNull(licensing);this.leases=leases;this.bindings=bindings;this.sensors=sensors;this.incarnations=incarnations;this.endpoints=endpoints;this.issuer=issuer;this.bound=bound;}
 @Transactional("transactionManager") public SensorPollLease claim(ResolvedSensorAuthority authority,Claim input){
  if(authority==null||input==null||input.ownerId()==null||input.slotDue()==null||input.assignmentId()==null||input.assignmentId().isBlank()||input.assignmentId().length()>128||input.assignmentGeneration()<1||input.assignmentGeneration()>9007199254740991L||input.planChecksum()==null||!input.planChecksum().matches("[a-f0-9]{64}"))throw refused();
  var s=authority.scope();licensing.lockAuthority();var context=associations.enter(s.tenantId(),s.sensorId());leases.lockTenant(s.tenantId());
  var principal=sensors.lockPrincipalForUpdate(s.tenantId(),s.sensorId());
  var credential=sensors.lockCredentialForShare(authority.credentialId());
  Instant now=leases.now();
  if(principal.status()!=SensorLifecycleStatus.ACTIVE||!credential.isValidAt(now)||credential.status()!=SensorCredentialStatus.ACTIVE||!s.tenantId().equals(credential.tenantId())||!s.sensorId().equals(credential.sensorId())||!authority.fingerprintSha256().equals(credential.fingerprintSha256()))throw refused();
  var selector=new SensorPollGrantBindingRepository.Binding(new UUID(0,0),s.tenantId(),s.sensorId(),new UUID(0,0),1,input.assignmentId(),input.assignmentGeneration(),input.planChecksum());
  var assignment=bindings.lockCurrentAssignment(selector).orElseThrow(SensorPollExecutionService::refused);
  UUID entity;try{entity=UUID.fromString(assignment.entityId());}catch(RuntimeException ex){throw refused();}
  Instant commercialUntil=licensing.requirePolling(s.tenantId(),entity);
  var protocol=SensorPollGrant.Protocol.valueOf(assignment.protocol());
  if(!"NETWORK_POLL".equals(assignment.executionClass())||!SensorCapability.roleAllows(principal.role(),protocol==SensorPollGrant.Protocol.SNMP?SensorCapability.SNMP:SensorCapability.ICMP)||!s.tenantId().equals(assignment.tenantId())||!s.sensorId().equals(assignment.sensorId())||!bindings.lockActiveEntity(s.tenantId(),entity))throw refused();
  var endpoint=endpoints.findActivePrimary(s.tenantId(),entity).orElseThrow(SensorPollExecutionService::refused);
  endpoint=endpoints.findByTenantEntityAndIdForShare(s.tenantId(),entity,endpoint.endpointId()).orElseThrow(SensorPollExecutionService::refused);
  String target=protocol==SensorPollGrant.Protocol.SNMP?RecurringScheduleBounds.parseAndValidateSnmpParams(assignment.protocolParamsJson()).target():RecurringScheduleBounds.parseIcmp(assignment.protocolParamsJson()).target();
  if(!endpoint.primary()||endpoint.state()!=com.platform.core.domain.inventory.ManagementEndpointState.ACTIVE||!target.equals(endpoint.address()))throw refused();
  // Explicit authenticated claim establishes initial G2 incarnation; never retrofit old grants.
  if(incarnations.findActiveForShare(s.tenantId(),s.sensorId()).isEmpty())incarnations.issueInitial(s.tenantId(),s.sensorId());
  var previous=leases.latest(s.tenantId(),entity,assignment.monitorDefinitionId(),assignment.protocol());now=leases.now();
  Instant due=currentDue(assignment,now);if(!due.equals(input.slotDue().truncatedTo(ChronoUnit.MICROS)))throw refused();
  if(previous.isPresent()&&(previous.get().excludesReplacement(now)||!due.isAfter(previous.get().slotDue())))throw busy();
  long fence=previous.isEmpty()?1:Math.addExact(previous.get().fence(),1);if(fence>9007199254740991L)throw refused();
  Instant end=due.plusMillis(assignment.cadenceMs());if(commercialUntil.isBefore(end))end=commercialUntil;if(!end.isAfter(now))throw refused();
  end=context.clampDeadline(end,now);
  Instant expires=now.plusMillis(assignment.executionTimeoutMs());if(end.isBefore(expires))expires=end;
  if(credential.notAfter().isBefore(expires))expires=credential.notAfter();if(!expires.isAfter(now))throw refused();
  var grant=issuer.issue(new SensorPollGrantIssuer.IssueRequest(s.tenantId(),s.sensorId(),entity,endpoint.endpointId(),protocol,fence,input.assignmentGeneration(),assignment.monitorDefinitionId(),input.planChecksum(),now,end,"core-recurring-scheduler"));
  bound.bindIssuedGrant(authority,grant.grantId(),assignment.assignmentId(),input.planChecksum());
  var lease=new SensorPollLease(UUID.randomUUID(),s.tenantId(),s.sensorId(),entity,assignment.monitorDefinitionId(),assignment.protocol(),grant.grantId(),input.ownerId(),UUID.randomUUID(),fence,due,expires,"HELD");
  leases.insert(lease);associations.leased(context,lease.leaseId(),grant.grantId());return lease;
 }
 @Transactional("transactionManager") public Authorized authorize(ResolvedSensorAuthority authority,UUID grantId,UUID leaseId,Proof proof){
  if(authority==null||grantId==null||leaseId==null||proof==null||proof.ownerId()==null||proof.token()==null)throw refused();
  var s=authority.scope();licensing.lockAuthority();var context=associations.enter(s.tenantId(),s.sensorId());leases.lockTenant(s.tenantId());var lease=leases.find(s.tenantId(),s.sensorId(),leaseId).orElseThrow(SensorPollExecutionService::refused);
  if(!grantId.equals(lease.grantId())||!lease.authorizes(proof.ownerId(),proof.token(),leases.now()))throw refused();
  licensing.requirePolling(s.tenantId(),lease.entityId());
  var current=bound.requireBoundGrant(authority,grantId);associations.requireCurrent(context,grantId,leaseId,s.sensorId());if(!lease.authorizes(proof.ownerId(),proof.token(),leases.now()))throw refused();return new Authorized(lease,current);
 }
 @Transactional("transactionManager") public SensorPollLease renew(ResolvedSensorAuthority authority,UUID leaseId,Proof proof){
  if(authority==null||leaseId==null)throw refused();var s=authority.scope();licensing.lockAuthority();var context=associations.enter(s.tenantId(),s.sensorId());leases.lockTenant(s.tenantId());var row=leases.find(s.tenantId(),s.sensorId(),leaseId).orElseThrow(SensorPollExecutionService::refused);
  var verified=authorize(authority,row.grantId(),leaseId,proof);Instant now=leases.now();Instant expiry=now.plusMillis(verified.bound().assignment().executionTimeoutMs());if(verified.bound().grant().windowEnd().isBefore(expiry))expiry=verified.bound().grant().windowEnd();
  // Renewal never shrinks or revives expired authority and never crosses its Core-issued slot.
  if(!row.authorizes(proof.ownerId(),proof.token(),now))throw refused();if(expiry.isBefore(row.expiresAt()))expiry=row.expiresAt();
  // A1b: never shrink, and never keep or set a deadline past the current commercial bound or the context.
  Instant commercialUntil=licensing.requirePolling(s.tenantId(),row.entityId());
  if(row.expiresAt().isAfter(commercialUntil))throw refused();
  if(commercialUntil.isBefore(expiry))expiry=commercialUntil;
  if(row.expiresAt().isAfter(context.clockBounds().effectiveValidUntil()))throw new com.platform.core.domain.DomainException("ENG_CONTEXT_EXPIRED","Lease outlives the active context");
  expiry=context.clampDeadline(expiry,now);
  var credential=sensors.lockCredentialForShare(authority.credentialId());if(credential.notAfter().isBefore(expiry))expiry=credential.notAfter();if(!expiry.isAfter(now))throw refused();
  var renewed=new SensorPollLease(row.leaseId(),row.tenantId(),row.sensorId(),row.entityId(),row.monitorId(),row.protocol(),row.grantId(),row.ownerId(),row.token(),row.fence(),row.slotDue(),expiry,row.status());leases.update(renewed);return renewed;
 }
 @Transactional("transactionManager") public SensorPollLease cancel(ResolvedSensorAuthority authority,UUID leaseId,Proof proof){
  if(authority==null||leaseId==null||proof==null||proof.ownerId()==null||proof.token()==null)throw refused();
  var scope=authority.scope();leases.lockTenant(scope.tenantId());
  var principal=sensors.lockPrincipalForShare(scope.tenantId(),scope.sensorId());
  var credential=sensors.lockCredentialForShare(authority.credentialId());
  if(principal.status()!=SensorLifecycleStatus.ACTIVE||credential.status()!=SensorCredentialStatus.ACTIVE||!credential.isValidAt(leases.now())||!scope.tenantId().equals(credential.tenantId())||!scope.sensorId().equals(credential.sensorId())||!authority.fingerprintSha256().equals(credential.fingerprintSha256()))throw refused();
  var row=leases.find(scope.tenantId(),scope.sensorId(),leaseId).orElseThrow(SensorPollExecutionService::refused);
  if(!row.ownerId().equals(proof.ownerId())||!row.token().equals(proof.token()))throw refused();
  // Authenticated owner acknowledges no command remains: Sensor calls only after
  // executor return/join (or refusal before dispatch). Expiry/old generation may
  // revoke work, but cannot prohibit this disposal-only receipt or authorize work.
  var canceled=row.withStatus("CANCELLED");leases.update(canceled);return canceled;
 }
 @Transactional("transactionManager") public SensorPollLeaseController.View view(ResolvedSensorAuthority authority,UUID leaseId,Proof proof){
  if(authority==null||leaseId==null)throw refused();var scope=authority.scope();licensing.lockAuthority();associations.enter(scope.tenantId(),scope.sensorId());leases.lockTenant(scope.tenantId());var row=leases.find(scope.tenantId(),scope.sensorId(),leaseId).orElseThrow(SensorPollExecutionService::refused);
  var admitted=authorize(authority,row.grantId(),leaseId,proof);var grant=admitted.bound().grant();return new SensorPollLeaseController.View(row.leaseId(),row.grantId(),row.ownerId(),row.token(),row.fence(),row.slotDue(),row.expiresAt(),leases.now(),admitted.bound().assignment().assignmentId(),grant.assignmentGeneration(),admitted.bound().planChecksum(),row.tenantId(),row.sensorId(),row.entityId(),row.protocol(),grant.issuedAddress(),row.executionState(leases.now()));
 }
 @Transactional(value="transactionManager",readOnly=true) public java.util.Map<String,Object> admissionStatus(UUID tenant,String sensor){
  leases.requireTenant(tenant);
  var observations=leases.heldObservations(tenant,sensor,101);
  return java.util.Map.of("state","CORE_LEASE_REQUIRED","provider","POSTGRESQL",
   "observedAt",leases.now(),"unexpiredLeaseRecords",leases.countActive(tenant,sensor),
   "unresolvedPriorExecutionCustody",leases.countUnconfirmed(tenant,sensor),
   "heldLeaseRecords",observations.stream().limit(100).toList(),"heldLeaseRecordsTruncated",observations.size()>100,
   "executionOutcome","NOT_ESTABLISHED_BY_LEASE_RECORDS");
 }
 /** Matches existing Sensor FNV-1a length-prefixed phase v1, quantized to PG microseconds. */
 static Instant currentDue(RecurringAssignment a,Instant now){
  if(a.phaseVersion()!=1||a.cadenceMs()<1000)throw refused();long hash=0xcbf29ce484222325L;
  for(String value:List.of("1",a.tenantId().toString(),a.assignmentId(),a.entityId(),a.monitorDefinitionId())){
   byte[] text=value.getBytes(StandardCharsets.UTF_8);byte[] size=ByteBuffer.allocate(4).putInt(text.length).array();for(byte b:size){hash^=b&255;hash*=0x100000001b3L;}for(byte b:text){hash^=b&255;hash*=0x100000001b3L;}
  }
  long cadence=Math.multiplyExact(a.cadenceMs(),1_000_000L),phase=Long.remainderUnsigned(hash,cadence);
  long epoch=Math.addExact(Math.multiplyExact(now.getEpochSecond(),1_000_000_000L),now.getNano());long slot=Math.floorDiv(epoch-phase,cadence);long due=Math.addExact(Math.multiplyExact(slot,cadence),phase);return Instant.ofEpochSecond(Math.floorDiv(due,1_000_000_000L),Math.floorMod(due,1_000_000_000L)).truncatedTo(ChronoUnit.MICROS);
 }
 static SensorControlException refused(){return new SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","Poll execution lease unavailable");}
 static SensorControlException busy(){return new SensorControlException("ERR_POLL_LEASE_BUSY","Collection already leased or occurrence already claimed");}
}
