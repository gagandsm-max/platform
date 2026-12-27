package com.platform.core.domain.licensing;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.provisioningprofile.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** Uses the single customer licence authority. Rejection receipts survive the rejected import's rollback. */
@Service
public class LicenceLifecycleService {
    private final EntitlementAdmissionService authority;
    private final NamedParameterJdbcTemplate jdbc;
    private final MonitoringProfileService profiles;
    private final ProvisioningCapacityService capacity;
    private final TransactionTemplate transaction,auditTransaction;
    public LicenceLifecycleService(EntitlementAdmissionService authority,NamedParameterJdbcTemplate jdbc,
            MonitoringProfileService profiles,ProvisioningCapacityService capacity,
            @Qualifier("transactionManager") PlatformTransactionManager manager){
        this.authority=authority;this.jdbc=jdbc;this.profiles=profiles;this.capacity=capacity;
        transaction=new TransactionTemplate(manager);auditTransaction=new TransactionTemplate(manager);
        auditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public EntitlementAdmissionService.LicenceView get(UUID tenant){
        return transaction.execute(tx->{var state=authority.tenantView(tenant);recordState(tenant,state);return state;});
    }
    public EntitlementAdmissionService.LicenceView load(UUID tenant,String artifact,String version,String actor){
        if(artifact==null||artifact.isBlank()||artifact.length()>262144||actor==null||actor.isBlank()||actor.length()>256)
            throw new DomainException("VALIDATION_FAILED","Bounded signed artifact and authenticated actor required");
        String hash=EffectiveGrantVerifier.sha256(artifact);
        try{
            return transaction.execute(tx->{var state=authority.importTenant(tenant,artifact,version,actor);receipt(tenant,hash,"ACCEPTED","LICENCE_ACCEPTED",actor);recordState(tenant,state);return state;});
        }catch(DomainException rejected){
            // Persist no signed bytes or invalid payload, only the digest and stable refusal code.
            auditTransaction.executeWithoutResult(tx->receipt(tenant,hash,"REJECTED",rejected.getCode(),actor));
            throw rejected;
        }
    }
    /** Explicit reconciliation counts an already ACTIVE canonical assignment; never creates one.
     * Existing profiles/resources must be real, current, qualified and retained. No grandfathering. */
    public EntitlementAdmissionService.LicenceView reconcile(UUID tenant,UUID entity,String version,String key,String actor,String reason){
        if(tenant==null||actor==null||actor.isBlank()||actor.length()>256||entity==null||key==null||key.isBlank()||key.length()>128||reason==null||reason.isBlank()||reason.length()>1000)
            throw new DomainException("VALIDATION_FAILED","Explicit reconciliation identity, key and reason required");
        com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(reason);
        String requestHash=EffectiveGrantVerifier.sha256(entity+"\n"+version+"\n"+actor+"\n"+reason);
        return transaction.execute(tx->{
            authority.lockAuthority();var state=authority.tenantView(tenant);
            var p=new MapSqlParameterSource("tenant",tenant).addValue("entity",entity);
            if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant AND status='ACTIVE' FOR UPDATE",p,(r,n)->r.getObject(1)).size()!=1)
                throw new DomainException("RESOURCE_NOT_FOUND","Active tenant unavailable");
            p.addValue("key",key).addValue("request",requestHash);
            var previous=jdbc.query("SELECT request_hash FROM platform.licence_reconciliation_receipt WHERE tenant_id=:tenant AND idempotency_key=:key",p,(r,n)->r.getString(1));
            if(!previous.isEmpty()){
                if(!requestHash.equals(previous.getFirst()))throw new DomainException("IDEMPOTENCY_CONFLICT","Reconciliation key belongs to different immutable input");
                return state;
            }
            if(!Objects.equals(version,state.version()))throw new DomainException("STALE_VERSION","Licence authority changed");
            if(jdbc.query("SELECT entity_id FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity AND lifecycle_state='ACTIVE' FOR UPDATE",p,(r,n)->r.getObject(1)).size()!=1)
                throw new DomainException("LICENCE_RECONCILIATION_REQUIRED","Existing active canonical entity required");
            var assigned=jdbc.query("SELECT profile_id,profile_version_no FROM platform.monitoring_profile_assignment WHERE tenant_id=:tenant AND entity_id=:entity FOR SHARE",p,(r,n)->new Object[]{r.getObject(1,UUID.class),r.getLong(2)});
            var sensors=jdbc.query("SELECT DISTINCT sensor_id FROM platform.sensor_recurring_assignment WHERE tenant_id=:tenant AND entity_id=CAST(:entity AS text)",p,(r,n)->r.getString(1));
            if(assigned.size()!=1||sensors.size()!=1)throw new DomainException("LICENCE_RECONCILIATION_REQUIRED","Exact existing profile and single Sensor assignment required");
            var profile=profiles.lockedProfile(tenant,(UUID)assigned.getFirst()[0],(Long)assigned.getFirst()[1]);
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT count(*)=3 AND bool_and(state='ACTIVE') FROM platform.provisioning_capacity_reservation WHERE tenant_id=:tenant AND entity_id=:entity",p,Boolean.class)))
                throw new DomainException("LICENCE_RECONCILIATION_REQUIRED","Existing active resource reservations required");
            capacity.preview(tenant,entity,sensors.getFirst(),profile,actor);
            var admission=authority.inspectForProfile(tenant,entity,profile.profileId(),profile.version());
            var reserved=authority.reserve(admission,key,actor);authority.activate(reserved,actor);
            jdbc.update("INSERT INTO platform.licence_state_history(event_id,deployment_id,tenant_id,scope_id,entity_id,action,artifact_hash,actor_id,occurred_at,evidence) VALUES(:event,:deployment,:tenant,NULL,:entity,'RECONCILE_EXISTING',:hash,:actor,clock_timestamp(),jsonb_build_object('reason',CAST(:reason AS text)))",p.addValue("event",UUID.randomUUID()).addValue("deployment",admission.deploymentId()).addValue("hash",admission.tenantHash()).addValue("actor",actor).addValue("reason",reason));
            jdbc.update("INSERT INTO platform.licence_reconciliation_receipt(tenant_id,idempotency_key,request_hash,entity_id,actor_id,completed_at) VALUES(:tenant,:key,:request,:entity,:actor,clock_timestamp())",p);
            return authority.tenantView(tenant);
        });
    }
    private void receipt(UUID tenant,String hash,String outcome,String code,String actor){
        jdbc.update("INSERT INTO platform.licence_import_receipt VALUES(:id,:tenant,:hash,:outcome,:code,:actor,clock_timestamp()) ON CONFLICT(tenant_id,artifact_hash,outcome,code) DO NOTHING",new MapSqlParameterSource("id",UUID.randomUUID()).addValue("tenant",tenant).addValue("hash",hash).addValue("outcome",outcome).addValue("code",code).addValue("actor",actor));
    }
    private void recordState(UUID tenant,EntitlementAdmissionService.LicenceView state){
        jdbc.update("INSERT INTO platform.licence_state_history(event_id,deployment_id,tenant_id,scope_id,action,artifact_hash,actor_id,occurred_at,evidence) SELECT :id,deployment_id,tenant_id,scope_id,:action,artifact_hash,'licence-state-evaluator',clock_timestamp(),jsonb_build_object('expiry',expires_at) FROM platform.licence_entitlement WHERE tenant_id=:tenant ON CONFLICT DO NOTHING",new MapSqlParameterSource("id",UUID.randomUUID()).addValue("tenant",tenant).addValue("action","STATE_"+state.state()));
    }
}
