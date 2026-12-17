package dev.johaan.recordwatch.alerts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

record AlertView(
        UUID id,
        UUID watchId,
        String cik,
        String accessionNumber,
        String form,
        LocalDate filingDate,
        String primaryDocument,
        Instant createdAt,
        String status,
        int attempts,
        Instant nextAttemptAt,
        Instant deliveredAt,
        String lastError
) {
}
