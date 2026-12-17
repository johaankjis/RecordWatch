package dev.johaan.recordwatch.alerts;

import java.io.IOException;

public interface WebhookSender {
    int send(String webhookUrl, WebhookEvent event) throws IOException;
}
