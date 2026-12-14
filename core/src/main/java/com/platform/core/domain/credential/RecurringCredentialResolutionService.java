package com.platform.core.domain.credential;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.sensorcontrol.pollgrant.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.UUID;
/** Existing secret broker, used only under authenticated live exclusive execution custody. */
@Service
public class RecurringCredentialResolutionService {
 private final SensorPollExecutionService execution;private final CredentialProfileService profiles;private final CredentialProfileRepository repository;
 public RecurringCredentialResolutionService(SensorPollExecutionService execution,CredentialProfileService profiles,CredentialProfileRepository repository){this.execution=execution;this.profiles=profiles;this.repository=repository;}
 public record Resolved(UUID grantId,UUID leaseId,UUID ownerId,long assignmentGeneration,String planChecksum,String target,Instant expiresAt,SnmpCredentialMaterial material){@Override public String toString(){return "RecurringCredential[REDACTED]";}}
 @Transactional("transactionManager") public Resolved resolve(ResolvedSensorAuthority authority,UUID grantId,UUID leaseId,UUID ownerId,UUID token){
  var proof=new SensorPollExecutionService.Proof(ownerId,token);var admitted=execution.authorize(authority,grantId,leaseId,proof);var a=admitted.bound().assignment();
  if(!"SNMP".equals(a.protocol()))throw CredentialProfileService.denied();
  var snapshot=profiles.activeSnapshot(authority.scope().tenantId(),CredentialProfileService.parseReference(a.credentialProfileRef()),CredentialProfileRepository.Lock.SHARE);
  if(!snapshot.profile().allowedSensorIds().contains(authority.scope().sensorId()))throw CredentialProfileService.denied();
  if(!snapshot.profile().tenantId().equals(authority.scope().tenantId())||!snapshot.profile().profileId().equals(CredentialProfileService.parseReference(a.credentialProfileRef())))throw CredentialProfileService.denied();
  var material=profiles.unseal(snapshot);
  if(!com.platform.core.domain.recurring.RecurringScheduleBounds.parseAndValidateSnmpParams(a.protocolParamsJson()).version().equals(material.version()))throw CredentialProfileService.denied();
  // Recheck after decrypt/profile waits, retaining all locks through response construction.
  admitted=execution.authorize(authority,grantId,leaseId,proof);
  repository.audit(snapshot.profile(),"RESOLVE_RECURRING",authority.scope().sensorId(),leaseId.toString(),Instant.now());
  return new Resolved(grantId,leaseId,ownerId,admitted.bound().grant().assignmentGeneration(),admitted.bound().planChecksum(),admitted.bound().grant().issuedAddress(),admitted.lease().expiresAt(),material);
 }
}
