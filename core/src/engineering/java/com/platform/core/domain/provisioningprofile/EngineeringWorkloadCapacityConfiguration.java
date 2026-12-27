package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.licensing.engineering.EngineeringContextService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** The engineering build's one capacity authority; the release configuration is not compiled into it. */
@Configuration(proxyBeanMethods = false)
public class EngineeringWorkloadCapacityConfiguration {
    @Bean EngineeringWorkloadCapacityAuthority workloadCapacityAuthority(EngineeringContextService contexts,
            QualifiedWorkloadModelService models, NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        return new EngineeringWorkloadCapacityAuthority(contexts, models, jdbc, json);
    }
}
