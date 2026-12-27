package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** Serialized PostgreSQL resource admission, retained through the activation transaction.
 * Reservations are conservatively added to actual usage, including ACTIVE reservations:
 * observations do not carry per-entity attribution, so subtracting them would fabricate free capacity.
 */
@Service
@Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
public class ProvisioningCapacityService {
    public record CapacityReservation(String reference,Instant validUntil) {}
    private record Budget(String key,String kind,BigDecimal capacity,BigDecimal used,Instant until) {}
    private record Requested(String key,BigDecimal demand) {}
    private final NamedParameterJdbcTemplate jdbc;
    private final WorkloadCapacityAuthority workload;
    public ProvisioningCapacityService(NamedParameterJdbcTemplate jdbc){this(jdbc,new MeasuredWorkloadCapacityAdapter(new QualifiedWorkloadModelService(jdbc,new com.fasterxml.jackson.databind.ObjectMapper())));}
    ProvisioningCapacityService(NamedParameterJdbcTemplate jdbc,QualifiedWorkloadModelService workload){this(jdbc,new MeasuredWorkloadCapacityAdapter(workload));}
    @org.springframework.beans.factory.annotation.Autowired
    public ProvisioningCapacityService(NamedParameterJdbcTemplate jdbc,WorkloadCapacityAuthority workload){this.jdbc=jdbc;this.workload=workload;}

