package com.platform.core.domain.discovery;
import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.sensorcontrol.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

/** Existing principal/certificate row locks fence each discovery lease transaction against revocation. */
@Service
public class DiscoveryExecutionService {
 private final SensorControlRepository sensors;
 private final DiscoveryService discovery;
 public DiscoveryExecutionService(SensorControlRepository sensors,DiscoveryService discovery){this.sensors=sensors;this.discovery=discovery;}
 private SensorCertificateCredential authorize(ResolvedSensorAuthority a){
  if(a==null)throw denied();
  var scope=a.scope();var principal=sensors.lockPrincipalForShare(scope.tenantId(),scope.sensorId());
  if(principal.status()!=SensorLifecycleStatus.ACTIVE||!SensorCapability.roleAllows(principal.role(),SensorCapability.DISCOVERY))throw denied();
  var cert=sensors.lockCredentialForShare(a.credentialId());
  if(!scope.tenantId().equals(cert.tenantId())||!scope.sensorId().equals(cert.sensorId())||!a.fingerprintSha256().equals(cert.fingerprintSha256())||!cert.isValidAt(Instant.now()))throw denied();
  return cert;
 }
 @Transactional("transactionManager") public Optional<DiscoveryService.DiscoveryTaskPayload> fetch(ResolvedSensorAuthority authority){var cert=authorize(authority);var result=discovery.fetchTaskForSensor(authority.scope().tenantId(),authority.scope().sensorId(),cert.notAfter());valid(cert);return result;}
 @Transactional("transactionManager") public Instant renew(ResolvedSensorAuthority authority,UUID request,long generation){var cert=authorize(authority);discovery.renewLease(authority.scope().tenantId(),authority.scope().sensorId(),request,generation);var result=discovery.capLease(authority.scope().tenantId(),request,generation,cert.notAfter());valid(cert);return result;}
 @Transactional("transactionManager") public DiscoveryService.ResultIngestOutcome submit(ResolvedSensorAuthority authority,UUID request,long generation,List<DiscoveryService.SensorEvidenceItem> items,String status,String reason){var cert=authorize(authority);var result=discovery.ingestResultsFromSensor(authority.scope().tenantId(),authority.scope().sensorId(),request,generation,items,status,reason);valid(cert);return result;}
 private static void valid(SensorCertificateCredential cert){if(!cert.isValidAt(Instant.now()))throw denied();}
 private static DomainException denied(){return new DomainException("SCOPE_NOT_AUTHORIZED","Current enrolled discovery Sensor authority is required");}
}
