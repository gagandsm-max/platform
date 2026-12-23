package com.platform.core.domain.provisioningprofile;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Only the release source set wires the strict measured authority. */
@Configuration(proxyBeanMethods=false)
public class WorkloadCapacityConfiguration {
    @Bean WorkloadCapacityAuthority workloadCapacityAuthority(QualifiedWorkloadModelService models){
        return new MeasuredWorkloadCapacityAdapter(models);
    }
}
