package dev.johaan.recordwatch.alerts;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "recordwatch.alerts", name = "enabled", matchIfMissing = true)
class AlertScheduler {
    private final AlertPoller poller;
    private final AlertDeliveryWorker delivery;

    AlertScheduler(AlertPoller poller, AlertDeliveryWorker delivery) {
        this.poller = poller;
        this.delivery = delivery;
    }

    @Scheduled(fixedDelayString = "${recordwatch.alerts.poll-delay:PT5M}",
            initialDelayString = "${recordwatch.alerts.poll-delay:PT5M}")
    void poll() {
        poller.poll();
    }

    @Scheduled(fixedDelayString = "${recordwatch.alerts.delivery-delay:PT5S}",
            initialDelayString = "${recordwatch.alerts.delivery-delay:PT5S}")
    void deliver() {
        delivery.deliverDue();
    }
}
