package com.platform.core.domain.credential;

import com.platform.core.domain.discovery.*;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.persistence.DiscoveryRepository;
import com.platform.core.sensorcontrol.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** Revalidates enrolled identity and assignment while locks remain held through decryption. */
@Service
public class SensorCredentialResolutionService {
    private final SensorControlRepository sensors;
    private final DiscoveryRepository discovery;
    private final CredentialProfileService profiles;
    private final CredentialProfileRepository repository;
    public SensorCredentialResolutionService(SensorControlRepository sensors,DiscoveryRepository discovery,
            CredentialProfileService profiles,CredentialProfileRepository repository) {
        this.sensors=sensors;this.discovery=discovery;this.profiles=profiles;this.repository=repository;
    }
    public record Request(UUID requestId,long assignmentVersion,String target) {}
    public record Resolved(UUID tenantId,String sensorId,UUID requestId,long assignmentVersion,String profileRef,
            String target,Instant expiresAt,SnmpCredentialMaterial material) {
        @Override public String toString(){return "ResolvedCredential[REDACTED]";}
    }
    @Transactional("transactionManager")
    public Resolved resolveDiscovery(ResolvedSensorAuthority authority,Request input) {
        if(authority==null||input==null||input.requestId()==null||input.assignmentVersion()<1
                ||input.assignmentVersion()>9007199254740991L||input.target()==null||input.target().length()>512) throw CredentialProfileService.denied();
        var scope=authority.scope();UUID tenant=scope.tenantId();String sensor=scope.sensorId();
        var principal=sensors.lockPrincipalForShare(tenant,sensor);
        if(principal.status()!=SensorLifecycleStatus.ACTIVE||!SensorCapability.roleAllows(principal.role(),SensorCapability.SNMP)
                ||!SensorCapability.roleAllows(principal.role(),SensorCapability.DISCOVERY)) throw CredentialProfileService.denied();
        var credential=sensors.lockCredentialForShare(authority.credentialId());
        if(!tenant.equals(credential.tenantId())||!sensor.equals(credential.sensorId())
                ||!authority.fingerprintSha256().equals(credential.fingerprintSha256())||!credential.isValidAt(Instant.now())) throw CredentialProfileService.denied();
        var assigned=discovery.findAssignedForUpdate(tenant,sensor,input.requestId()).orElseThrow(CredentialProfileService::denied);
        var task=assigned.request();
        com.platform.core.domain.discovery.DiscoveryService.requireLiveLease(assigned,Instant.now());
        if(!tenant.equals(task.tenantId())||!sensor.equals(task.assignedSensorId())||task.status()!=DiscoveryStatus.RUNNING
                ||assigned.assignmentVersion()!=input.assignmentVersion()||!task.requestedMethods().contains(DiscoveryMethod.SNMP)
                ||task.timeoutMs()<1||!discovery.listTargets(tenant,input.requestId()).stream().anyMatch(t->input.target().equals(t.targetAddress()))) throw CredentialProfileService.denied();
        UUID profileId=CredentialProfileService.parseReference(task.credentialProfileRef());
        var snapshot=profiles.activeSnapshot(tenant,profileId,CredentialProfileRepository.Lock.SHARE);
        if(!snapshot.profile().allowedSensorIds().contains(sensor)) throw CredentialProfileService.denied();
        Instant now=Instant.now();Instant expiry=now.plusMillis(task.timeoutMs());
        if(assigned.leaseExpiresAt().isBefore(expiry))expiry=assigned.leaseExpiresAt();
        if(credential.notAfter().isBefore(expiry)) expiry=credential.notAfter();
        if(!credential.isValidAt(now)||!expiry.isAfter(now)) throw CredentialProfileService.denied();
        var material=profiles.unseal(snapshot);
        // The held certificate/profile/assignment locks prevent concurrent revocation or reassignment.
        if(!expiry.isAfter(Instant.now())) throw CredentialProfileService.denied();
        repository.audit(snapshot.profile(),"RESOLVE_DISCOVERY",sensor,input.requestId()+":"+input.assignmentVersion(),now);
        return new Resolved(tenant,sensor,input.requestId(),input.assignmentVersion(),profileId.toString(),input.target(),expiry,material);
    }
}
