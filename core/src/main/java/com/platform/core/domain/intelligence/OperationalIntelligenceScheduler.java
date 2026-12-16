package com.platform.core.domain.intelligence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Governed Core scheduling hook using Spring's built-in {@link EnableScheduling}.
 * Disabled cleanly in tests or profiles where {@code platform.operational-intelligence.scheduler.enabled=false}.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
        name = "platform.operational-intelligence.scheduler.enabled",
        havingValue = "true"
)
public class OperationalIntelligenceScheduler {

    private static final Logger log = LoggerFactory.getLogger(OperationalIntelligenceScheduler.class);

    private final OperationalIntelligencePipelineService pipelineService;

    public OperationalIntelligenceScheduler(OperationalIntelligencePipelineService pipelineService) {
        this.pipelineService = pipelineService;
    }

    @Scheduled(fixedDelayString = "${platform.operational-intelligence.scheduler.interval-ms:30000}")
    public void runBoundedEvaluationCycle() {
        try {
            pipelineService.runScheduledTick();
        } catch (RuntimeException ex) {
            log.warn("Operational intelligence scheduled tick failed failureClass={}", ex.getClass().getSimpleName());
        }
    }
}
