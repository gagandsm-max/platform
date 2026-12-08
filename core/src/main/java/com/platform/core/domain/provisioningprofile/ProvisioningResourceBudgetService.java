package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.sensorcontrol.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** Authenticated observations, not customer capacity assertions. All methods join the caller transaction. */
@Service
@Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
public class ProvisioningResourceBudgetService {
    private final NamedParameterJdbcTemplate jdbc;
    private final SensorControlRepository sensors;
    private final java.time.Duration maximumObservationAge;
    public ProvisioningResourceBudgetService(NamedParameterJdbcTemplate jdbc,SensorControlRepository sensors,
            @org.springframework.beans.factory.annotation.Value("${platform.provisioning.resource-observation-max-age:PT1M}") java.time.Duration maximumObservationAge){
        this.jdbc=jdbc;this.sensors=sensors;
        if(maximumObservationAge==null||maximumObservationAge.isNegative()||maximumObservationAge.isZero()||maximumObservationAge.compareTo(java.time.Duration.ofHours(1))>0)throw invalid("Resource observation age must be bounded between zero and one hour");
        this.maximumObservationAge=maximumObservationAge;
    }
    /** Only the existing verified mTLS Sensor path calls this method; resource ID is physical volume identity. */
    public void recordSensorStorage(ResolvedSensorAuthority authority,String resourceId,long totalBytes,long usedBytes,Instant observedAt,Instant validUntil) {
        var identity=lockIdentity(authority);numbers(BigDecimal.valueOf(totalBytes),BigDecimal.valueOf(usedBytes));
        save(key("SENSOR_STORAGE",identity.tenantId(),identity.sensorId(),resourceId),identity.tenantId(),identity.sensorId(),resourceId,"SENSOR_STORAGE",BigDecimal.valueOf(totalBytes),BigDecimal.valueOf(usedBytes),"BYTES",authority.credentialId()+":"+authority.fingerprintSha256(),observedAt,min(validUntil,sensors.lockCredentialForShare(authority.credentialId()).notAfter()));
    }
    /** Called by trusted Core filesystem probe using actual FileStore bytes, never by browser input. */
    public void recordCoreStorage(String resourceId,long totalBytes,long usedBytes,Instant observedAt,Instant validUntil) {
        numbers(BigDecimal.valueOf(totalBytes),BigDecimal.valueOf(usedBytes));
        save(key("CORE_STORAGE",null,null,resourceId),null,null,resourceId,"CORE_STORAGE",BigDecimal.valueOf(totalBytes),BigDecimal.valueOf(usedBytes),"BYTES","CORE_FILESTORE:"+resourceId,observedAt,validUntil);
    }
    /** Governance ingress only. Core config must supply a real certified version/reference, not a planning target.
     * No HTTP API accepts a 'certified=true' assertion. New envelope versions are immutable. */
    public void configureSensorEnvelope(UUID tenant,String sensor,String modelVersion,BigDecimal capacity,String certifiedReference,Instant validUntil) {
        MonitoringProfileService.text(modelVersion);MonitoringProfileService.text(certifiedReference);numbers(capacity,BigDecimal.ZERO);
        lockTenant(tenant);sensors.lockPrincipalForShare(tenant,sensor);
        if(validUntil==null||!validUntil.isAfter(now()))throw invalid("Current certified envelope required");
        var p=new MapSqlParameterSource("tenant",tenant).addValue("sensor",sensor).addValue("model",modelVersion).addValue("capacity",capacity).addValue("reference",certifiedReference).addValue("until",validUntil);
        jdbc.update("INSERT INTO platform.provisioning_sensor_envelope(tenant_id,sensor_id,model_version,capacity,certification_reference,valid_until) VALUES(:tenant,:sensor,:model,:capacity,:reference,:until) ON CONFLICT DO NOTHING",p);
        var exact=jdbc.queryForObject("SELECT count(*) FROM platform.provisioning_sensor_envelope WHERE tenant_id=:tenant AND sensor_id=:sensor AND model_version=:model AND capacity=:capacity AND certification_reference=:reference AND valid_until=:until",p,Integer.class);
        if(exact==null||exact!=1)throw new DomainException("CAPACITY_MODEL_CONFLICT","Certified capacity model revision is immutable");
    }
    /** Sensor may report measured occupancy only; total capacity comes from governed Core envelope. */
    public void recordSensorCapacity(ResolvedSensorAuthority authority,String modelVersion,BigDecimal usedUnits,Instant observedAt,Instant validUntil) {
        var identity=lockIdentity(authority);MonitoringProfileService.text(modelVersion);
        var p=new MapSqlParameterSource("tenant",identity.tenantId()).addValue("sensor",identity.sensorId()).addValue("model",modelVersion);
        var rows=jdbc.query("SELECT capacity,valid_until,certification_reference FROM platform.provisioning_sensor_envelope WHERE tenant_id=:tenant AND sensor_id=:sensor AND model_version=:model AND valid_until>clock_timestamp() FOR SHARE",p,(rs,n)->new Envelope(rs.getBigDecimal(1),rs.getTimestamp(2).toInstant(),rs.getString(3)));
        if(rows.isEmpty())throw new DomainException("CAPACITY_ENVELOPE_UNAVAILABLE","No current certified Sensor execution envelope");
        var envelope=rows.get(0);numbers(envelope.capacity(),usedUnits);
        save(key("SENSOR_CAPACITY",identity.tenantId(),identity.sensorId(),modelVersion),identity.tenantId(),identity.sensorId(),modelVersion,"SENSOR_CAPACITY",envelope.capacity(),usedUnits,modelVersion,authority.credentialId()+":"+authority.fingerprintSha256(),observedAt,min(validUntil,min(envelope.until(),sensors.lockCredentialForShare(authority.credentialId()).notAfter())));
    }
    private SensorPrincipal lockIdentity(ResolvedSensorAuthority authority) {
        if(authority==null)throw invalid("Resolved authenticated Sensor authority required");
        var scope=authority.scope();lockTenant(scope.tenantId());
        var principal=sensors.lockPrincipalForShare(scope.tenantId(),scope.sensorId());
        var credential=sensors.lockCredentialForShare(authority.credentialId());
        var now=now();
        if(principal.status()!=SensorLifecycleStatus.ACTIVE||!credential.tenantId().equals(scope.tenantId())||!credential.sensorId().equals(scope.sensorId())||!credential.fingerprintSha256().equals(authority.fingerprintSha256())||!credential.isValidAt(now)||!credential.notAfter().isAfter(now))
            throw new DomainException("SENSOR_AUTHORITY_INVALID","Current active Sensor credential binding required");
        return principal;
    }
    private void save(String key,UUID tenant,String sensor,String resource,String kind,BigDecimal capacity,BigDecimal used,String model,String source,Instant observed,Instant until) {
        MonitoringProfileService.text(resource);MonitoringProfileService.text(source);
        Instant now=now();
        if(observed==null||until==null||observed.isAfter(now)||!until.isAfter(now)||!until.isAfter(observed)||!observed.plus(maximumObservationAge).isAfter(now))throw invalid("Fresh bounded observation required");
        until=min(until,observed.plus(maximumObservationAge));
        var p=new MapSqlParameterSource("key",key).addValue("tenant",tenant).addValue("sensor",sensor).addValue("resource",resource).addValue("kind",kind).addValue("capacity",capacity).addValue("used",used).addValue("model",model).addValue("source",source).addValue("observed",observed).addValue("until",until);
        int updated=jdbc.update("INSERT INTO platform.provisioning_resource_budget(resource_key,tenant_id,sensor_id,resource_id,kind,capacity,used,model_version,source_reference,observed_at,valid_until) VALUES(:key,:tenant,:sensor,:resource,:kind,:capacity,:used,:model,:source,:observed,:until) ON CONFLICT(resource_key) DO UPDATE SET capacity=EXCLUDED.capacity,used=EXCLUDED.used,model_version=EXCLUDED.model_version,source_reference=EXCLUDED.source_reference,observed_at=EXCLUDED.observed_at,valid_until=EXCLUDED.valid_until,received_at=clock_timestamp() WHERE EXCLUDED.observed_at>platform.provisioning_resource_budget.observed_at",p);
        if(updated!=1)throw new DomainException("CAPACITY_OBSERVATION_STALE","Resource observations must advance monotonically");
    }
    private void lockTenant(UUID tenant){if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant AND status='ACTIVE' FOR UPDATE",Map.of("tenant",tenant),(rs,n)->rs.getObject(1)).isEmpty())throw invalid("Active tenant required");}
    private Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),java.sql.Timestamp.class).toInstant();}
    static String key(String kind,UUID tenant,String sensor,String resource){MonitoringProfileService.text(resource);return kind+":"+(tenant==null?"CORE":tenant+":"+sensor)+":"+resource;}
    private static void numbers(BigDecimal capacity,BigDecimal used){if(capacity==null||used==null||capacity.signum()<=0||used.signum()<0||used.compareTo(capacity)>0||capacity.precision()>30||used.precision()>30||capacity.scale()>9||used.scale()>9)throw invalid("Measured capacity and occupancy out of bounds");}
    private static Instant min(Instant a,Instant b){if(a==null||b==null)throw invalid("Bounded validity required");return a.isBefore(b)?a:b;}
    private static DomainException invalid(String message){return MonitoringProfileService.invalid(message);}
    private record Envelope(BigDecimal capacity,Instant until,String reference) {}
}
