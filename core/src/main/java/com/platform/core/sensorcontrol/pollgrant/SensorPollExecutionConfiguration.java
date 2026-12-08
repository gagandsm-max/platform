package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.sensorcontrol.*;
import com.platform.core.sensorcontrol.incarnation.SensorExecutionIncarnationRepository;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
@Configuration
public class SensorPollExecutionConfiguration {
 @Bean SensorPollLeaseRepository sensorPollLeaseRepository(NamedParameterJdbcTemplate jdbc,SensorPollGrantRepository grants){return new SensorPollLeaseRepository(jdbc,grants);}
 @Bean SensorPollGrantIssuer sensorPollGrantIssuer(SensorControlRepository sensors,EntityManagementEndpointRepository endpoints,SensorPollGrantRepository grants,SecurityAuditEmitter audit){return new SensorPollGrantIssuer(sensors,endpoints,grants,audit);}
 @Bean SensorPollExecutionService sensorPollExecutionService(SensorPollLeaseRepository leases,SensorPollGrantBindingRepository bindings,SensorControlRepository sensors,SensorExecutionIncarnationRepository incarnations,EntityManagementEndpointRepository endpoints,SensorPollGrantIssuer issuer,SensorBoundPollGrantService bound,com.platform.core.domain.licensing.EntitlementAdmissionService licensing){var service=new SensorPollExecutionService(leases,bindings,sensors,incarnations,endpoints,issuer,bound,licensing);bound.configureExecution(service);return service;}
}
