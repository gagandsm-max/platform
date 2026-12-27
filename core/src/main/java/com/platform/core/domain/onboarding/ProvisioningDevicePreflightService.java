package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.*;
import com.platform.core.domain.credential.CredentialProfileRepository;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.persistence.SensorRecurringAssignmentRepository;
import com.platform.core.sensorcontrol.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.time.*;
import java.util.*;

/** Reuses actual, fenced Sensor discovery execution. Browser assertions never supply probe proof.
 * Caller holds tenant/candidate locks; Sensor UPDATE and credential SHARE locks survive to commit.
 * This is compatibility/preflight evidence, not a claim that every monitoring OID is supported. */
@Service
public class ProvisioningDevicePreflightService {
    public record Verified(long currentGeneration,long installedGeneration,String reference,Instant validUntil) {}
    public record ProtocolProof(String protocol,Instant observedAt,Instant claimedAt,String credentialRef) {}
    private final SensorControlRepository sensors;
    private final CredentialProfileRepository credentials;
    private final SensorRecurringAssignmentRepository assignments;
    private final NamedParameterJdbcTemplate jdbc;
    public ProvisioningDevicePreflightService(SensorControlRepository sensors,CredentialProfileRepository credentials,
            SensorRecurringAssignmentRepository assignments,NamedParameterJdbcTemplate jdbc) {
        this.sensors=sensors;this.credentials=credentials;this.assignments=assignments;this.jdbc=jdbc;
    }

    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=ProvisioningAuthority.Blocked.class)
    public Verified require(OnboardingCandidate candidate,ProvisioningAuthority.Selection selection,
            List<SensorRecurringAssignmentService.AssignmentInput> planned,Duration maximumEvidenceAge,Instant now) {
        Set<String> protocols=new HashSet<>();
        Set<Integer> ports=new HashSet<>();
        Set<String> versions=new HashSet<>();
        if(planned==null||planned.isEmpty())throw new DomainException("VALIDATION_FAILED","Bound monitoring assignments are required");
        for(var input:planned) {
            if(input==null||!candidate.entityId().toString().equals(input.entityId()))throw new DomainException("VALIDATION_FAILED","Preflight assignment belongs to another entity");
            protocols.add(input.protocol());
            if("SNMP".equals(input.protocol())) {
                var snmp=input.snmp()!=null?RecurringScheduleBounds.requireSnmp(input.snmp()):RecurringScheduleBounds.parseAndValidateSnmpParams(input.protocolParamsJson());
                if(!candidate.targetAddress().equals(snmp.target())||!Objects.equals(selection.credentialProfileRef(),input.credentialProfileRef()))throw blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT);
                ports.add(snmp.port());
                versions.add(snmp.version());
            } else if("ICMP".equals(input.protocol())) {
                var icmp=input.icmp()!=null?input.icmp():RecurringScheduleBounds.parseIcmp(input.protocolParamsJson());
                if(!candidate.targetAddress().equals(icmp.target()))throw blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT);
            }
        }
        validatePolicy(protocols,maximumEvidenceAge);
        // Current discovery executes one SNMP port per target; never infer another port's success.
        if(ports.size()>1||versions.size()>1)throw blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT);
        int snmpPort=ports.stream().findFirst().orElse(161);
        SensorPrincipal sensor;
        try {sensor=sensors.lockPrincipalForUpdate(candidate.tenantId(),selection.sensorId());}
        catch(SensorControlException e){if(SensorControlException.ERR_SENSOR_NOT_FOUND.equals(e.getCode()))throw blocked(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT);throw e;}
        if(!compatible(candidate,selection,sensor,protocols) || (!sensor.allowAllTenantEntities()
                && !sensors.listAllowedEntityIds(candidate.tenantId(),sensor.sensorId()).contains(candidate.entityId())))
            throw blocked(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT);
        var certificateExpiries=jdbc.query("SELECT not_after FROM platform.sensor_certificate_credential WHERE tenant_id=:tenant AND sensor_id=:sensor AND status='ACTIVE' AND not_before<=:now AND not_after>:now FOR SHARE",
                new MapSqlParameterSource("tenant",candidate.tenantId()).addValue("sensor",sensor.sensorId()).addValue("now",java.sql.Timestamp.from(now)),
                (rs,n)->rs.getTimestamp("not_after").toInstant());
        Instant certificateExpiry=certificateExpiries.stream().min(Instant::compareTo)
                .orElseThrow(()->blocked(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT));
        Instant credentialChanged=null;
        if(protocols.contains("SNMP")) {
            if(selection.credentialProfileRef()==null)throw blocked(ProvisioningAuthority.Requirement.CREDENTIAL);
            var profile=credentials.find(candidate.tenantId(),CredentialProfileService.parseReference(selection.credentialProfileRef()),CredentialProfileRepository.Lock.SHARE)
                    .orElseThrow(()->blocked(ProvisioningAuthority.Requirement.CREDENTIAL)).profile();
            if(!"ACTIVE".equals(profile.status())||!"SNMP".equals(profile.type())||!profile.allowedSensorIds().contains(sensor.sensorId()))
                throw blocked(ProvisioningAuthority.Requirement.CREDENTIAL);
            if(!versions.contains(profile.nonsecretParameters().get("version")))throw blocked(ProvisioningAuthority.Requirement.CREDENTIAL);
            credentialChanged=profile.updatedAt();
        } else if(selection.credentialProfileRef()!=null)throw blocked(ProvisioningAuthority.Requirement.CREDENTIAL);
        if(candidate.discoveryCandidateId()==null)throw blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT);
        var params=new MapSqlParameterSource("tenant",candidate.tenantId()).addValue("candidate",candidate.discoveryCandidateId())
                .addValue("target",candidate.targetAddress()).addValue("sensor",sensor.sensorId())
                .addValue("credential",selection.credentialProfileRef()).addValue("snmpPort",snmpPort);
        // Only current COMPLETED generation and its ACCEPTED, matching immutable receipt qualify.
        // Historical stale receipts and legacy requests without execution claims cannot qualify.
        var proofs=jdbc.query("""
            SELECT e.protocol,e.observed_at,c.claimed_at,c.scope_json->>'credentialProfileRef' AS credential_ref,
                   r.request_id,r.assignment_version,rr.receipt_id
              FROM platform.discovery_candidate dc
              JOIN platform.discovery_request r ON r.tenant_id=dc.tenant_id AND r.request_id=dc.request_id
              JOIN platform.discovery_execution_claim c ON c.tenant_id=r.tenant_id AND c.request_id=r.request_id
                   AND c.assignment_version=r.assignment_version AND c.sensor_id=r.assigned_sensor_id
              JOIN platform.discovery_result_receipt rr ON rr.tenant_id=c.tenant_id AND rr.request_id=c.request_id
                   AND rr.assignment_version=c.assignment_version AND rr.sensor_id=c.sensor_id
              JOIN platform.discovery_target t ON t.tenant_id=r.tenant_id AND t.request_id=r.request_id AND t.target_address=dc.target_address
              JOIN platform.discovery_evidence e ON e.tenant_id=t.tenant_id AND e.request_id=t.request_id AND e.target_id=t.target_id AND e.sensor_id=c.sensor_id
             WHERE dc.tenant_id=:tenant AND dc.candidate_id=:candidate AND dc.target_address=:target
               AND r.assigned_sensor_id=:sensor AND r.status='COMPLETED' AND rr.disposition='ACCEPTED'
               AND r.result_sha256=rr.result_sha256 AND dc.conflict_detected=false
               AND c.scope_json->'targets' @> jsonb_build_array(CAST(:target AS text))
               AND c.scope_json->'methods' @> jsonb_build_array(e.protocol)
               AND r.credential_profile_ref IS NOT DISTINCT FROM (c.scope_json->>'credentialProfileRef')
               AND e.status='SUCCESS' AND e.reachability_kind='OBSERVED'
               AND ((e.protocol='SNMP' AND e.method='GET_IDENTITY' AND e.attributes_json<>'{}'::jsonb
                     AND r.snmp_port=:snmpPort AND c.scope_json->>'snmpPort'=CAST(r.snmp_port AS text)
                     AND EXISTS(SELECT 1 FROM platform.credential_profile cp JOIN platform.credential_profile_audit ca
                       ON ca.tenant_id=cp.tenant_id AND ca.profile_id=cp.profile_id AND ca.profile_revision=cp.revision
                       WHERE cp.tenant_id=r.tenant_id AND CAST(cp.profile_id AS text)=:credential
                         AND ca.action='RESOLVE_DISCOVERY' AND ca.actor_id=c.sensor_id
                         AND ca.operation_ref=CAST(r.request_id AS text)||':'||CAST(r.assignment_version AS text)
                         AND ca.occurred_at>=c.claimed_at AND ca.occurred_at<=e.observed_at))
                    OR (e.protocol='ICMP' AND e.method='ECHO' AND e.technical_code='ICMP_ECHO_REPLY'))
             FOR SHARE OF dc,r,c,rr,t,e
            """,params,(rs,n)->new ProofRow(new ProtocolProof(rs.getString("protocol"),rs.getTimestamp("observed_at").toInstant(),rs.getTimestamp("claimed_at").toInstant(),rs.getString("credential_ref")),
                    "discovery:"+rs.getString("request_id")+":"+rs.getLong("assignment_version")+":"+rs.getString("receipt_id")));
        Instant expiry=certificateExpiry.isBefore(now.plus(maximumEvidenceAge))?certificateExpiry:now.plus(maximumEvidenceAge);
        String reference=null;
        for(String protocol:protocols) {
            Instant changed=credentialChanged;
            var proof=proofs.stream().filter(p->protocol.equals(p.proof().protocol()) && fresh(p.proof(),selection.credentialProfileRef(),changed,sensor.updatedAt(),maximumEvidenceAge,now))
                    .findFirst().orElseThrow(()->blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT));
            Instant end=proof.proof().observedAt().plus(maximumEvidenceAge);
            if(end.isBefore(expiry))expiry=end;
            if(reference!=null&&!reference.equals(proof.reference()))throw blocked(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT);
            reference=proof.reference();
        }
        long generation=assignments.findStateForUpdate(candidate.tenantId(),sensor.sensorId())
                .map(com.platform.core.domain.recurring.RecurringState::desiredGeneration).orElse(0L);
        if(generation>=9007199254740991L)throw new DomainException("CONTROL_GENERATION_EXHAUSTED","Sensor desired generation is exhausted");
        return new Verified(generation,generation+1,reference,expiry);
    }
    static void validatePolicy(Set<String> protocols,Duration maximumEvidenceAge) {
        if(protocols==null||protocols.isEmpty()||!Set.of("SNMP","ICMP").containsAll(protocols)
                ||maximumEvidenceAge==null||maximumEvidenceAge.isNegative()||maximumEvidenceAge.isZero()
                ||maximumEvidenceAge.compareTo(Duration.ofDays(1))>0)
            throw new DomainException("VALIDATION_FAILED","Bounded explicit protocol preflight freshness is required");
    }
    static boolean compatible(OnboardingCandidate candidate,ProvisioningAuthority.Selection selection,SensorPrincipal sensor,Set<String> protocols) {
        return candidate.tenantId().equals(sensor.tenantId())&&selection.sensorId().equals(sensor.sensorId())
                && sensor.status()==SensorLifecycleStatus.ACTIVE
                && (candidate.proposedSiteId()==null||candidate.proposedSiteId().equals(sensor.siteId()))
                && protocols.stream().allMatch(p->SensorCapability.roleAllows(sensor.role(),SensorCapability.valueOf(p)));
    }
    static boolean fresh(ProtocolProof proof,String credentialRef,Instant credentialChanged,Instant sensorChanged,Duration maximumAge,Instant now) {
        return proof.observedAt()!=null && proof.claimedAt()!=null && !proof.observedAt().isAfter(now)
                && !proof.claimedAt().isAfter(proof.observedAt()) && !proof.claimedAt().isBefore(sensorChanged)
                && proof.observedAt().plus(maximumAge).isAfter(now)
                && (!"SNMP".equals(proof.protocol()) || (Objects.equals(credentialRef,proof.credentialRef())
                    && credentialRef!=null && credentialChanged!=null && !credentialChanged.isAfter(proof.claimedAt())));
    }
    private record ProofRow(ProtocolProof proof,String reference) {}
    private static ProvisioningAuthority.Blocked blocked(ProvisioningAuthority.Requirement requirement){return new ProvisioningAuthority.Blocked(List.of(requirement));}
}
