package com.platform.core.domain.licensing;

import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.*;
import java.util.*;

/** Single PostgreSQL customer licence authority. All operations join the provisioning transaction.
 * No API caller can supply a verified grant, trusted key, capacity quantity or counted identity.
 * The deployment row serializes replacement and all tenant/deployment final-slot admissions.
 */
@Service
@Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
public class EntitlementAdmissionService {
    private final NamedParameterJdbcTemplate jdbc;
    private final EffectiveGrantVerifier verifier=new EffectiveGrantVerifier();
    public EntitlementAdmissionService(NamedParameterJdbcTemplate jdbc){this.jdbc=jdbc;}
    public record Admission(UUID deploymentId,UUID tenantId,UUID entityId,String moduleId,String meterKey,String deploymentHash,String tenantHash,Instant validUntil) {}
    public record Reservation(UUID id,Admission admission,boolean alreadyActive) {}
    private record VerifiedGrant(EffectiveGrantVerifier.Grant grant,Instant trustUntil) {}
    private record Current(EffectiveGrantVerifier.Installation installation,Instant now) {}
    private record Stored(UUID id,String compact,String hash,long revision,UUID scope,UUID lineage,UUID tenant) {}

    /** Acquire before tenant/candidate locks in all composing authority writers. No rights are granted. */
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public void lockAuthority(){lockDeployment();}

