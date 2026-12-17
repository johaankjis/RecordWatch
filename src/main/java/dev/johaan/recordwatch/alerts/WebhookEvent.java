package dev.johaan.recordwatch.alerts;

import java.time.LocalDate;
import java.util.UUID;

public record WebhookEvent(
        UUID alertId,
        UUID watchId,
        String cik,
        String accessionNumber,
        String form,
        LocalDate filingDate,
        String primaryDocument
) {
}
