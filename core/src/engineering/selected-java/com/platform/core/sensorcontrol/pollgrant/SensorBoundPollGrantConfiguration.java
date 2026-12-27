package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.incarnation.SensorExecutionIncarnationRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
@Configuration
public class SensorBoundPollGrantConfiguration {
    @Bean SensorPollGrantBindingRepository sensorPollGrantBindingRepository(NamedParameterJdbcTemplate jdbc,SensorPollGrantRepository grants) {
        return new SensorPollGrantBindingRepository(jdbc,grants);
    }
    @Bean SensorExecutionIncarnationRepository sensorExecutionIncarnationRepository(NamedParameterJdbcTemplate jdbc) {
        return new SensorExecutionIncarnationRepository(jdbc);
    }
    @Bean EngineeringGrantAssociations engineeringGrantAssociations(
            com.platform.core.domain.licensing.engineering.EngineeringContextService contexts,NamedParameterJdbcTemplate jdbc) {
        return new EngineeringGrantAssociations(contexts,jdbc);
    }
    @Bean SensorBoundPollGrantService sensorBoundPollGrantService(SensorPollGrantAccess access,SensorPollGrantBindingRepository bindings,
            SensorExecutionIncarnationRepository incarnations,EntityManagementEndpointRepository endpoints,SensorControlRepository sensors,
            EngineeringGrantAssociations associations) {
        return new SensorBoundPollGrantService(access,bindings,incarnations,endpoints,sensors,associations);
    }
}
