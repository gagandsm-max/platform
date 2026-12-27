package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Repository;
import java.security.*;
import java.time.Instant;
import java.util.*;

@Repository
public class ProvisioningRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    public ProvisioningRepository(NamedParameterJdbcTemplate jdbc,ObjectMapper json){this.jdbc=jdbc;this.json=json.copy().findAndRegisterModules().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);}
    public Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),java.sql.Timestamp.class).toInstant();}
    public record Saved(String hash,ProvisioningPreflightService.Result result) {}
    public Optional<Saved> find(UUID tenant,String key){
        return jdbc.query("SELECT * FROM platform.provisioning_request WHERE tenant_id=:tenant AND idempotency_key=:key",Map.of("tenant",tenant,"key",key),(rs,n)->{
            try{return new Saved(rs.getString("request_sha256"),new ProvisioningPreflightService.Result(rs.getObject("request_id",UUID.class),rs.getObject("candidate_id",UUID.class),rs.getLong("after_revision"),rs.getString("state"),json.readValue(rs.getString("blockers"),new TypeReference<List<String>>(){})));}
            catch(JsonProcessingException ex){throw new DomainException("DATABASE_UNAVAILABLE","Provisioning receipt could not be decoded");}
        }).stream().findFirst();
    }
    public String hash(UUID candidate,ProvisioningPreflightService.Request input){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(Map.of("candidate",candidate,"input",input))));}
        catch(Exception ex){throw new DomainException("VALIDATION_FAILED","Provisioning request could not be encoded");}
    }
    /** Uncommitted staging only: canonical assignment validation reads this transaction's state.
     * Never publish lifecycle events here. Any later failure must roll this write back. */
    @org.springframework.transaction.annotation.Transactional(value="transactionManager",propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void stageEntity(OnboardingCandidate c) {
        if(jdbc.update("UPDATE platform.entity e SET lifecycle_state='ACTIVE',updated_at=now() WHERE e.tenant_id=:tenant AND e.entity_id=:entity AND e.lifecycle_state='DISCOVERED' AND EXISTS(SELECT 1 FROM platform.tenant t WHERE t.tenant_id=e.tenant_id AND t.status='ACTIVE') AND EXISTS(SELECT 1 FROM platform.entity_management_endpoint ep WHERE ep.tenant_id=e.tenant_id AND ep.entity_id=e.entity_id AND ep.is_primary=true AND ep.state='ACTIVE')",
            new MapSqlParameterSource("tenant",c.tenantId()).addValue("entity",c.entityId()))!=1)
            throw new DomainException("PREFLIGHT_ENTITY_UNVERIFIED","Tenant and discovered primary endpoint must remain valid");
    }
    @org.springframework.transaction.annotation.Transactional(value="transactionManager",propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void activate(OnboardingCandidate c,ProvisioningAuthority.Selection selection,ProvisioningAuthority.Reservation reservation){
        var p=new MapSqlParameterSource("tenant",c.tenantId()).addValue("entity",c.entityId()).addValue("candidate",c.candidateId()).addValue("revision",c.revision()).addValue("sensor",selection.sensorId()).addValue("generation",reservation.generation());
        // Positive physical assignment provenance is mandatory even if a provider returns evidence.
        var plans=jdbc.query("SELECT a.assignment_id FROM platform.sensor_recurring_assignment a JOIN platform.sensor_recurring_state st ON st.tenant_id=a.tenant_id AND st.sensor_id=a.sensor_id JOIN platform.sensor s ON s.tenant_id=a.tenant_id AND s.sensor_id=a.sensor_id WHERE a.tenant_id=:tenant AND a.sensor_id=:sensor AND a.entity_id=CAST(:entity AS text) AND st.desired_generation=:generation AND st.desired_checksum IS NOT NULL AND s.status='ACTIVE' FOR SHARE OF a,st,s",p,(rs,n)->rs.getString(1));
        if(plans.isEmpty())throw new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","No actual current monitoring assignment was installed");
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity AND lifecycle_state='ACTIVE')",p,Boolean.class)))
            throw new DomainException("PREFLIGHT_ENTITY_UNVERIFIED","Staged entity must remain valid in the activation transaction");
        if(jdbc.update("UPDATE platform.onboarding_candidate SET lifecycle_state='ACTIVE',revision=revision+1 WHERE tenant_id=:tenant AND candidate_id=:candidate AND revision=:revision AND lifecycle_state='PROVISIONING' AND identity_conflict_state='NONE'",p)!=1)
            throw new DomainException("STALE_VERSION","Candidate changed during activation");
    }
    @org.springframework.transaction.annotation.Transactional(value="transactionManager",propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void save(UUID tenant,OnboardingCandidate candidate,ProvisioningPreflightService.Request input,String key,String hash,String actor,ProvisioningPreflightService.Result result,ProvisioningAuthority.Reservation reservation){
        try {
            jdbc.update("INSERT INTO platform.provisioning_request(request_id,tenant_id,candidate_id,entity_id,source,state,input,blockers,assignment_mode,before_revision,after_revision,idempotency_key,request_sha256,actor_id,reason,authority_evidence,created_at) VALUES(:id,:tenant,:candidate,:entity,'ONBOARDING',:state,CAST(:input AS jsonb),CAST(:blockers AS jsonb),'EXPLICIT_PROFILE',:before,:after,:key,:hash,:actor,:reason,CAST(:evidence AS jsonb),now())",
                new MapSqlParameterSource("id",result.requestId()).addValue("tenant",tenant).addValue("candidate",candidate.candidateId()).addValue("entity",candidate.entityId()).addValue("state",result.state()).addValue("input",json.writeValueAsString(input.selection())).addValue("blockers",json.writeValueAsString(result.blockers())).addValue("before",candidate.revision()).addValue("after",result.candidateRevision()).addValue("key",key).addValue("hash",hash).addValue("actor",actor).addValue("reason",input.reason()).addValue("evidence",json.writeValueAsString(reservation==null?List.of():reservation.evidence())));
        }catch(JsonProcessingException ex){throw new DomainException("VALIDATION_FAILED","Provisioning evidence could not be encoded");}
    }
}
