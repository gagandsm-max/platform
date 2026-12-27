package com.platform.core.domain.onboarding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Uses the existing Spring scheduling infrastructure; disabled admission and execution by default. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name="platform.onboarding.bulk.executor.enabled",havingValue="true")
public class AsyncBulkOnboardingScheduler {
    private static final Logger log=LoggerFactory.getLogger(AsyncBulkOnboardingScheduler.class);
    private final AsyncBulkOnboardingService service;
    public AsyncBulkOnboardingScheduler(AsyncBulkOnboardingService service){this.service=service;}
    @Scheduled(fixedDelayString="${platform.onboarding.bulk.executor.interval-ms:1000}")
    public void runBoundedTick(){try{service.tick();}catch(RuntimeException ex){log.warn("Async onboarding tick rolled back error_code=BULK_EXECUTOR_TICK_FAILED failure_class={}",ex.getClass().getSimpleName());}}
}