    /** Existing ACTIVE canonical usage only. No growth, reservation, import or telemetry mutation.
     * The returned bound must cap the execution lease or authorization minted by the caller. */
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public Instant requirePolling(UUID tenant,UUID entity){
        Instant until=checkPolling(tenant,entity);
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!TransactionSynchronizationManager.isSynchronizationActive())throw deny("LICENCE_TRANSACTION_REQUIRED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void beforeCommit(boolean readOnly){if(checkPolling(tenant,entity).isBefore(until))throw deny("LICENCE_AUTHORITY_CHANGED");}
        });
        return until;
    }
    private Instant checkPolling(UUID tenant,UUID entity){
        if(tenant==null||entity==null)throw deny("LICENCE_ENTITY_INVALID");
        Current c=lockDeployment();var p=new MapSqlParameterSource("deployment",c.installation().deploymentId()).addValue("tenant",tenant).addValue("entity",entity);
        var identities=jdbc.query("SELECT entity_id FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity AND lifecycle_state='ACTIVE' FOR SHARE",p,(r,n)->r.getObject(1,UUID.class));
        if(identities.size()!=1)throw deny("LICENCE_ENTITY_INVALID");
        var usage=jdbc.query("SELECT module_id,meter_key FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND state='ACTIVE' ORDER BY meter_key FOR SHARE",p,(r,n)->new String[]{r.getString(1),r.getString(2)});
        if(usage.isEmpty())throw deny("LICENCE_ACTIVE_USAGE_REQUIRED");
        var stored=jdbc.query("SELECT licence_id,compact_jws,artifact_hash,accepted_revision,scope_id,lineage_id,tenant_id FROM platform.licence_entitlement WHERE deployment_id=:deployment AND (scope_type='DEPLOYMENT' OR tenant_id=:tenant) ORDER BY scope_type FOR SHARE",p,(r,n)->stored(r));
        if(stored.size()!=2||stored.stream().filter(g->g.tenant()==null).count()!=1)throw deny("LICENCE_MISSING");
        Instant until=c.installation().clockVerifiedUntil();
        for(Stored snapshot:stored){
            var bound=verifiedBound(snapshot,c);var g=bound.grant();
            if(g.tenantId()!=null&&!tenant.equals(g.tenantId()))throw deny("LICENCE_SCOPE_INVALID");
            for(String[] actual:usage){requireCatalogue(actual[0],actual[1],"COUNT");requireRights(g,actual[0],actual[1],c.now(),false);}
            until=minimum(until,bound.trustUntil());
            if(g.expiresAt()!=null)until=minimum(until,g.expiresAt().plus(Duration.ofDays(15)));
        }
        return until;
    }

    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public Admission inspectForProfile(UUID tenant,UUID entity,UUID profile,long version){
        var bindings=jdbc.query("SELECT module_id,meter_key FROM platform.licence_profile_binding WHERE tenant_id=:tenant AND profile_id=:profile AND profile_version=:version FOR SHARE",new MapSqlParameterSource("tenant",tenant).addValue("profile",profile).addValue("version",version),(r,n)->new String[]{r.getString(1),r.getString(2)});
        if(bindings.size()!=1)throw deny("LICENCE_PROFILE_UNBOUND");
        return inspect(tenant,entity,bindings.getFirst()[0],bindings.getFirst()[1]);
    }
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public Admission inspect(UUID tenant,UUID entity,String module,String meter){
        requireIdentifier(module);requireIdentifier(meter);Objects.requireNonNull(tenant);Objects.requireNonNull(entity);
        Current current=lockDeployment();var p=params(current.installation().deploymentId(),tenant,entity,module,meter);
        var identities=jdbc.query("SELECT entity_id FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity AND lifecycle_state<>'RETIRED' FOR SHARE",p,(r,n)->r.getObject(1,UUID.class));
        if(identities.size()!=1)throw deny("LICENCE_ENTITY_INVALID");
        requireCatalogue(module,meter,"COUNT");
        List<Stored> stored=jdbc.query("SELECT licence_id,compact_jws,artifact_hash,accepted_revision,scope_id,lineage_id,tenant_id FROM platform.licence_entitlement WHERE deployment_id=:deployment AND (scope_type='DEPLOYMENT' OR tenant_id=:tenant) ORDER BY scope_type FOR UPDATE",p,(r,n)->stored(r));
        if(stored.size()!=2||stored.stream().filter(s->s.tenant()==null).count()!=1)throw deny("LICENCE_MISSING");
        EffectiveGrantVerifier.Grant deployment=null,scoped=null;Instant trustUntil=current.installation().clockVerifiedUntil();
        for(Stored s:stored){var bound=verifiedBound(s,current);trustUntil=minimum(trustUntil,bound.trustUntil());var g=bound.grant();if(g.tenantId()==null)deployment=g;else if(tenant.equals(g.tenantId()))scoped=g;else throw deny("LICENCE_SCOPE_INVALID");}
        if(deployment==null||scoped==null)throw deny("LICENCE_MISSING");
        requireRights(deployment,module,meter,current.now(),true);requireRights(scoped,module,meter,current.now(),true);
        boolean already=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND meter_key=:meter AND state IN('RESERVED','ACTIVE'))",p,Boolean.class));
        long total=Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND meter_key=:meter AND state IN('RESERVED','ACTIVE')",p,Long.class));
        long local=Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND tenant_id=:tenant AND meter_key=:meter AND state IN('RESERVED','ACTIVE')",p,Long.class));
        checkLimit(deployment.meters().get(meter),total,already);checkLimit(scoped.meters().get(meter),local,already);
        Instant until=trustUntil;if(deployment.expiresAt()!=null&&deployment.expiresAt().isBefore(until))until=deployment.expiresAt();if(scoped.expiresAt()!=null&&scoped.expiresAt().isBefore(until))until=scoped.expiresAt();
        return new Admission(current.installation().deploymentId(),tenant,entity,module,meter,deployment.artifactHash(),scoped.artifactHash(),until);
    }
    public Reservation reserve(Admission expected,String key,String actor){
        requireActor(actor);if(key==null||key.isBlank()||key.length()>128)throw deny("LICENCE_IDEMPOTENCY_INVALID");
        Admission actual=inspect(expected.tenantId(),expected.entityId(),expected.moduleId(),expected.meterKey());requireSameGrant(expected,actual);
        guardBeforeCommit(actual);String digest=requestHash(actual);var p=params(actual.deploymentId(),actual.tenantId(),actual.entityId(),actual.moduleId(),actual.meterKey()).addValue("key",key).addValue("request",digest);
        var replay=jdbc.query("SELECT reservation_id,request_hash,state FROM platform.licence_usage_reservation WHERE tenant_id=:tenant AND idempotency_key=:key FOR UPDATE",p,(r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3)});
        if(!replay.isEmpty()){var row=replay.getFirst();if(!digest.equals(row[1])||"RELEASED".equals(row[2]))throw deny("LICENCE_IDEMPOTENCY_CONFLICT");reconcile(UUID.fromString(row[0]),actual,actor);return new Reservation(UUID.fromString(row[0]),actual,"ACTIVE".equals(row[2]));}
        var canonical=jdbc.query("SELECT reservation_id,module_id,state FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND meter_key=:meter AND state IN('RESERVED','ACTIVE') FOR UPDATE",p,(r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3)});
        if(!canonical.isEmpty()){var row=canonical.getFirst();if(!actual.moduleId().equals(row[1]))throw deny("LICENCE_IDENTITY_CONFLICT");reconcile(UUID.fromString(row[0]),actual,actor);return new Reservation(UUID.fromString(row[0]),actual,"ACTIVE".equals(row[2]));}
        UUID id=UUID.randomUUID();p.addValue("id",id).addValue("actor",actor).addValue("dh",actual.deploymentHash()).addValue("th",actual.tenantHash());
        jdbc.update("INSERT INTO platform.licence_usage_reservation(reservation_id,deployment_id,tenant_id,entity_id,module_id,meter_key,deployment_hash,tenant_hash,state,idempotency_key,request_hash,actor_id,updated_at) VALUES(:id,:deployment,:tenant,:entity,:module,:meter,:dh,:th,'RESERVED',:key,:request,:actor,CURRENT_TIMESTAMP)",p);
        audit(actual,"RESERVED",actor,id.toString());return new Reservation(id,actual,false);
    }
    public void activate(Reservation reservation,String actor){
        requireActor(actor);Admission a=reservation.admission();Admission current=inspect(a.tenantId(),a.entityId(),a.moduleId(),a.meterKey());requireSameGrant(a,current);guardBeforeCommit(current);
        var p=reservationParams(reservation).addValue("actor",actor);
        int changed=jdbc.update("UPDATE platform.licence_usage_reservation SET state='ACTIVE',actor_id=:actor,updated_at=CURRENT_TIMESTAMP WHERE reservation_id=:id AND deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND module_id=:module AND meter_key=:meter AND deployment_hash=:dh AND tenant_hash=:th AND state IN('RESERVED','ACTIVE')",p);
        if(changed!=1)throw deny("LICENCE_RESERVATION_STALE");
        if(!reservation.alreadyActive())audit(current,"ACTIVATED",actor,reservation.id().toString());
    }
    /** Explicit deactivation/cancel only. A failed surrounding transaction rolls reservation back itself. */
    public void release(Reservation reservation,String actor){
        requireActor(actor);var p=reservationParams(reservation).addValue("actor",actor);
        // Disposal grants no execution or commercial authority. Lock the exact retained deployment,
        // even when inactive, trust-expired or clock-unqualified; do not manufacture clean state.
        if(jdbc.query("SELECT deployment_id FROM platform.licence_deployment WHERE deployment_id=:deployment FOR UPDATE",p,(r,n)->r.getObject(1,UUID.class)).size()!=1)throw deny("LICENCE_RESERVATION_STALE");
        if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant FOR UPDATE",p,(r,n)->r.getObject(1,UUID.class)).size()!=1
            ||jdbc.query("SELECT entity_id FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity FOR UPDATE",p,(r,n)->r.getObject(1,UUID.class)).size()!=1)throw deny("LICENCE_RESERVATION_STALE");
        var states=jdbc.query("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=:id AND deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND module_id=:module AND meter_key=:meter AND deployment_hash=:dh AND tenant_hash=:th FOR UPDATE",p,(r,n)->r.getString(1));
        if(states.size()!=1)throw deny("LICENCE_RESERVATION_STALE");
        if("RELEASED".equals(states.getFirst()))return;
        // Tenant+entity locks remain held through commit; assignment/lease writers use this same
        // authority ordering. Expired HELD is unresolved executor custody, never proven completion.
        requireNoExecution(p);
        int changed=jdbc.update("UPDATE platform.licence_usage_reservation SET state='RELEASED',actor_id=:actor,updated_at=CURRENT_TIMESTAMP WHERE reservation_id=:id AND deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND module_id=:module AND meter_key=:meter AND deployment_hash=:dh AND tenant_hash=:th AND state IN('RESERVED','ACTIVE')",p);
        if(changed!=1)throw deny("LICENCE_RESERVATION_STALE");
        audit(reservation.admission(),"RELEASED",actor,reservation.id().toString());
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!TransactionSynchronizationManager.isSynchronizationActive())throw deny("LICENCE_TRANSACTION_REQUIRED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void beforeCommit(boolean readOnly){requireNoExecution(p);}
        });
    }
    private void requireNoExecution(MapSqlParameterSource p){
        if(!jdbc.query("SELECT assignment_id FROM platform.sensor_recurring_assignment WHERE tenant_id=:tenant AND entity_id=CAST(:entity AS text) FOR SHARE",p,(r,n)->r.getString(1)).isEmpty()
            ||!jdbc.query("SELECT lease_id FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND entity_id=:entity AND status='HELD' FOR SHARE",p,(r,n)->r.getObject(1,UUID.class)).isEmpty())throw deny("LICENCE_RELEASE_EXECUTION_RETAINED");
    }
    /** Called only by an authenticated licence-import authority. Immediate effective snapshots only;
     * staged renewal/bridge/identity transitions cannot bypass this strict signed-predecessor CAS boundary. */
    public void importEffective(String compact,String actor){
        requireActor(actor);Current c=lockDeployment();var g=verify(compact,c);
        if(!g.newActivationPermitted(c.now()))throw deny("LICENCE_NOT_EFFECTIVE");
        for(String module:g.modules().keySet())if(!catalogueIdentifier("module_id",module))throw deny("LICENCE_CATALOGUE_INVALID");
        for(var entry:g.meters().entrySet())if(!catalogueIdentifier("meter_key",entry.getKey(),entry.getValue().unit()))throw deny("LICENCE_CATALOGUE_INVALID");
        var p=new MapSqlParameterSource("deployment",c.installation().deploymentId()).addValue("scope",g.scopeId()).addValue("tenant",g.tenantId());
        List<Stored> previous=jdbc.query("SELECT licence_id,compact_jws,artifact_hash,accepted_revision,scope_id,lineage_id,tenant_id FROM platform.licence_entitlement WHERE deployment_id=:deployment AND (scope_id=:scope OR (scope_type='DEPLOYMENT' AND CAST(:tenant AS uuid) IS NULL) OR tenant_id=:tenant) FOR UPDATE",p,(r,n)->stored(r));
        UUID id=UUID.randomUUID();
        if(previous.isEmpty()){
            if(g.predecessorRevision()!=null)throw deny("LICENCE_REVISION_INVALID");
            // Issuer-internal reserved numbers may never have been released. A null
            // signed predecessor is valid only for a genuinely unactivated scope;
            // absence of the effective pointer must not erase accepted history.
            boolean accepted=Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM platform.licence_state_history
                     WHERE deployment_id=:deployment AND action='EFFECTIVE'
                       AND ((CAST(:tenant AS uuid) IS NULL AND tenant_id IS NULL) OR tenant_id=:tenant)
                    UNION ALL SELECT 1 FROM platform.licence_artifact WHERE scope_id=:scope)
                """,p,Boolean.class));
            if(accepted)throw deny("LICENCE_STATE_INCONSISTENT");
        }
        else {if(previous.size()!=1)throw deny("LICENCE_SCOPE_INVALID");Stored old=previous.getFirst();id=old.id();
            if(g.artifactHash().equals(old.hash()))return;
            if(!g.scopeId().equals(old.scope())||!Objects.equals(g.tenantId(),old.tenant())||!g.lineageId().equals(old.lineage())||g.predecessorRevision()==null||g.predecessorRevision()!=old.revision()||g.revision()<=old.revision()||!old.hash().equals(g.predecessorHash()))throw deny("LICENCE_REVISION_INVALID");
        }
        p.addValue("id",id).addValue("kind",g.tenantId()==null?"DEPLOYMENT":"TENANT").addValue("lineage",g.lineageId()).addValue("revision",g.revision()).addValue("hash",g.artifactHash()).addValue("jws",compact).addValue("issued",java.sql.Timestamp.from(g.issuedAt())).addValue("from",java.sql.Timestamp.from(g.validFrom())).addValue("expiry",g.expiresAt()==null?null:java.sql.Timestamp.from(g.expiresAt())).addValue("payload",g.payload()).addValue("trust",c.installation().trustRevision());
        jdbc.update("INSERT INTO platform.licence_artifact(artifact_hash,scope_id,grant_revision,compact_jws,imported_by,imported_at) VALUES(:hash,:scope,:revision,:jws,:actor,CURRENT_TIMESTAMP)",p.addValue("actor",actor));
        jdbc.update("INSERT INTO platform.licence_entitlement(licence_id,deployment_id,scope_id,scope_type,tenant_id,lineage_id,accepted_revision,artifact_hash,compact_jws,signature_state,issued_at,valid_from,expires_at,entitlements,trust_revision) VALUES(:id,:deployment,:scope,:kind,:tenant,:lineage,:revision,:hash,:jws,'VALID',:issued,:from,:expiry,CAST(:payload AS jsonb),:trust) ON CONFLICT(licence_id) DO UPDATE SET accepted_revision=EXCLUDED.accepted_revision,artifact_hash=EXCLUDED.artifact_hash,compact_jws=EXCLUDED.compact_jws,issued_at=EXCLUDED.issued_at,valid_from=EXCLUDED.valid_from,expires_at=EXCLUDED.expires_at,entitlements=EXCLUDED.entitlements,trust_revision=EXCLUDED.trust_revision",p);
        jdbc.update("INSERT INTO platform.licence_state_history(event_id,deployment_id,tenant_id,scope_id,action,artifact_hash,actor_id,occurred_at,evidence) VALUES(:event,:deployment,:tenant,:scope,'EFFECTIVE',:hash,:actor,CURRENT_TIMESTAMP,jsonb_build_object('revision',CAST(:revision AS bigint)))",p.addValue("event",UUID.randomUUID()).addValue("actor",actor));
    }
    public record MeterUsage(String meterKey,String unit,Long licensed,boolean unlimited,long used) {}
    public record LicenceView(UUID tenantId,String state,String version,Instant expiryAt,Instant graceUntil,
            boolean withinActivationValidity,boolean withinPollingValidity,List<MeterUsage> meters,long unreconciledEntities,String authorityCode) {
        public LicenceView {meters=List.copyOf(meters);}
    }
    /** Tenant read model never discloses another tenant's usage or the signed artifact bytes. */
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public LicenceView tenantView(UUID tenant){
        Current c=lockDeployment();var p=new MapSqlParameterSource("deployment",c.installation().deploymentId()).addValue("tenant",tenant);
        var rows=jdbc.query("SELECT licence_id,compact_jws,artifact_hash,accepted_revision,scope_id,lineage_id,tenant_id FROM platform.licence_entitlement WHERE deployment_id=:deployment AND (scope_type='DEPLOYMENT' OR tenant_id=:tenant) ORDER BY scope_type FOR SHARE",p,(r,n)->stored(r));
        String version=EffectiveGrantVerifier.sha256(rows.stream().map(Stored::hash).reduce("",(a,b)->a+"|"+b));
        long unresolved=Objects.requireNonNull(jdbc.queryForObject("SELECT count(DISTINCT e.entity_id) FROM platform.entity e JOIN platform.sensor_recurring_assignment a ON a.tenant_id=e.tenant_id AND a.entity_id=e.entity_id::text WHERE e.tenant_id=:tenant AND e.lifecycle_state='ACTIVE' AND NOT EXISTS(SELECT 1 FROM platform.licence_usage_reservation u WHERE u.deployment_id=:deployment AND u.tenant_id=e.tenant_id AND u.entity_id=e.entity_id AND u.state='ACTIVE')",p,Long.class));
        if(rows.size()!=2||rows.stream().filter(x->x.tenant()==null).count()!=1)
            return new LicenceView(tenant,"LICENCE_MISSING",version,null,null,false,false,List.of(),unresolved,"LICENCE_MISSING");
        var grants=rows.stream().map(x->verifiedBound(x,c).grant()).toList();
        var local=grants.stream().filter(g->tenant.equals(g.tenantId())).findFirst().orElseThrow(()->deny("LICENCE_SCOPE_INVALID"));
        Instant expiry=grants.stream().map(EffectiveGrantVerifier.Grant::expiresAt).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
        String state=expiryState(c.now(),expiry);
        var meters=new ArrayList<MeterUsage>();
        for(var entry:new TreeMap<>(local.meters()).entrySet()){
            var meter=entry.getValue();long used=Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE deployment_id=:deployment AND tenant_id=:tenant AND meter_key=:meter AND state IN('RESERVED','ACTIVE')",p.addValue("meter",entry.getKey()),Long.class));
            meters.add(new MeterUsage(entry.getKey(),meter.unit(),meter.limit(),meter.unlimited(),used));
        }
        boolean activation=grants.stream().allMatch(g->g.newActivationPermitted(c.now()));
        boolean polling=grants.stream().allMatch(g->g.pollingPermitted(c.now()));
        return new LicenceView(tenant,state,version,expiry,expiry==null?null:expiry.plus(Duration.ofDays(15)),activation,polling,meters,unresolved,null);
    }
    /** Customer tenant API cannot import a deployment or foreign tenant grant. Deployment bootstrap
     * remains with its governed deployment authority; no new global privilege is inferred here. */
    public LicenceView importTenant(UUID tenant,String compact,String expectedVersion,String actor){
        Current c=lockDeployment();var grant=verify(compact,c);
        if(!tenant.equals(grant.tenantId()))throw deny("LICENCE_SCOPE_INVALID");
        var before=tenantView(tenant);
        if(expectedVersion==null||!expectedVersion.equals(before.version()))throw deny("STALE_VERSION");
        importEffective(compact,actor);return tenantView(tenant);
    }
    static String expiryState(Instant now,Instant expiry){
        if(expiry==null)return "VALID";
        if(!now.isBefore(expiry.plus(Duration.ofDays(15))))return "POLLING_SUSPENDED";
        if(!now.isBefore(expiry))return "EXPIRED_GRACE_15D";
        if(!now.isBefore(expiry.minus(Duration.ofDays(7))))return "EXPIRING_7D_BANNER";
        if(!now.isBefore(expiry.minus(Duration.ofDays(30))))return "EXPIRING_30D";
        return "VALID";
    }
    private void guardBeforeCommit(Admission expected){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!TransactionSynchronizationManager.isSynchronizationActive())throw deny("LICENCE_TRANSACTION_REQUIRED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void beforeCommit(boolean readOnly){
                Admission current=inspect(expected.tenantId(),expected.entityId(),expected.moduleId(),expected.meterKey());
                requireSameGrant(expected,current);
            }
        });
    }
    private void reconcile(UUID id,Admission a,String actor){
        int changed=jdbc.update("UPDATE platform.licence_usage_reservation SET deployment_hash=:dh,tenant_hash=:th,actor_id=:actor,updated_at=CURRENT_TIMESTAMP WHERE reservation_id=:id AND deployment_id=:deployment AND tenant_id=:tenant AND entity_id=:entity AND module_id=:module AND meter_key=:meter AND state IN('RESERVED','ACTIVE') AND (deployment_hash<>:dh OR tenant_hash<>:th)",params(a.deploymentId(),a.tenantId(),a.entityId(),a.moduleId(),a.meterKey()).addValue("id",id).addValue("dh",a.deploymentHash()).addValue("th",a.tenantHash()).addValue("actor",actor));
        if(changed==1)audit(a,"RECONCILED",actor,id.toString());
    }
    private Current lockDeployment(){
        var rows=jdbc.query("SELECT deployment_id,epoch,proof_key_sha256,product_version,wire_profile,trust_revision,clock_verified_until,clock_timestamp() FROM platform.licence_deployment WHERE active FOR UPDATE",Map.of(),(r,n)->new Current(new EffectiveGrantVerifier.Installation(r.getObject(1,UUID.class),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),r.getTimestamp(7).toInstant()),r.getTimestamp(8).toInstant()));
        if(rows.size()!=1||!rows.getFirst().now().isBefore(rows.getFirst().installation().clockVerifiedUntil()))throw deny("LICENCE_TRUST_UNAVAILABLE");return rows.getFirst();
    }
    private VerifiedGrant verifiedBound(Stored s,Current c){var bound=verifyBound(s.compact(),c);var g=bound.grant();if(!g.artifactHash().equals(s.hash())||g.revision()!=s.revision()||!g.scopeId().equals(s.scope())||!g.lineageId().equals(s.lineage())||!Objects.equals(g.tenantId(),s.tenant()))throw deny("LICENCE_STATE_INCONSISTENT");return bound;}
    private EffectiveGrantVerifier.Grant verify(String compact,Current c){return verifyBound(compact,c).grant();}
    private VerifiedGrant verifyBound(String compact,Current c){
        String kid=verifier.keyId(compact);var keys=jdbc.query("SELECT kid,issuer_id,purpose,spki,trust_revision,synthetic,revoked,valid_from,valid_until FROM platform.licence_trust_key WHERE deployment_id=:deployment AND kid=:kid FOR SHARE",new MapSqlParameterSource("deployment",c.installation().deploymentId()).addValue("kid",kid),(r,n)->{
            try {return new EffectiveGrantVerifier.TrustedKey(r.getString(1),r.getString(2),r.getString(3),(ECPublicKey)KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(r.getBytes(4))),r.getLong(5),r.getBoolean(6),r.getBoolean(7),r.getTimestamp(8).toInstant(),r.getTimestamp(9).toInstant());}
            catch(GeneralSecurityException ex){throw deny("LICENCE_TRUST_INVALID");}
        });
        if(keys.size()!=1)throw deny("LICENCE_TRUST_UNAVAILABLE");return new VerifiedGrant(verifier.verify(compact,c.installation(),keys.getFirst(),c.now()),keys.getFirst().validUntil());
    }
    private static Instant minimum(Instant a,Instant b){return a.isBefore(b)?a:b;}
    private static Stored stored(java.sql.ResultSet r)throws java.sql.SQLException{return new Stored(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getLong(4),r.getObject(5,UUID.class),r.getObject(6,UUID.class),r.getObject(7,UUID.class));}
    private boolean catalogueIdentifier(String column,String value){return catalogueIdentifier(column,value,null);}
    private boolean catalogueIdentifier(String column,String value,String unit){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.licence_catalogue WHERE "+column+"=:value AND active AND length(trim(approval_reference))>0"+(unit==null?"":" AND unit=:unit")+")",new MapSqlParameterSource("value",value).addValue("unit",unit),Boolean.class));}
    private void requireCatalogue(String module,String meter,String unit){if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.licence_catalogue WHERE module_id=:module AND meter_key=:meter AND unit=:unit AND accounting_basis='CANONICAL_ENTITY_COUNT' AND active AND length(trim(approval_reference))>0)",new MapSqlParameterSource("module",module).addValue("meter",meter).addValue("unit",unit),Boolean.class)))throw deny("LICENCE_CATALOGUE_INVALID");}
    static void requireRights(EffectiveGrantVerifier.Grant g,String module,String meter,Instant now,boolean growth){if(!(growth?g.newActivationPermitted(now):g.pollingPermitted(now)))throw deny("LICENCE_EXPIRED");if(!Boolean.TRUE.equals(g.modules().get(module))||!g.meters().containsKey(meter)||!"COUNT".equals(g.meters().get(meter).unit()))throw deny("LICENCE_NOT_ENTITLED");}
    static void checkLimit(EffectiveGrantVerifier.Meter meter,long usage,boolean existing){if(usage<0||(!meter.unlimited()&&Math.addExact(usage,existing?0:1)>meter.limit()))throw deny("LICENCE_EXHAUSTED");}
    private static void requireSameGrant(Admission a,Admission b){if(!a.deploymentId().equals(b.deploymentId())||!a.deploymentHash().equals(b.deploymentHash())||!a.tenantHash().equals(b.tenantHash()))throw deny("LICENCE_GRANT_REPLACED");}
    private static String requestHash(Admission a){return EffectiveGrantVerifier.sha256(a.deploymentId()+"|"+a.tenantId()+"|"+a.entityId()+"|"+a.moduleId()+"|"+a.meterKey());}
    private static MapSqlParameterSource params(UUID d,UUID t,UUID e,String m,String k){return new MapSqlParameterSource("deployment",d).addValue("tenant",t).addValue("entity",e).addValue("module",m).addValue("meter",k);}
    private static MapSqlParameterSource reservationParams(Reservation r){var a=r.admission();return params(a.deploymentId(),a.tenantId(),a.entityId(),a.moduleId(),a.meterKey()).addValue("id",r.id()).addValue("dh",a.deploymentHash()).addValue("th",a.tenantHash());}
    private void audit(Admission a,String action,String actor,String reference){jdbc.update("INSERT INTO platform.licence_state_history(event_id,deployment_id,tenant_id,entity_id,action,artifact_hash,actor_id,occurred_at,evidence) VALUES(:event,:deployment,:tenant,:entity,:action,:hash,:actor,CURRENT_TIMESTAMP,jsonb_build_object('reservation',CAST(:reference AS text),'meter',CAST(:meter AS text)))",params(a.deploymentId(),a.tenantId(),a.entityId(),a.moduleId(),a.meterKey()).addValue("event",UUID.randomUUID()).addValue("action",action).addValue("hash",a.tenantHash()).addValue("actor",actor).addValue("reference",reference));}
    private static void requireIdentifier(String v){if(v==null||v.isBlank()||v.length()>64||v.chars().anyMatch(c->c<32))throw deny("LICENCE_CATALOGUE_INVALID");}
    private static void requireActor(String v){if(v==null||v.isBlank()||v.length()>256)throw deny("LICENCE_ACTOR_REQUIRED");}
    private static DomainException deny(String c){return EffectiveGrantVerifier.denied(c);}
}
