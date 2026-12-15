package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.sensorcontrol.desiredstate.*;
import org.springframework.jdbc.core.namedparam.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** TEST-ONLY simulated ordinary model in an isolated fixture database. No measured/runtime qualification claim. */
public final class QualifiedWorkloadFixtures {
    private QualifiedWorkloadFixtures(){}
    public static QualifiedWorkloadModelService models(NamedParameterJdbcTemplate jdbc,ObjectMapper json){return new QualifiedWorkloadModelService(jdbc,json);}
    public static MonitoringProfileService profiles(NamedParameterJdbcTemplate jdbc,ObjectMapper json){return new MonitoringProfileService(jdbc,json,models(jdbc,json));}
    public static ProvisioningCapacityService capacities(NamedParameterJdbcTemplate jdbc,ObjectMapper json){return new ProvisioningCapacityService(jdbc,models(jdbc,json));}
    public static SensorRuntimeDesiredConfig control(){return new SensorRuntimeDesiredConfig(SensorLogLevel.INFO,
        new SensorSchedulerDesiredConfig(4,16,32,64,1048576,5000,10000,3,100,1000,500,Map.of(SensorSchedulerPoolName.NETWORK_POLL,new SensorSchedulerPoolConfig(2,8))),
        new SensorTransportDesiredConfig(10000,1048576,1048576,100,524288));}
    public static QualifiedWorkloadModelService.Qualified seed(NamedParameterJdbcTemplate jdbc,ObjectMapper json,MonitoringProfileService.ProfileDefinition definition){
        try {
            var model=models(jdbc,json);var demand=definition.demand();
            var evidence=new HashMap<String,String>();for(String k:List.of("hardwareProfile","rttLoss","metricEncodingRetention","worstCaseRetries","snmpSecurity","workingSetRecovery","nonRecurringWorkload"))evidence.put(k,"sha256:"+"e".repeat(64));
            var plan=new QualifiedWorkloadModelService.PlanCalibration(model.planSha256(definition),demand.coreBytes(),demand.sensorBytes(),demand.sensorUnits(),evidence,definition.monitors(),demand.coreResourceId(),demand.sensorStorageResourceId());
            var calibration=new QualifiedWorkloadModelService.Calibration(demand.costModelVersion(),control(),new BigDecimal("1000"),BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,List.of(plan),Instant.now().plusSeconds(3600),false);
            byte[] bytes=json.copy().findAndRegisterModules().writeValueAsBytes(calibration);
            model.importQualified(bytes,QualifiedWorkloadModelService.sha(bytes),"TEST_ONLY_SIMULATED_ORDINARY_QUALIFICATION");return model.locked(demand.costModelVersion());
        }catch(java.io.IOException ex){throw new AssertionError(ex);}
    }
    public static void bindSensorObservation(NamedParameterJdbcTemplate jdbc,UUID tenant,String sensor,QualifiedWorkloadModelService.Qualified qualified){
        String checksum=QualifiedWorkloadModelService.controlChecksum(qualified);
        var p=new MapSqlParameterSource("tenant",tenant).addValue("sensor",sensor).addValue("checksum",checksum).addValue("configuration",SensorControlDesiredConfigJson.toJson(control())).addValue("model",qualified.calibration().modelVersion()).addValue("qualification",qualified.artifactSha256());
        jdbc.update("INSERT INTO platform.sensor_control_state(tenant_id,sensor_id,desired_schema_version,desired_generation,desired_checksum,desired_config_json,desired_by,desired_at,applied_generation,applied_checksum,applied_at,observed_generation,observed_checksum,observed_outcome,updated_at) VALUES(:tenant,:sensor,1,1,:checksum,CAST(:configuration AS jsonb),'synthetic-fixture',clock_timestamp(),1,:checksum,clock_timestamp(),1,:checksum,'APPLIED',clock_timestamp()) ON CONFLICT DO NOTHING",p);
        jdbc.update("UPDATE platform.provisioning_resource_budget SET recurring_generation=0,recurring_checksum='',control_generation=1,control_checksum=:checksum,qualification_sha256=:qualification,used=1 WHERE tenant_id=:tenant AND sensor_id=:sensor AND kind='SENSOR_CAPACITY' AND model_version=:model",p);
    }
}