    /** Called after parent tenant/candidate and Sensor locks, before any assignment installation.
     * ALL budget rows lock in lexical order; a shared Core volume serializes admission across tenants.
     * No reservation expiry implicitly releases active monitoring consumption.
     */
    public CapacityReservation reserve(UUID tenant,UUID entity,String sensor,MonitoringProfileService.ProfileSnapshot profile,String actor) {
        return admit(tenant,entity,sensor,profile,actor,true);
    }
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public CapacityReservation preview(UUID tenant,UUID entity,String sensor,MonitoringProfileService.ProfileSnapshot profile,String actor) {
        return admit(tenant,entity,sensor,profile,actor,false);
    }
    private CapacityReservation admit(UUID tenant,UUID entity,String sensor,MonitoringProfileService.ProfileSnapshot profile,String actor,boolean write) {
        MonitoringProfileService.text(actor);MonitoringProfileService.validate(profile.definition());
        if(!tenant.equals(profile.tenantId()))throw invalid("Profile tenant mismatch");
        EngineeringWorkloadCapacityAuthority.bindBeforeTenantLock(workload,tenant);
        lockTenant(tenant);
        var qualified=workload.require(profile.definition());
        var demand=profile.definition().demand();
        var requested=List.of(
                new Requested(ProvisioningResourceBudgetService.key("CORE_STORAGE",null,null,demand.coreResourceId()),BigDecimal.valueOf(demand.coreBytes())),
                new Requested(ProvisioningResourceBudgetService.key("SENSOR_STORAGE",tenant,sensor,demand.sensorStorageResourceId()),BigDecimal.valueOf(demand.sensorBytes())),
                new Requested(ProvisioningResourceBudgetService.key("SENSOR_CAPACITY",tenant,sensor,demand.costModelVersion()),demand.sensorUnits()))
                .stream().sorted(Comparator.comparing(Requested::key)).toList();
        var budgets=new ArrayList<Budget>();
        for(var r:requested){
            var rows=jdbc.query("SELECT resource_key,kind,capacity,used,valid_until FROM platform.provisioning_resource_budget WHERE resource_key=:key AND valid_until>clock_timestamp() AND observed_at<=clock_timestamp() FOR UPDATE",Map.of("key",r.key()),(rs,n)->new Budget(rs.getString(1),rs.getString(2),rs.getBigDecimal(3),rs.getBigDecimal(4),rs.getTimestamp(5).toInstant()));
            if(rows.isEmpty())throw new DomainException("CAPACITY_OBSERVATION_UNAVAILABLE","Fresh authoritative observation required for "+r.key());
            if(!r.key().startsWith(rows.get(0).kind()+":"))throw new DomainException("CAPACITY_IDENTITY_CONFLICT","Resource kind contradicts physical allocation identity");
            budgets.add(rows.get(0));
        }
        workload.requireCurrentCapacityBinding(new AdmissionScope(tenant,entity,sensor,profile.profileId(),profile.version(),profile.digest(),workload.planSha256(profile.definition())),qualified);
        Instant until=budgets.stream().map(Budget::until).min(Comparator.naturalOrder()).orElseThrow();
        if(qualified.authorityUntil().isBefore(until))until=qualified.authorityUntil();
        // A profile change/reassignment must release its old reservations through the governed deactivation path.
        var identity=new MapSqlParameterSource("tenant",tenant).addValue("entity",entity).addValue("sensor",sensor).addValue("profile",profile.profileId()).addValue("version",profile.version()).addValue("digest",profile.digest());
        Integer incompatible=jdbc.queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=:tenant AND entity_id=:entity AND state<>'RELEASED' AND (sensor_id<>:sensor OR profile_id<>:profile OR profile_version<>:version OR profile_sha256<>:digest)",identity,Integer.class);
        if(incompatible!=null&&incompatible>0)throw new DomainException("CAPACITY_RESERVATION_CONFLICT","Release prior monitoring reservation before changing profile or Sensor");
        for(int i=0;i<requested.size();i++){
            var r=requested.get(i);var budget=budgets.get(i);
            var p=new MapSqlParameterSource("key",r.key()).addValue("tenant",tenant).addValue("entity",entity);
            // Exclude this exact entity only, after identity equality established; exact retries never double reserve.
            BigDecimal others=jdbc.queryForObject("SELECT COALESCE(sum(demand*uncertainty),0) FROM platform.provisioning_capacity_reservation WHERE resource_key=:key AND state<>'RELEASED' AND NOT(tenant_id=:tenant AND entity_id=:entity)",p,BigDecimal.class);
            BigDecimal own=r.demand().multiply(demand.uncertaintyMultiplier());
            // A less conservative new profile cannot downgrade a prior justified per-volume uncertainty.
            p.addValue("uncertainty",demand.uncertaintyMultiplier());
            BigDecimal volumeUncertainty=jdbc.queryForObject("SELECT GREATEST(COALESCE(max(uncertainty),:uncertainty),:uncertainty) FROM platform.provisioning_capacity_reservation WHERE resource_key=:key AND state<>'RELEASED'",p,BigDecimal.class);
            if(!fits(budget.kind(),budget.capacity(),budget.used(),others,own,volumeUncertainty))
                throw new DomainException("CAPACITY_EXHAUSTED","Projected physical resource demand exceeds safe admission for "+r.key());
        }
        if(!write)return new CapacityReservation("profile:"+profile.profileId()+":"+profile.version()+":"+profile.digest(),until);
        for(var r:requested){
            var p=new MapSqlParameterSource("tenant",tenant).addValue("entity",entity).addValue("sensor",sensor).addValue("profile",profile.profileId()).addValue("version",profile.version()).addValue("digest",profile.digest()).addValue("key",r.key()).addValue("demand",r.demand()).addValue("uncertainty",demand.uncertaintyMultiplier());
            jdbc.update("INSERT INTO platform.provisioning_capacity_reservation(tenant_id,entity_id,sensor_id,profile_id,profile_version,profile_sha256,resource_key,demand,uncertainty,state) VALUES(:tenant,:entity,:sensor,:profile,:version,:digest,:key,:demand,:uncertainty,'RESERVED') ON CONFLICT(tenant_id,entity_id,resource_key) DO UPDATE SET sensor_id=EXCLUDED.sensor_id,profile_id=EXCLUDED.profile_id,profile_version=EXCLUDED.profile_version,profile_sha256=EXCLUDED.profile_sha256,demand=EXCLUDED.demand,uncertainty=EXCLUDED.uncertainty,state=CASE WHEN platform.provisioning_capacity_reservation.state='ACTIVE' THEN 'ACTIVE' ELSE 'RESERVED' END,updated_at=clock_timestamp()",p);
        }
        audit(tenant,entity,"RESERVE",actor,"Exact profile "+profile.profileId()+":"+profile.version());
        if(!until.isAfter(now()))throw new DomainException("CAPACITY_OBSERVATION_EXPIRED","Resource authority expired during reservation");
        return new CapacityReservation("profile:"+profile.profileId()+":"+profile.version()+":"+profile.digest(),until);
    }

