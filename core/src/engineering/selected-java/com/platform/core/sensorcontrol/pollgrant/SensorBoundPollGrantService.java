package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.domain.inventory.ManagementEndpointState;
import com.platform.core.domain.recurring.*;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.sensorcontrol.*;
import com.platform.core.sensorcontrol.incarnation.*;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** Current bound-grant eligibility, never process-slot ownership or historical telemetry admission. */
public class SensorBoundPollGrantService {
    public record BoundGrant(SensorPollGrant grant, SensorExecutionIncarnation incarnation,
            RecurringAssignment assignment, String planChecksum) {}
    private final SensorPollGrantAccess access;
    private final SensorPollGrantBindingRepository bindings;
    private final SensorExecutionIncarnationRepository incarnations;
    private final EntityManagementEndpointRepository endpoints;
    private final SensorControlRepository sensors;
    private final Clock clock;
    private final EngineeringGrantAssociations associations;
    public SensorBoundPollGrantService(SensorPollGrantAccess access,SensorPollGrantBindingRepository bindings,
            SensorExecutionIncarnationRepository incarnations,EntityManagementEndpointRepository endpoints,
            SensorControlRepository sensors,EngineeringGrantAssociations associations) {
        this(access,bindings,incarnations,endpoints,sensors,Clock.systemUTC(),associations);
    }
    SensorBoundPollGrantService(SensorPollGrantAccess access,SensorPollGrantBindingRepository bindings,
            SensorExecutionIncarnationRepository incarnations,EntityManagementEndpointRepository endpoints,
            SensorControlRepository sensors,Clock clock,EngineeringGrantAssociations associations) {
        this.associations=Objects.requireNonNull(associations);
        this.access=Objects.requireNonNull(access);this.bindings=Objects.requireNonNull(bindings);
        this.incarnations=Objects.requireNonNull(incarnations);this.endpoints=Objects.requireNonNull(endpoints);
        this.sensors=Objects.requireNonNull(sensors);this.clock=Objects.requireNonNull(clock);
    }
    @Transactional("transactionManager")
    public BoundGrant requireBoundGrant(ResolvedSensorAuthority authority,UUID grantId) {
        if(authority==null||grantId==null) throw denied();
        var scope=authority.scope();
        // Existing recurring mutation order is tenant -> Sensor. Never invert it.
        // A1b: context boundary (deployment, trust, tenant, head) precedes it.
        var context=associations.enter(scope.tenantId(),scope.sensorId());
        bindings.lockTenant(scope.tenantId());
        var eligible=access.evaluateForNewExecution(new SensorPollGrantAccess.LookupRequest(authority,grantId));
        if(!eligible.eligible()) throw denied();
        var grant=eligible.grant();
        if(!grantId.equals(grant.grantId())||!scope.tenantId().equals(grant.tenantId())||!scope.sensorId().equals(grant.sensorId())) throw denied();
        var binding=bindings.findForShare(scope.tenantId(),scope.sensorId(),grantId).orElseThrow(SensorBoundPollGrantService::denied);
        if(!grantId.equals(binding.grantId())||!scope.tenantId().equals(binding.tenantId())
                ||!scope.sensorId().equals(binding.sensorId())||grant.assignmentGeneration()!=binding.assignmentGeneration()) throw denied();
        var result=validateCandidate(authority,grant,binding);
        associations.requireCurrent(context,grantId,null,scope.sensorId());
        return result;
    }

    /** Explicit trusted Core planning call; creates no grant, incarnation, window or admission. */
    @Transactional("transactionManager")
    public BoundGrant bindIssuedGrant(ResolvedSensorAuthority authority,UUID grantId,String assignmentId,String planChecksum) {
        if(authority==null||grantId==null||assignmentId==null||assignmentId.isBlank()||assignmentId.length()>128
                ||planChecksum==null||!planChecksum.matches("[a-f0-9]{64}")) throw denied();
        var scope=authority.scope();
        var context=associations.enter(scope.tenantId(),scope.sensorId());
        bindings.lockTenant(scope.tenantId());
        var eligible=access.evaluateForNewExecution(new SensorPollGrantAccess.LookupRequest(authority,grantId));
        if(!eligible.eligible()) throw denied();
        var grant=eligible.grant();
        if(!grantId.equals(grant.grantId())||!scope.tenantId().equals(grant.tenantId())||!scope.sensorId().equals(grant.sensorId())) throw denied();
        var current=incarnations.findActiveForShare(scope.tenantId(),scope.sensorId()).orElseThrow(SensorBoundPollGrantService::denied);
        var binding=new SensorPollGrantBindingRepository.Binding(grantId,scope.tenantId(),scope.sensorId(),
                current.incarnationId(),current.incarnationGeneration(),assignmentId,grant.assignmentGeneration(),planChecksum);
        var result=validateCandidate(authority,grant,binding);
        try {bindings.insertBinding(binding);} catch(org.springframework.dao.DataIntegrityViolationException ex) {
            throw new SensorControlException("ERR_POLL_GRANT_BINDING_CONFLICT","Poll grant binding already exists or is inconsistent");
        }
        associations.bound(context,result.grant(),assignmentId,planChecksum);
        return result;
    }

