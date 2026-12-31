package com.platform.core.domain.alert;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Polls due alert notifications across bounded worker threads after migrations.
 * Delivery stays off the ingestion path and slow tenants do not stall other workers.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AlertNotifyWorker implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(AlertNotifyWorker.class);
    private static final int WORKER_CLAIM_LIMIT = 5;

    private final AlertNotificationService notifications;
    private final boolean enabled;
    private final int workerCount;
    private final long pollIntervalMillis;
    private final List<Thread> threads = new ArrayList<>();

    @Autowired
    public AlertNotifyWorker(
            AlertNotificationService notifications,
            @Value("${platform.alert-notify.worker-enabled:true}") boolean enabled,
            @Value("${platform.alert-notify.workers:4}") int workerCount
    ) {
        this(notifications, enabled, workerCount, Duration.ofSeconds(2));
    }

    AlertNotifyWorker(
            AlertNotificationService notifications,
            boolean enabled,
            int workerCount,
            Duration pollInterval
    ) {
        this.notifications = notifications;
        this.enabled = enabled;
        this.workerCount = Math.max(1, Math.min(16, workerCount));
        this.pollIntervalMillis = Math.max(10L, pollInterval.toMillis());
    }

    @Override
    public synchronized void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        if (!threads.isEmpty()) {
            return;
        }
        for (int i = 1; i <= workerCount; i++) {
            Thread thread = new Thread(this::loop, "alert-notify-" + i);
            thread.setDaemon(true);
            thread.start();
            threads.add(thread);
        }
    }

    @PreDestroy
    public synchronized void stop() {
        for (Thread thread : threads) {
            thread.interrupt();
        }
        threads.clear();
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                notifications.drainDue(WORKER_CLAIM_LIMIT);
            } catch (RuntimeException ex) {
                LOG.warn("Alert notification poll failed code=NOTIFY_POLL_FAILED");
            }
            try {
                Thread.sleep(pollIntervalMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
