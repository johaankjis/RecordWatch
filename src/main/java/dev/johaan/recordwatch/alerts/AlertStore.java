package dev.johaan.recordwatch.alerts;

import dev.johaan.recordwatch.edgar.EdgarFiling;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class AlertStore {
    private final NamedParameterJdbcTemplate jdbc;

    AlertStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean companyExists(String cik) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM company WHERE cik = :cik)",
                Map.of("cik", cik), Boolean.class));
    }

    boolean insertWatch(UUID id, String cik, String form, String webhookUrl, List<String> baseline) {
        return jdbc.update("""
                INSERT INTO watch (id, cik, form, webhook_url, created_at, baseline_accessions)
                SELECT :id, cik, :form, :url, statement_timestamp(), :baseline
                FROM company WHERE cik = :cik FOR KEY SHARE
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("cik", cik)
                .addValue("form", form, Types.VARCHAR)
                .addValue("url", webhookUrl)
                .addValue("baseline", new SqlArrayValue("text", baseline.toArray()))) == 1;
    }

    boolean deleteWatch(UUID id) {
        return jdbc.update("DELETE FROM watch WHERE id = :id", Map.of("id", id)) == 1;
    }

    Optional<List<AlertView>> findAlerts(UUID id) {
        return jdbc.query("""
                SELECT a.id, a.watch_id, w.cik, a.accession_number, f.form, f.filing_date,
                       f.primary_document, a.created_at, a.status, a.attempts, a.next_attempt_at,
                       a.delivered_at, a.last_error
                FROM watch w
                LEFT JOIN alert a ON a.watch_id = w.id
                LEFT JOIN filing f ON f.accession_number = a.accession_number
                WHERE w.id = :id
                ORDER BY a.created_at DESC, a.id DESC
                """, Map.of("id", id), rs -> {
            if (!rs.next()) {
                return Optional.empty();
            }
            if (rs.getObject("id") == null) {
                return Optional.of(List.of());
            }
            List<AlertView> alerts = new ArrayList<>();
            do {
                alerts.add(new AlertView(
                        rs.getObject("id", UUID.class), rs.getObject("watch_id", UUID.class),
                        rs.getString("cik"), rs.getString("accession_number"), rs.getString("form"),
                        rs.getObject("filing_date", LocalDate.class), rs.getString("primary_document"),
                        instant(rs, "created_at"), rs.getString("status"), rs.getInt("attempts"),
                        instant(rs, "next_attempt_at"), instant(rs, "delivered_at"), rs.getString("last_error")));
            } while (rs.next());
            return Optional.of(alerts);
        });
    }

    List<PollTarget> pollTargets() {
        return jdbc.query("SELECT id, cik FROM watch", Map.of(),
                (rs, rowNum) -> new PollTarget(rs.getObject("id", UUID.class), rs.getString("cik")));
    }

    @Transactional
    void recordSnapshot(String cik, List<UUID> watchIds, List<EdgarFiling> filings) {
        // Lock surviving watches against deletion until their new alerts have been recorded.
        List<WatchedFilings> watches = jdbc.query("""
                SELECT id, form, baseline_accessions FROM watch
                WHERE cik = :cik AND id IN (:ids)
                ORDER BY id FOR KEY SHARE
                """, Map.of("cik", cik, "ids", watchIds), (rs, rowNum) -> {
            var baseline = rs.getArray("baseline_accessions");
            try {
                return new WatchedFilings(rs.getObject("id", UUID.class), rs.getString("form"),
                        new HashSet<>(Arrays.asList((String[]) baseline.getArray())));
            } finally {
                baseline.free();
            }
        });

        if (watches.isEmpty()) {
            return;
        }
        // A stable insert order also applies when workers receive snapshots in different orders.
        Map<String, EdgarFiling> byAccession = new TreeMap<>();
        filings.forEach(filing -> byAccession.putIfAbsent(filing.accessionNumber(), filing));
        for (EdgarFiling filing : byAccession.values()) {
            jdbc.update("""
                    INSERT INTO filing (accession_number, cik, form, filing_date, primary_document)
                    VALUES (:accession, :cik, :form, :filingDate, :document)
                    ON CONFLICT (accession_number) DO NOTHING
                    """, Map.of("accession", filing.accessionNumber(), "cik", cik, "form", filing.form(),
                    "filingDate", filing.filingDate(), "document", filing.primaryDocument()));

            for (WatchedFilings watch : watches) {
                if (watch.includes(filing)) {
                    jdbc.update("""
                            INSERT INTO alert (id, watch_id, accession_number, created_at, status, next_attempt_at)
                            VALUES (:id, :watchId, :accession, statement_timestamp(), 'PENDING', statement_timestamp())
                            ON CONFLICT (watch_id, accession_number) DO NOTHING
                            """, Map.of("id", UUID.randomUUID(), "watchId", watch.id(),
                            "accession", filing.accessionNumber()));
                }
            }
        }
    }

    void failExpiredFinalAttempts(int maxAttempts) {
        jdbc.update("""
                UPDATE alert
                SET status = 'FAILED', next_attempt_at = NULL,
                    last_error = 'Delivery lease expired before the result was recorded'
                WHERE status = 'DELIVERING' AND attempts >= :maxAttempts
                  AND next_attempt_at <= statement_timestamp()
                """, Map.of("maxAttempts", maxAttempts));
    }

    Optional<Delivery> claimDelivery(int maxAttempts, long leaseSeconds) {
        // next_attempt_at is the lease deadline while DELIVERING. The attempt number also fences late results.
        return jdbc.query("""
                WITH due AS (
                    SELECT id FROM alert
                    WHERE status IN ('PENDING', 'DELIVERING') AND attempts < :maxAttempts
                      AND next_attempt_at <= statement_timestamp()
                    ORDER BY next_attempt_at, id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE alert a
                SET status = 'DELIVERING', attempts = a.attempts + 1,
                    next_attempt_at = statement_timestamp() + :leaseSeconds * interval '1 second',
                    last_error = CASE WHEN a.status = 'DELIVERING'
                                    THEN 'Delivery lease expired before the result was recorded'
                                    ELSE a.last_error END
                FROM due, watch w, filing f
                WHERE a.id = due.id AND w.id = a.watch_id AND f.accession_number = a.accession_number
                RETURNING a.id, a.watch_id, a.attempts, w.webhook_url, w.cik,
                          f.accession_number, f.form, f.filing_date, f.primary_document
                """, Map.of("maxAttempts", maxAttempts, "leaseSeconds", leaseSeconds),
                (rs, rowNum) -> new Delivery(rs.getString("webhook_url"), rs.getInt("attempts"),
                        new WebhookEvent(rs.getObject("id", UUID.class), rs.getObject("watch_id", UUID.class),
                                rs.getString("cik"), rs.getString("accession_number"), rs.getString("form"),
                                rs.getObject("filing_date", LocalDate.class), rs.getString("primary_document"))))
                .stream().findFirst();
    }

    void markDelivered(Delivery delivery) {
        jdbc.update("""
                UPDATE alert SET status = 'DELIVERED', delivered_at = statement_timestamp(),
                    next_attempt_at = NULL, last_error = NULL
                WHERE id = :id AND status = 'DELIVERING' AND attempts = :attempt
                """, Map.of("id", delivery.event().alertId(), "attempt", delivery.attempt()));
    }

    void markFailed(Delivery delivery, String error, boolean finalAttempt, long retrySeconds) {
        jdbc.update("""
                UPDATE alert SET status = CASE WHEN :finalAttempt THEN 'FAILED' ELSE 'PENDING' END,
                    next_attempt_at = CASE WHEN :finalAttempt THEN NULL
                        ELSE statement_timestamp() + :retrySeconds * interval '1 second' END,
                    last_error = :error
                WHERE id = :id AND status = 'DELIVERING' AND attempts = :attempt
                """, Map.of("id", delivery.event().alertId(), "attempt", delivery.attempt(),
                "finalAttempt", finalAttempt, "retrySeconds", retrySeconds, "error", error));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    record PollTarget(UUID id, String cik) {
    }

    record Delivery(String webhookUrl, int attempt, WebhookEvent event) {
    }

    private record WatchedFilings(UUID id, String form, Set<String> baseline) {
        boolean includes(EdgarFiling filing) {
            return (form == null || form.equals(filing.form())) && !baseline.contains(filing.accessionNumber());
        }
    }
}
