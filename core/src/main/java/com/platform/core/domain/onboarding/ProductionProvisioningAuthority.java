package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EntitlementAdmissionService;
import com.platform.core.domain.provisioningprofile.*;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** One activation transaction: no commercial proof can replace technical evidence or vice versa. */
@Service
public class ProductionProvisioningAuthority implements ProvisioningAuthority {
    private final MonitoringProfileService profiles;
    private final ProvisioningCapacityService capacity;
    private final ProvisioningDevicePreflightService device;
    private final ProvisioningAssignmentInstaller installer;
    private final EntitlementAdmissionService licensing;
    private final CoreProvisioningResourceProbe coreProbe;
    private final EntityManagementEndpointRepository endpoints;
    private final NamedParameterJdbcTemplate jdbc;
    public ProductionProvisioningAuthority(MonitoringProfileService profiles,ProvisioningCapacityService capacity,
            ProvisioningDevicePreflightService device,ProvisioningAssignmentInstaller installer,EntitlementAdmissionService licensing,
            CoreProvisioningResourceProbe coreProbe,EntityManagementEndpointRepository endpoints,NamedParameterJdbcTemplate jdbc){
        this.profiles=profiles;this.capacity=capacity;this.device=device;this.installer=installer;this.licensing=licensing;this.coreProbe=coreProbe;this.endpoints=endpoints;this.jdbc=jdbc;
    }
    @Override public void beforeTenantLock(){
        try {licensing.lockAuthority();}
        catch(DomainException missing){if(!"LICENCE_TRUST_UNAVAILABLE".equals(missing.getCode()))throw missing;}
    }
    @Override
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=Blocked.class)
    public Reservation inspect(OnboardingCandidate candidate,Selection selection){
        MonitoringProfileService.ProfileSnapshot profile;
        try {profile=profiles.lockedProfile(candidate.tenantId(),selection.profileId(),selection.profileVersion());}
        catch(DomainException ex){if("PROFILE_UNAVAILABLE".equals(ex.getCode())||Set.of("WORKLOAD_MODEL_UNAVAILABLE","WORKLOAD_PLAN_UNQUALIFIED","WORKLOAD_MEASUREMENT_STALE").contains(ex.getCode()))throw new Blocked(Requirement.MONITORING_PROFILE,ex.getCode());throw ex;}
        var endpoint=endpoints.findActivePrimary(candidate.tenantId(),candidate.entityId())
                .orElseThrow(()->new Blocked(Requirement.DEVICE_PREFLIGHT,"ENDPOINT_UNAVAILABLE"));
        endpoint=endpoints.findByTenantEntityAndIdForShare(candidate.tenantId(),candidate.entityId(),endpoint.endpointId())
                .orElseThrow(()->new Blocked(Requirement.DEVICE_PREFLIGHT,"ENDPOINT_CHANGED"));
        if(!endpoint.primary()||endpoint.state()!=com.platform.core.domain.inventory.ManagementEndpointState.ACTIVE
                ||!candidate.targetAddress().equals(endpoint.address()))throw new Blocked(Requirement.DEVICE_PREFLIGHT,"ENDPOINT_CHANGED");
        var planned=profile.bind(candidate.entityId(),endpoint.address(),selection.credentialProfileRef());
        var proof=device.require(candidate,selection,planned,profile.maximumPreflightAge(),now());
        EntitlementAdmissionService.Admission entitlement;
        try {entitlement=licensing.inspectForProfile(candidate.tenantId(),candidate.entityId(),profile.profileId(),profile.version());}
        catch(DomainException ex){if(ex.getCode().startsWith("LICENCE_"))throw new Blocked(Requirement.ENTITLEMENT,ex.getCode());throw ex;}
        coreProbe.refresh(candidate.tenantId(),selection.sensorId(),profile);
        ProvisioningCapacityService.CapacityReservation technical;
        try {technical=capacity.preview(candidate.tenantId(),candidate.entityId(),selection.sensorId(),profile,"provisioning-preflight");}
        catch(DomainException ex){if(ex.getCode().startsWith("CAPACITY_")||Set.of("WORKLOAD_MODEL_UNAVAILABLE","WORKLOAD_PLAN_UNQUALIFIED","WORKLOAD_MEASUREMENT_STALE","WORKLOAD_MEASUREMENT_REQUIRED").contains(ex.getCode()))throw new Blocked(Requirement.SENSOR_CAPACITY,ex.getCode());throw ex;}
        Instant until=List.of(proof.validUntil(),technical.validUntil(),entitlement.validUntil()).stream().min(Instant::compareTo).orElseThrow();
        var evidence=new ArrayList<Evidence>();
        for(var requirement:Requirement.values()){
            String ref=switch(requirement){
                case ENTITLEMENT -> "grants:"+entitlement.deploymentHash()+":"+entitlement.tenantHash();
                case MONITORING_PROFILE -> "profile:"+profile.profileId()+":"+profile.version()+":"+profile.digest();
                case CORE_STORAGE,SENSOR_STORAGE,SENSOR_CAPACITY -> technical.reference();
                default -> proof.reference();
            };
            evidence.add(new Evidence(candidate.tenantId(),candidate.entityId(),requirement,ref,until));
        }
        return new Reservation(candidate.tenantId(),candidate.entityId(),selection.sensorId(),proof.installedGeneration(),evidence);
    }
    @Override
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
    public void install(OnboardingCandidate candidate,Selection selection,Reservation reservation){
        var profile=profiles.lockedProfile(candidate.tenantId(),selection.profileId(),selection.profileVersion());
        String profileRef="profile:"+profile.profileId()+":"+profile.version()+":"+profile.digest();
        if(reservation.evidence().stream().noneMatch(e->e.requirement()==Requirement.MONITORING_PROFILE&&profileRef.equals(e.reference())))
            throw new DomainException("PREFLIGHT_PROFILE_CHANGED","Exact preflight profile evidence required");
        var planned=profile.bind(candidate.entityId(),candidate.targetAddress(),selection.credentialProfileRef());
        var proof=device.require(candidate,selection,planned,profile.maximumPreflightAge(),now());
        if(proof.installedGeneration()!=reservation.generation())throw new DomainException("STALE_VERSION","Sensor generation changed during activation");
        var commercial=licensing.inspectForProfile(candidate.tenantId(),candidate.entityId(),profile.profileId(),profile.version());
        String grantRef="grants:"+commercial.deploymentHash()+":"+commercial.tenantHash();
        if(reservation.evidence().stream().noneMatch(e->e.requirement()==Requirement.ENTITLEMENT&&grantRef.equals(e.reference())))
            throw new DomainException("LICENCE_GRANT_REPLACED","Exact effective preflight grant evidence required");
        var usage=licensing.reserve(commercial,candidate.candidateId()+":"+candidate.revision(),"provisioning-activation");
        capacity.reserve(candidate.tenantId(),candidate.entityId(),selection.sensorId(),profile,"provisioning-activation");
        installer.install(candidate,selection,proof,planned);
        jdbc.update("INSERT INTO platform.monitoring_profile_assignment(tenant_id,entity_id,profile_id,profile_version_no,assignment_mode,assigned_by) VALUES(:tenant,:entity,:profile,:version,'EXPLICIT_PROFILE',:actor)",
                Map.of("tenant",candidate.tenantId(),"entity",candidate.entityId(),"profile",profile.profileId(),"version",profile.version(),"actor","provisioning-activation"));
        capacity.activate(candidate.tenantId(),candidate.entityId(),"provisioning-activation");
        licensing.activate(usage,"provisioning-activation");
        Instant until=reservation.evidence().stream().map(Evidence::validUntil).min(Instant::compareTo).orElseThrow();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void beforeCommit(boolean readOnly){if(!until.isAfter(now()))throw new DomainException("PREFLIGHT_AUTHORITY_EXPIRED","Activation prerequisites expired before commit");}
        });
    }
    private Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),Timestamp.class).toInstant();}
}
