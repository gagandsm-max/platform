package com.platform.core.build;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** Early build boundary; executes after ConfigData and before bean/database initialization. */
public final class CoreBuildBoundary implements EnvironmentPostProcessor,Ordered {
    @Override public int getOrder(){ return Ordered.LOWEST_PRECEDENCE; }
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment,SpringApplication application) {
        if (java.util.Arrays.asList(environment.getActiveProfiles()).contains("poc-engineering")
                || environment.containsProperty("platform.engineering.enabled")
                || environment.containsProperty("platform.engineering.context")) {
            throw new IllegalStateException("RELEASE_BUILD_REJECTS_LAB_CONFIGURATION");
        }
    }
}
