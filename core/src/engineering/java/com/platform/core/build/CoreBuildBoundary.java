package com.platform.core.build;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** Early build boundary; executes after ConfigData and before bean/database initialization. */
public final class CoreBuildBoundary implements EnvironmentPostProcessor,Ordered {
    @Override public int getOrder(){ return Ordered.LOWEST_PRECEDENCE; }
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment,SpringApplication application) {
        // Deliberately unavailable: no approved context/installer exists in WO-S1.
        throw new IllegalStateException("ENGINEERING_SPIKE_NOT_ADMITTED");
    }
}
