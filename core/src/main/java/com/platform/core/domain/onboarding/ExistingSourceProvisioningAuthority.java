package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileRepository;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.sensorcontrol.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** Production preflight diagnostics backed only by currently implemented authority.
 * Missing licence/profile/storage/capacity/device validators are explicit blockers,
 * not synthetic reservations. No discovery success or static configuration grants activation.
 * A complete provider must replace this adapter under separately reviewed integration;
 * multiple providers keep the existing getIfUnique() admission fail-closed.
 */
@Service
public class ExistingSourceProvisioningAuthority implements ProvisioningAuthority {
    private final SensorControlRepository sensors;
    private final CredentialProfileRepository credentials;
    public ExistingSourceProvisioningAuthority(SensorControlRepository sensors,CredentialProfileRepository credentials){this.sensors=sensors;this.credentials=credentials;}

    @Override
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=ProvisioningAuthority.Blocked.class)
    public Reservation inspect(OnboardingCandidate candidate,Selection selection) {
        // Parent activation holds tenant/candidate first. Existing Sensor then profile SHARE
        // locks preserve canonical credential-writer ordering; no network or decryption occurs.
        var unavailable=EnumSet.of(Requirement.ENTITLEMENT,Requirement.MONITORING_PROFILE,
                Requirement.CORE_STORAGE,Requirement.SENSOR_STORAGE,Requirement.SENSOR_CAPACITY,
                Requirement.DEVICE_PREFLIGHT);
        SensorPrincipal sensor=null;
        try {sensor=sensors.lockPrincipalForShare(candidate.tenantId(),selection.sensorId());}
        catch(SensorControlException ex){
            if(!SensorControlException.ERR_SENSOR_NOT_FOUND.equals(ex.getCode()))throw ex;
        }
        boolean validSensor=sensor!=null && candidate.tenantId().equals(sensor.tenantId())
                && selection.sensorId().equals(sensor.sensorId()) && sensor.status()==SensorLifecycleStatus.ACTIVE
                && (candidate.proposedSiteId()==null || candidate.proposedSiteId().equals(sensor.siteId()))
                && (sensor.allowAllTenantEntities() || sensors.listAllowedEntityIds(candidate.tenantId(),sensor.sensorId()).contains(candidate.entityId()));
        if(!validSensor)unavailable.add(Requirement.SENSOR_ASSIGNMENT);
        // Without the authoritative profile we cannot infer that a credential is unnecessary.
        if(!validSensor || selection.credentialProfileRef()==null)unavailable.add(Requirement.CREDENTIAL);
        else {
            UUID id=CredentialProfileService.parseReference(selection.credentialProfileRef());
            var snapshot=credentials.find(candidate.tenantId(),id,CredentialProfileRepository.Lock.SHARE);
            if(snapshot.isEmpty())unavailable.add(Requirement.CREDENTIAL);
            else {
                var profile=snapshot.get().profile();
                if(!candidate.tenantId().equals(profile.tenantId()) || !id.equals(profile.profileId())
                        || !"ACTIVE".equals(profile.status()) || !"SNMP".equals(profile.type())
                        || !profile.allowedSensorIds().contains(sensor.sensorId()))unavailable.add(Requirement.CREDENTIAL);
            }
        }
        // Positive metadata is insufficient for profile-specific execution, secret usability,
        // live device preflight or actual capacity reservations. Never fabricate a generation.
        throw new Blocked(List.copyOf(unavailable));
    }

    @Override
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
    public void install(OnboardingCandidate candidate,Selection selection,Reservation reservation) {
        throw new DomainException("PROVISIONING_AUTHORITY_UNAVAILABLE","Authoritative entitlement, profile and capacity reservation integration is required");
    }
}
