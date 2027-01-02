package com.platform.core.domain.incident;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Runs correlation every few seconds. If it stops, held notifications still go out when they are due. */
@Component
public class CorrelationWorker implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(CorrelationWorker.class);

    private final CorrelationService correlation;
    private final boolean enabled;
    private ScheduledExecutorService timer;

    public CorrelationWorker(CorrelationService correlation,
                             @Value("${platform.correlation.enabled:true}") boolean enabled) {
        this.correlation = correlation;
        this.enabled = enabled;
    }

    @Override
    public synchronized void run(ApplicationArguments args) {
        if (!enabled || timer != null) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "correlation");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
    }

    private void tick() {
        try {
            for (UUID tenant : correlation.tenantsWithWork()) {
                try {
                    correlation.correlate(tenant);
                } catch (RuntimeException ex) {
                    LOG.warn("Correlation failed tenant={} code=CORRELATION_FAILED", tenant, ex);
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("Correlation poll failed code=CORRELATION_POLL_FAILED", ex);
        }
    }

    @PreDestroy
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
