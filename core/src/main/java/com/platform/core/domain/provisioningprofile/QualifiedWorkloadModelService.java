package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.platform.core.domain.DomainException;
import com.platform.core.sensorcontrol.desiredstate.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** Trusted qualification import, exact poll/control binding and measured occupancy pricing.
 * No browser may publish a calibration or choose coefficients. No production model is seeded.
 */
@Service
@Transactional(value="transactionManager",propagation=Propagation.MANDATORY,noRollbackFor=DomainException.class)
public class QualifiedWorkloadModelService {
    public record PlanCalibration(String planSha256,long coreBytes,long sensorBytes,BigDecimal sensorUnits,Map<String,String> evidence,
            List<MonitoringProfileService.MonitorTemplate> monitors,String coreResourceId,String sensorStorageResourceId) {
        public PlanCalibration {evidence=evidence==null?Map.of():Map.copyOf(evidence);monitors=monitors==null?List.of():List.copyOf(monitors);}
    }
    public record Calibration(String modelVersion,SensorRuntimeDesiredConfig controlConfiguration,
            BigDecimal executionCapacity,BigDecimal baselineUnits,BigDecimal activeJobUnits,
            BigDecimal queuedJobUnits,BigDecimal trackedAssignmentUnits,List<PlanCalibration> plans,
            Instant validUntil,boolean synthetic) {
        public Calibration {plans=plans==null?List.of():List.copyOf(plans);}
    }
    public record Qualified(Calibration calibration,String artifactSha256,String approvalReference) {}
    public record SchedulerObservation(String state,int activeWorkers,int queueDepth,int trackedAssignments,
                                       int trackedJobs,int configuredWorkers,int queueCapacity) {}
    private static final Set<String> EVIDENCE=Set.of("hardwareProfile","rttLoss","metricEncodingRetention","worstCaseRetries","snmpSecurity","workingSetRecovery","nonRecurringWorkload");
    private final NamedParameterJdbcTemplate jdbc;private final ObjectMapper json;private final boolean engineering;
    @org.springframework.beans.factory.annotation.Autowired
    public QualifiedWorkloadModelService(NamedParameterJdbcTemplate jdbc,ObjectMapper json){this(jdbc,json,false);}
    QualifiedWorkloadModelService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,boolean engineering){
        this.jdbc=jdbc;this.json=json.copy().findAndRegisterModules().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);this.engineering=engineering;
    }
    /** Import authority supplies an independently accepted artifact fingerprint and approval reference.
     * Verifies original bytes BEFORE parsing; caller must not derive the expected pin from this payload.
     * This method has no HTTP route and may only be called by governed Core qualification configuration.
     */
    public void importQualified(byte[] artifact,String independentlyPinnedSha256,String approvalReference){
        if(artifact!=null)artifact=artifact.clone();
        if(artifact==null||artifact.length==0||artifact.length>262144||!hex(independentlyPinnedSha256)||!sha(artifact).equals(independentlyPinnedSha256))throw deny("WORKLOAD_QUALIFICATION_INTEGRITY");
        MonitoringProfileService.text(approvalReference);var model=parse(artifact);validate(model);
        var p=new MapSqlParameterSource("version",model.modelVersion()).addValue("artifact",new String(artifact,java.nio.charset.StandardCharsets.UTF_8)).addValue("bytes",artifact).addValue("sha",independentlyPinnedSha256).addValue("approval",approvalReference).addValue("until",java.sql.Timestamp.from(model.validUntil())).addValue("synthetic",model.synthetic());
        jdbc.update("INSERT INTO platform.qualified_workload_model(model_version,artifact,artifact_bytes,artifact_sha256,approval_reference,valid_until,synthetic) VALUES(:version,CAST(:artifact AS jsonb),:bytes,:sha,:approval,:until,:synthetic) ON CONFLICT DO NOTHING",p);
        var accepted=locked(model.modelVersion());
        if(!accepted.artifactSha256().equals(independentlyPinnedSha256)||!accepted.approvalReference().equals(approvalReference))throw deny("WORKLOAD_MODEL_VERSION_CONFLICT");
    }
    public Qualified locked(String modelVersion){
        MonitoringProfileService.text(modelVersion);
        var rows=jdbc.query("SELECT artifact_bytes,artifact_sha256,approval_reference,synthetic FROM platform.qualified_workload_model WHERE model_version=:version AND valid_until>clock_timestamp() FOR SHARE",Map.of("version",modelVersion),(rs,n)->{
            byte[] bytes=rs.getBytes(1);String digest=rs.getString(2);
            if(!sha(bytes).equals(digest))throw deny("WORKLOAD_QUALIFICATION_INTEGRITY");
            var model=parse(bytes);validate(model);
            if(!modelVersion.equals(model.modelVersion())||model.synthetic()!=rs.getBoolean(4))throw deny("WORKLOAD_QUALIFICATION_INTEGRITY");
            return new Qualified(model,digest,rs.getString(3));
        });
        if(rows.size()!=1)throw deny("WORKLOAD_MODEL_UNAVAILABLE");return rows.get(0);
    }
    public Qualified require(MonitoringProfileService.ProfileDefinition definition){
        var qualified=locked(definition.demand().costModelVersion());String plan=planSha256(definition);
        var calibration=qualified.calibration().plans().stream().filter(p->p.planSha256().equals(plan)).findFirst().orElseThrow(()->deny("WORKLOAD_PLAN_UNQUALIFIED"));
        requireDemandAtLeast(definition.demand(),calibration);return qualified;
    }
    static void requireDemandAtLeast(MonitoringProfileService.Demand demand,PlanCalibration qualified){
        if(demand.coreBytes()<qualified.coreBytes()||demand.sensorBytes()<qualified.sensorBytes()||demand.sensorUnits().compareTo(qualified.sensorUnits())<0)throw deny("WORKLOAD_DEMAND_UNDERSTATED");
    }
    public String planSha256(MonitoringProfileService.ProfileDefinition definition){
        // Complete immutable protocol parameters bind GETBULK/walk/OID/bytes/sample/timeouts;
        // physical placement participates so another volume cannot inherit the calibration.
        try{return sha(json.writeValueAsBytes(Map.of("schema",1,"monitors",definition.monitors(),"coreResourceId",definition.demand().coreResourceId(),"sensorStorageResourceId",definition.demand().sensorStorageResourceId())));}catch(Exception ex){throw deny("WORKLOAD_PLAN_INVALID");}
    }
    public BigDecimal measuredUnits(Qualified qualified,SchedulerObservation observed){
        var model=qualified.calibration();var scheduler=model.controlConfiguration().scheduler();
        int workers=scheduler.pools().values().stream().mapToInt(SensorSchedulerPoolConfig::workers).sum();
        int queue=scheduler.pools().values().stream().mapToInt(SensorSchedulerPoolConfig::queueDepth).sum();
        if(observed==null||!"RUNNING".equals(observed.state())||observed.configuredWorkers()!=workers||observed.queueCapacity()!=queue||observed.activeWorkers()<0||observed.activeWorkers()>workers||observed.queueDepth()<0||observed.queueDepth()>queue||observed.trackedAssignments()<0||observed.trackedAssignments()>scheduler.maxTrackedAssignments()||observed.trackedJobs()<0||observed.trackedJobs()>scheduler.maxTrackedJobs()||observed.trackedJobs()<observed.activeWorkers()+observed.queueDepth())throw deny("WORKLOAD_MEASUREMENT_INVALID");
        return model.baselineUnits().add(model.activeJobUnits().multiply(BigDecimal.valueOf(observed.activeWorkers())))
                .add(model.queuedJobUnits().multiply(BigDecimal.valueOf(observed.queueDepth())))
                .add(model.trackedAssignmentUnits().multiply(BigDecimal.valueOf(observed.trackedAssignments())));
    }
    public void requireCurrentPlanQualification(UUID tenant,String sensor,Qualified qualified){
        var allowed=qualified.calibration().plans().stream().flatMap(p->p.monitors().stream()).toList();
        jdbc.query("SELECT * FROM platform.sensor_recurring_assignment WHERE tenant_id=:tenant AND sensor_id=:sensor FOR SHARE",Map.of("tenant",tenant,"sensor",sensor),rs->{
            String protocol=rs.getString("protocol"),params=rs.getString("protocol_params_json");
            var snmp="SNMP".equals(protocol)?com.platform.core.domain.recurring.RecurringScheduleBounds.parseAndValidateSnmpParams(params):null;
            var icmp="ICMP".equals(protocol)?com.platform.core.domain.recurring.RecurringScheduleBounds.parseIcmp(params):null;
            var template=new MonitoringProfileService.MonitorTemplate(rs.getString("monitor_definition_id"),rs.getString("scheduling_class"),rs.getString("execution_class"),rs.getLong("cadence_ms"),rs.getLong("freshness_ms"),rs.getInt("phase_version"),rs.getLong("execution_timeout_ms"),protocol,
                snmp==null?null:new MonitoringProfileService.SnmpTemplate(snmp.port(),snmp.version(),snmp.operation(),snmp.oids(),snmp.timeoutMs(),snmp.limits()),
                icmp==null?null:new MonitoringProfileService.IcmpTemplate(icmp.ipVersion(),icmp.samples(),icmp.timeoutMs()));
            if(!allowed.contains(template))throw deny("WORKLOAD_PLAN_UNQUALIFIED");
        });
    }
    public static String controlChecksum(Qualified qualified){return SensorControlDesiredChecksum.compute(qualified.calibration().controlConfiguration());}
    public void requireCurrentCapacityBinding(UUID tenant,String sensor,Qualified qualified){
        var p=new MapSqlParameterSource("tenant",tenant).addValue("sensor",sensor).addValue("model",qualified.calibration().modelVersion()).addValue("sha",qualified.artifactSha256()).addValue("control",controlChecksum(qualified));
        Integer count=jdbc.queryForObject("""
            SELECT count(*) FROM platform.provisioning_resource_budget b
            JOIN platform.sensor_control_state c ON c.tenant_id=b.tenant_id AND c.sensor_id=b.sensor_id
            LEFT JOIN platform.sensor_recurring_state r ON r.tenant_id=b.tenant_id AND r.sensor_id=b.sensor_id
            WHERE b.tenant_id=:tenant AND b.sensor_id=:sensor AND b.kind='SENSOR_CAPACITY' AND b.model_version=:model
              AND b.qualification_sha256=:sha AND b.control_checksum=:control
              AND b.control_generation=c.desired_generation AND c.applied_generation=c.desired_generation
              AND b.control_checksum=c.desired_checksum AND c.applied_checksum=c.desired_checksum
              AND b.recurring_generation=COALESCE(r.desired_generation,0)
              AND b.recurring_checksum=COALESCE(r.desired_checksum,'')
              AND COALESCE(r.applied_generation,0)=COALESCE(r.desired_generation,0)
              AND COALESCE(r.applied_checksum,'')=COALESCE(r.desired_checksum,'')
              AND b.valid_until>clock_timestamp()
            """,p,Integer.class);
        if(count==null||count!=1)throw deny("WORKLOAD_MEASUREMENT_STALE");
    }
    private Calibration parse(byte[] bytes){try{return json.readValue(bytes,Calibration.class);}catch(Exception ex){throw deny("WORKLOAD_QUALIFICATION_INVALID");}}
    private void validate(Calibration model){
        if(model==null||(!engineering&&model.synthetic())||model.validUntil()==null||!model.validUntil().isAfter(now())||model.plans().isEmpty()||model.plans().size()>512)throw deny("WORKLOAD_QUALIFICATION_INVALID");
        MonitoringProfileService.text(model.modelVersion());SensorControlDesiredConfigValidator.validate(model.controlConfiguration());
        for(var n:new BigDecimal[]{model.executionCapacity(),model.baselineUnits(),model.activeJobUnits(),model.queuedJobUnits(),model.trackedAssignmentUnits()})if(n==null||n.signum()<=0||n.precision()>30||n.precision()-n.scale()>29||n.scale()>9)throw deny("WORKLOAD_QUALIFICATION_INVALID");
        var limits=model.controlConfiguration().scheduler();
        var worst=model.baselineUnits().add(model.activeJobUnits().multiply(BigDecimal.valueOf(limits.pools().values().stream().mapToInt(SensorSchedulerPoolConfig::workers).sum())))
            .add(model.queuedJobUnits().multiply(BigDecimal.valueOf(limits.pools().values().stream().mapToInt(SensorSchedulerPoolConfig::queueDepth).sum())))
            .add(model.trackedAssignmentUnits().multiply(BigDecimal.valueOf(limits.maxTrackedAssignments())));
        if(worst.precision()>30||worst.precision()-worst.scale()>29)throw deny("WORKLOAD_QUALIFICATION_INVALID");
        var plans=new HashSet<String>();
        for(var plan:model.plans()){
            var represented=new MonitoringProfileService.ProfileDefinition(plan.monitors(),new MonitoringProfileService.Demand(plan.coreResourceId(),plan.coreBytes(),plan.sensorStorageResourceId(),plan.sensorBytes(),plan.sensorUnits(),model.modelVersion(),new BigDecimal("1.20")),1);
            MonitoringProfileService.validate(represented);
            if(!plan.planSha256().equals(planSha256(represented)))throw deny("WORKLOAD_QUALIFICATION_INVALID");
            if(!hex(plan.planSha256())||!plans.add(plan.planSha256())||plan.coreBytes()<0||plan.sensorBytes()<0||plan.sensorUnits()==null||plan.sensorUnits().signum()<=0||plan.sensorUnits().precision()>30||plan.sensorUnits().precision()-plan.sensorUnits().scale()>29||plan.sensorUnits().scale()>9||!plan.evidence().keySet().equals(EVIDENCE)||plan.evidence().values().stream().anyMatch(v->v==null||!v.matches("sha256:[0-9a-f]{64}")))throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
    }
    private Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),java.sql.Timestamp.class).toInstant();}
    static String sha(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception ex){throw new IllegalStateException(ex);}}
    private static boolean hex(String value){return value!=null&&value.matches("[0-9a-f]{64}");}
    static DomainException deny(String code){return new DomainException(code,"Qualified workload authority or bounded execution evidence unavailable");}
}
