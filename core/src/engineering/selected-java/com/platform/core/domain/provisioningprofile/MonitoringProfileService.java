package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Immutable tenant profile revisions. No built-in commercial limits, MWU weights or secret fields. */
@Service
public class MonitoringProfileService {
    public record SnmpTemplate(int port,String version,String operation,List<String> oids,long timeoutMs,SnmpParams.SnmpLimits limits) {
        public SnmpTemplate {oids=oids==null?null:List.copyOf(oids);}
        public SnmpParams bind(String target){return RecurringScheduleBounds.requireSnmp(new SnmpParams(target,port,version,operation,oids,timeoutMs,limits));}
    }
    public record IcmpTemplate(int ipVersion,int samples,long timeoutMs) {
        public IcmpParams bind(String target){return new IcmpParams(target,ipVersion,samples,timeoutMs);}
    }
    public record MonitorTemplate(String monitorDefinitionId,String schedulingClass,String executionClass,
            long cadenceMs,long freshnessMs,int phaseVersion,long executionTimeoutMs,String protocol,
            SnmpTemplate snmp,IcmpTemplate icmp) {}
    /** Resource IDs name physical volumes, not logical stores. Units have the explicit cost-model version. */
    public record Demand(String coreResourceId,long coreBytes,String sensorStorageResourceId,long sensorBytes,
            BigDecimal sensorUnits,String costModelVersion,BigDecimal uncertaintyMultiplier) {}
    public record ProfileDefinition(List<MonitorTemplate> monitors,Demand demand,long maximumPreflightAgeMs) {
        public ProfileDefinition {monitors=monitors==null?null:List.copyOf(monitors);}
    }
    public record ProfileSnapshot(UUID tenantId,UUID profileId,long version,String digest,ProfileDefinition definition) {
        public java.time.Duration maximumPreflightAge(){return java.time.Duration.ofMillis(definition.maximumPreflightAgeMs());}
        public List<SensorRecurringAssignmentService.AssignmentInput> bind(UUID entity,String target,String credentialRef) {
            return definition.monitors().stream().map(m -> {
                String assignment=UUID.nameUUIDFromBytes((profileId+":"+version+":"+entity+":"+m.monitorDefinitionId()).getBytes(StandardCharsets.UTF_8)).toString();
                var snmp=m.snmp()==null?null:m.snmp().bind(target);
                var icmp=m.icmp()==null?null:m.icmp().bind(target);
                return new SensorRecurringAssignmentService.AssignmentInput(assignment,entity.toString(),m.monitorDefinitionId(),m.schedulingClass(),m.executionClass(),m.cadenceMs(),m.freshnessMs(),m.phaseVersion(),m.executionTimeoutMs(),"ICMP".equals(m.protocol())?"":credentialRef,m.protocol(),snmp,null,icmp);
            }).toList();
        }
    }
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final WorkloadCapacityAuthority workload;
    public MonitoringProfileService(NamedParameterJdbcTemplate jdbc,ObjectMapper json){this(jdbc,json,new MeasuredWorkloadCapacityAdapter(new QualifiedWorkloadModelService(jdbc,json)));}
    MonitoringProfileService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,QualifiedWorkloadModelService workload){this(jdbc,json,new MeasuredWorkloadCapacityAdapter(workload));}
    @org.springframework.beans.factory.annotation.Autowired
    public MonitoringProfileService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,WorkloadCapacityAuthority workload){this.jdbc=jdbc;this.json=json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);this.workload=workload;}

    /** Caller enforces existing profile-management authorization; immutable duplicate content is idempotent. */
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
    public ProfileSnapshot publish(UUID tenant,UUID id,long version,ProfileDefinition definition,String actor,String reason) {
        Objects.requireNonNull(tenant);Objects.requireNonNull(id);text(actor);text(reason);
        if(version<1)throw invalid("Positive profile version required");
        validate(definition);EngineeringWorkloadCapacityAuthority.bindBeforeTenantLock(workload,tenant);workload.require(definition);
        if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant AND status='ACTIVE' FOR UPDATE",Map.of("tenant",tenant),(rs,n)->rs.getObject(1)).isEmpty())throw invalid("Active tenant required");
        String encoded=encode(definition),digest=digest(encoded);
        var p=new MapSqlParameterSource("tenant",tenant).addValue("profile",id).addValue("version",version).addValue("definition",encoded).addValue("digest",digest).addValue("actor",actor).addValue("reason",reason);
        jdbc.update("INSERT INTO platform.monitoring_profile_revision(tenant_id,profile_id,version,definition,content_sha256,created_by,reason) VALUES(:tenant,:profile,:version,CAST(:definition AS jsonb),:digest,:actor,:reason) ON CONFLICT DO NOTHING",p);
        var existing=lockedProfile(tenant,id,version);
        if(!digest.equals(existing.digest()))throw new DomainException("PROFILE_VERSION_CONFLICT","Immutable profile version already has different content");
        return existing;
    }

    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
    public ProfileSnapshot lockedProfile(UUID tenant,UUID id,long version) {
        var rows=jdbc.query("SELECT definition,content_sha256 FROM platform.monitoring_profile_revision WHERE tenant_id=:tenant AND profile_id=:profile AND version=:version FOR SHARE",Map.of("tenant",tenant,"profile",id,"version",version),(rs,n)->{
            try {var definition=json.readValue(rs.getString("definition"),ProfileDefinition.class);validate(definition);
                workload.require(definition);
                String expected=rs.getString("content_sha256");
                if(!expected.equals(digest(encode(definition))))throw new DomainException("PROFILE_INTEGRITY_FAILED","Immutable profile content digest mismatch");
                return new ProfileSnapshot(tenant,id,version,expected,definition);
            }catch(java.io.IOException ex){throw new DomainException("PROFILE_INTEGRITY_FAILED","Profile cannot be decoded");}
        });
        if(rows.isEmpty())throw new DomainException("PROFILE_UNAVAILABLE","Exact monitoring profile revision not found");
        return rows.get(0);
    }

    public static void validate(ProfileDefinition definition) {
        if(definition==null||definition.monitors()==null||definition.monitors().isEmpty()||definition.monitors().size()>RecurringScheduleBounds.MAX_ASSIGNMENTS)throw invalid("Bounded monitoring definitions required");
        if(definition.maximumPreflightAgeMs()<1||definition.maximumPreflightAgeMs()>86_400_000)throw invalid("Explicit bounded preflight freshness policy required");
        var ids=new HashSet<String>();
        for(var m:definition.monitors()){
            if(m==null||!ids.add(RecurringScheduleBounds.requireId("monitorDefinitionId",m.monitorDefinitionId())))throw invalid("Distinct monitor identities required");
            RecurringScheduleBounds.requireClass("schedulingClass",m.schedulingClass(),RecurringScheduleBounds.SCHEDULING_CLASSES);
            RecurringScheduleBounds.requireClass("executionClass",m.executionClass(),RecurringScheduleBounds.EXECUTION_CLASSES);
            // These profiles are the existing recurring network-poll contract, not a new execution path.
            if(!"NETWORK_POLL".equals(m.executionClass()))throw invalid("Recurring network polling execution required");
            RecurringScheduleBounds.requireCadence(m.cadenceMs());RecurringScheduleBounds.requireFreshness(m.freshnessMs());
            RecurringScheduleBounds.requireExecutionTimeout(m.executionTimeoutMs());RecurringScheduleBounds.requirePhaseVersion(m.phaseVersion());
            if(m.executionTimeoutMs()>m.cadenceMs())throw invalid("Execution must fit cadence");
            RecurringScheduleBounds.requireProtocol(m.protocol());
            if("SNMP".equals(m.protocol())){
                if(m.snmp()==null||m.icmp()!=null)throw invalid("SNMP-only parameters required");
                var s=m.snmp().bind("127.0.0.1");
                if(!Set.of("GET","GETNEXT","GETBULK","WALK","BULKWALK").contains(s.operation().toUpperCase(Locale.ROOT))||s.timeoutMs()>m.executionTimeoutMs())throw invalid("Bounded read-only SNMP operation required");
            } else {
                if(m.icmp()==null||m.snmp()!=null)throw invalid("ICMP-only parameters required");
                var p=m.icmp().bind(m.icmp().ipVersion()==4?"127.0.0.1":"::1");
                if(Math.multiplyExact((long)p.samples(),p.timeoutMs())>m.executionTimeoutMs())throw invalid("ICMP sample budget exceeds execution timeout");
            }
        }
        var d=definition.demand();
        if(d==null||d.coreBytes()<0||d.sensorBytes()<0||d.sensorUnits()==null||d.sensorUnits().signum()<=0||d.uncertaintyMultiplier()==null||d.uncertaintyMultiplier().compareTo(new BigDecimal("1.20"))<0)throw invalid("Explicit non-negative resource demand and at least 20 percent uncertainty required");
        text(d.coreResourceId());text(d.sensorStorageResourceId());text(d.costModelVersion());
        if(d.sensorUnits().precision()>30||d.sensorUnits().scale()>9||d.uncertaintyMultiplier().precision()>12||d.uncertaintyMultiplier().scale()>6)throw invalid("Resource numeric precision exceeds bounds");
    }
    static void text(String value){if(value==null||value.isBlank()||value.length()>256)throw invalid("Bounded nonblank provenance required");}
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception ex){throw invalid("Profile cannot be encoded");}}
    private static String digest(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception ex){throw new IllegalStateException(ex);}}
    static DomainException invalid(String message){return new DomainException("VALIDATION_FAILED",message);}
}