    private BoundGrant validateCandidate(ResolvedSensorAuthority authority,SensorPollGrant grant,SensorPollGrantBindingRepository.Binding binding) {
        var scope=authority.scope();
        var incarnation=incarnations.findActiveForShare(scope.tenantId(),scope.sensorId()).orElseThrow(SensorBoundPollGrantService::denied);
        if(grant.issuedAt().isBefore(incarnation.activatedAt())
                ||incarnation.status()!=SensorExecutionIncarnation.Status.ACTIVE
                ||!binding.incarnationId().equals(incarnation.incarnationId())
                ||binding.incarnationGeneration()!=incarnation.incarnationGeneration()
                ||!scope.tenantId().equals(incarnation.tenantId())||!scope.sensorId().equals(incarnation.sensorId())) throw denied();
        var assignment=bindings.lockCurrentAssignment(binding).orElseThrow(SensorBoundPollGrantService::denied);
        var principal=sensors.findPrincipalByTenantAndId(scope.tenantId(),scope.sensorId()).orElseThrow(SensorBoundPollGrantService::denied);
        var capability=grant.protocol()==SensorPollGrant.Protocol.SNMP?SensorCapability.SNMP:SensorCapability.ICMP;
        if(!SensorCapability.roleAllows(principal.role(),capability)||principal.status()!=SensorLifecycleStatus.ACTIVE
                ||!scope.tenantId().equals(principal.tenantId())||!scope.sensorId().equals(principal.sensorId())
                ||!scope.tenantId().equals(assignment.tenantId())||!scope.sensorId().equals(assignment.sensorId())
                ||!binding.assignmentId().equals(assignment.assignmentId())||!grant.entityId().toString().equals(assignment.entityId())
                ||!grant.protocol().name().equals(assignment.protocol())||!"NETWORK_POLL".equals(assignment.executionClass())
                ||!grant.profilePlanId().equals(assignment.monitorDefinitionId())||!grant.profilePlanVersion().equals(binding.planChecksum())) throw denied();
        if(!bindings.lockActiveEntity(scope.tenantId(),grant.entityId())) throw denied();
        var endpoint=endpoints.findByTenantEntityAndIdForShare(scope.tenantId(),grant.entityId(),grant.endpointId())
                .orElseThrow(SensorBoundPollGrantService::denied);
        String target="SNMP".equals(assignment.protocol())
                ?RecurringScheduleBounds.parseAndValidateSnmpParams(assignment.protocolParamsJson()).target()
                :RecurringScheduleBounds.parseIcmp(assignment.protocolParamsJson()).target();
        if(!endpoint.tenantId().equals(scope.tenantId())||!endpoint.entityId().equals(grant.entityId())
                ||!endpoint.endpointId().equals(grant.endpointId())||endpoint.state()!=ManagementEndpointState.ACTIVE||!endpoint.primary()
                ||!grant.issuedAddress().equals(endpoint.address())||!target.equals(endpoint.address())
                ||!grant.issuedAddressType().name().equals(endpoint.addressType().name())) throw denied();
        // A window/credential can expire while waiting for later locks: recheck at final custody.
        Instant now=clock.instant();
        var credential=sensors.lockCredentialForShare(authority.credentialId());
        if(now==null||now.isBefore(grant.windowStart())||now.isAfter(grant.windowEnd())
                ||credential.status()!=SensorCredentialStatus.ACTIVE||!credential.isValidAt(now)
                ||!credential.credentialId().equals(authority.credentialId())
                ||!credential.fingerprintSha256().equals(authority.fingerprintSha256())
                ||!credential.tenantId().equals(scope.tenantId())||!credential.sensorId().equals(scope.sensorId())) throw denied();
        return new BoundGrant(grant,incarnation,assignment,binding.planChecksum());
    }
    /** No persisted exclusive execution slot/policy is selected by this binding snapshot. */
    public BoundGrant requireExecutionAuthorizedBoundGrant(ResolvedSensorAuthority authority, UUID grantId) {
        throw new SensorControlException("ERR_POLL_EXECUTION_ADMISSION_UNAVAILABLE",
                "Exclusive poll execution admission is unavailable");
    }

    private SensorPollExecutionService execution;
    void configureExecution(SensorPollExecutionService service) {this.execution=Objects.requireNonNull(service);}
    @Transactional("transactionManager")
    public BoundGrant requireExecutionAuthorizedBoundGrant(ResolvedSensorAuthority authority,UUID grantId,UUID leaseId,UUID ownerId,UUID token) {
        if(execution==null) throw new SensorControlException("ERR_POLL_EXECUTION_ADMISSION_UNAVAILABLE","Poll execution admission unavailable");
        return execution.authorize(authority,grantId,leaseId,new SensorPollExecutionService.Proof(ownerId,token)).bound();
    }

    private static SensorControlException denied() {
        return new SensorControlException("ERR_BOUND_POLL_GRANT_UNAVAILABLE","Bound poll grant is unavailable");
    }
}
