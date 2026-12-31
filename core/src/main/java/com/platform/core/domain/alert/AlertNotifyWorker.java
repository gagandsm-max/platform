package com.platform.core.domain.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Polls due alert notifications after migrations. Delivery stays off the ingestion thread.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AlertNotifyWorker implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(AlertNotifyWorker.class);

    private final AlertNotificationService notifications;
    private final boolean enabled;

    public AlertNotifyWorker(
            AlertNotificationService notifications,
            @Value("${platform.alert-notify.worker-enabled:true}") boolean enabled
    ) {
        this.notifications = notifications;
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        Thread thread = new Thread(this::loop, "alert-notify");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                notifications.drainDue();
            } catch (RuntimeException ex) {
                LOG.warn("Alert notification poll failed code=NOTIFY_POLL_FAILED");
            }
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