    /** Existing reservation dimensions already contain their own >=20% uplift. Baseline physical usage is
     * uplifted once by this profile policy. Storage emergency equality is rejected, never rounded down.
     */
    static boolean fits(String kind,BigDecimal capacity,BigDecimal used,BigDecimal otherConservative,BigDecimal ownConservative,BigDecimal uncertainty){
        if(capacity==null||used==null||otherConservative==null||ownConservative==null||uncertainty==null||capacity.signum()<=0||used.signum()<0||otherConservative.signum()<0||ownConservative.signum()<0||uncertainty.compareTo(new BigDecimal("1.20"))<0)return false;
        BigDecimal projected=used.multiply(uncertainty).add(otherConservative).add(ownConservative);
        return "SENSOR_CAPACITY".equals(kind)?projected.compareTo(capacity)<=0:projected.compareTo(capacity.multiply(new BigDecimal("0.80")))<0;
    }

    public void activate(UUID tenant,UUID entity,String actor) {
        lockTenant(tenant);MonitoringProfileService.text(actor);
        int rows=jdbc.update("UPDATE platform.provisioning_capacity_reservation SET state='ACTIVE',updated_at=clock_timestamp() WHERE tenant_id=:tenant AND entity_id=:entity AND state='RESERVED'",Map.of("tenant",tenant,"entity",entity));
        if(rows>0)audit(tenant,entity,"ACTIVATE",actor,"Monitoring assignment activation committed atomically");
        else if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.provisioning_capacity_reservation WHERE tenant_id=:tenant AND entity_id=:entity AND state='ACTIVE')",Map.of("tenant",tenant,"entity",entity),Boolean.class)))throw new DomainException("CAPACITY_RESERVATION_UNAVAILABLE","Activation requires reserved physical resources");
    }
    /** Caller removes/disables desired monitoring in the SAME transaction before invoking this release.
     * A positive retained recurring assignment blocks release; orphan capacity cannot be silently reclaimed.
     */
    public void release(UUID tenant,UUID entity,String actor,String reason) {
        lockTenant(tenant);MonitoringProfileService.text(actor);MonitoringProfileService.text(reason);
        var p=Map.of("tenant",tenant,"entity",entity);
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.sensor_recurring_assignment WHERE tenant_id=:tenant AND entity_id=CAST(:entity AS text))",p,Boolean.class)))throw new DomainException("CAPACITY_RELEASE_UNSAFE","Remove monitoring assignments before releasing capacity");
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND entity_id=:entity AND status='HELD')",p,Boolean.class)))
            throw new DomainException("CAPACITY_RELEASE_UNSAFE","Authenticated execution completion required before releasing capacity");
        // Acquire budget locks in the same order as admission before changing sums observed by other tenants.
        jdbc.query("SELECT b.resource_key FROM platform.provisioning_resource_budget b WHERE EXISTS(SELECT 1 FROM platform.provisioning_capacity_reservation r WHERE r.resource_key=b.resource_key AND r.tenant_id=:tenant AND r.entity_id=:entity AND r.state<>'RELEASED') ORDER BY b.resource_key FOR UPDATE",p,(rs,n)->rs.getString(1));
        int changed=jdbc.update("UPDATE platform.provisioning_capacity_reservation SET state='RELEASED',updated_at=clock_timestamp() WHERE tenant_id=:tenant AND entity_id=:entity AND state<>'RELEASED'",p);
        if(changed>0)audit(tenant,entity,"RELEASE",actor,reason);
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
                @Override public void beforeCommit(boolean readOnly){
                    if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.sensor_recurring_assignment WHERE tenant_id=:tenant AND entity_id=CAST(:entity AS text)) OR EXISTS(SELECT 1 FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND entity_id=:entity AND status='HELD')",p,Boolean.class)))
                        throw new DomainException("CAPACITY_RELEASE_UNSAFE","Execution added after capacity disposal");
                }
            });
    }
    private void audit(UUID tenant,UUID entity,String action,String actor,String reason){jdbc.update("INSERT INTO platform.provisioning_capacity_audit(audit_id,tenant_id,entity_id,action,actor_id,reason) VALUES(:id,:tenant,:entity,:action,:actor,:reason)",new MapSqlParameterSource("id",UUID.randomUUID()).addValue("tenant",tenant).addValue("entity",entity).addValue("action",action).addValue("actor",actor).addValue("reason",reason));}
    private void lockTenant(UUID tenant){if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant AND status='ACTIVE' FOR UPDATE",Map.of("tenant",tenant),(rs,n)->rs.getObject(1)).isEmpty())throw invalid("Active tenant required");}
    private Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),java.sql.Timestamp.class).toInstant();}
    private static DomainException invalid(String message){return MonitoringProfileService.invalid(message);}
}
