package dev.johaan.recordwatch.alerts;

import java.io.IOException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AlertDeliveryWorker {
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_DELIVERIES_PER_RUN = 50;
    private static final long LEASE_SECONDS = 60;
    private static final long RETRY_BASE_SECONDS = 30;

    private final AlertStore store;
    private final WebhookSender sender;

    AlertDeliveryWorker(AlertStore store, WebhookSender sender) {
        this.store = store;
        this.sender = sender;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deliverDue() {
        store.failExpiredFinalAttempts(MAX_ATTEMPTS);
        for (int i = 0; i < MAX_DELIVERIES_PER_RUN; i++) {
            var claimed = store.claimDelivery(MAX_ATTEMPTS, LEASE_SECONDS);
            if (claimed.isEmpty()) {
                return;
            }
            deliver(claimed.get());
        }
    }

    private void deliver(AlertStore.Delivery delivery) {
        int status;
        try {
            status = sender.send(delivery.webhookUrl(), delivery.event());
        } catch (WebhookDestination.Rejected ex) {
            fail(delivery, ex.getMessage());
            return;
        } catch (IOException ex) {
            fail(delivery, "Webhook request failed (" + ex.getClass().getSimpleName() + ")");
            return;
        }

        if (status >= 200 && status < 300) {
            store.markDelivered(delivery);
        } else {
            fail(delivery, "Webhook returned HTTP " + status);
        }
    }

    private void fail(AlertStore.Delivery delivery, String error) {
        long retrySeconds = RETRY_BASE_SECONDS << (delivery.attempt() - 1);
        store.markFailed(delivery, error, delivery.attempt() == MAX_ATTEMPTS, retrySeconds);
    }
}
