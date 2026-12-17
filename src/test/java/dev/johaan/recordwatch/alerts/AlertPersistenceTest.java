package dev.johaan.recordwatch.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.johaan.recordwatch.api.ApiException;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@EnabledIfEnvironmentVariable(named = "RECORDWATCH_ALERTS_TEST_DATABASE_URL", matches = ".+")
@SpringJUnitConfig(AlertPersistenceTest.TestApplication.class)
@TestPropertySource(properties = {
        "recordwatch.alerts.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none"
})
class AlertPersistenceTest {
    private static final String SCHEMA = "alerts_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final String CIK = "0000320193";
    private static final String WEBHOOK = "https://webhook.example/alerts";
    private static final EdgarFiling HISTORICAL = filing("000001", "10-K");
    private static final EdgarFiling ANNUAL = filing("000002", "10-K");
    private static final EdgarFiling CURRENT = filing("000003", "8-K");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AlertStore store;
    @Autowired private WatchService watches;
    @Autowired private AlertPoller poller;
    @Autowired private AlertDeliveryWorker delivery;
    @Autowired private ApplicationContext context;
    @MockitoBean private EdgarGateway edgar;
    @MockitoBean private WebhookSender sender;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RECORDWATCH_ALERTS_TEST_DATABASE_URL");
        String separator = url.contains("?") ? "&" : "?";
        properties.add("spring.datasource.url", () -> url + separator + "currentSchema=" + SCHEMA + ",public");
        properties.add("spring.datasource.username", () -> envOr("RECORDWATCH_ALERTS_TEST_DATABASE_USER", "recordwatch"));
        properties.add("spring.datasource.password", () -> envOr("RECORDWATCH_ALERTS_TEST_DATABASE_PASSWORD", ""));
        properties.add("spring.flyway.schemas", () -> SCHEMA);
    }

    @BeforeEach
    void seedCatalog() {
        jdbc.update("DELETE FROM " + SCHEMA + ".watch");
        jdbc.update("DELETE FROM " + SCHEMA + ".filing");
        jdbc.update("DELETE FROM " + SCHEMA + ".company");
        jdbc.update("INSERT INTO " + SCHEMA + ".company (cik, name, ticker, tickers) VALUES (?, ?, ?, ?)",
                CIK, "Test Company", "TEST", "TEST");
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(HISTORICAL));
    }

    @AfterAll
    static void dropTestSchema(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @Test
    void recordsPerWatchBaselinesAndAlertsEvenForFilingsAlreadyInTheCatalog() {
        UUID annualWatch = watches.create("320193", "10-K", WEBHOOK);
        assertThat(watches.alerts(annualWatch)).isEmpty();
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(HISTORICAL, ANNUAL));
        UUID laterWatch = watches.create(CIK, null, WEBHOOK);

        jdbc.update("""
                INSERT INTO filing (accession_number, cik, form, filing_date, primary_document)
                VALUES (?, ?, ?, ?, ?)
                """, ANNUAL.accessionNumber(), CIK, ANNUAL.form(), ANNUAL.filingDate(), ANNUAL.primaryDocument());
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(HISTORICAL, ANNUAL, CURRENT, CURRENT));
        poller.poll();
        poller.poll();

        assertThat(watches.alerts(annualWatch)).extracting(AlertView::accessionNumber)
                .containsExactly(ANNUAL.accessionNumber());
        assertThat(watches.alerts(laterWatch)).extracting(AlertView::accessionNumber)
                .containsExactly(CURRENT.accessionNumber());
        assertThat(watches.alerts(annualWatch).get(0).status()).isEqualTo("PENDING");
        assertThat(context.getBeansOfType(AlertScheduler.class)).isEmpty();

        watches.delete(annualWatch);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alert WHERE watch_id = ?", Integer.class, annualWatch))
                .isZero();
        assertThatThrownBy(() -> watches.alerts(annualWatch)).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void ignoresDeletedWatchAndNeverAppliesInFlightSnapshotToNewWatch() throws Exception {
        UUID deleted = watches.create(CIK, null, WEBHOOK);
        var polling = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(edgar.fetchRecentFilings(CIK)).thenAnswer(call -> {
            polling.countDown();
            await(resume);
            return List.of(HISTORICAL, ANNUAL, CURRENT);
        }).thenReturn(List.of(HISTORICAL, ANNUAL));

        var firstPoll = CompletableFuture.runAsync(poller::poll);
        UUID added;
        try {
            await(polling);
            watches.delete(deleted);
            added = watches.create(CIK, null, WEBHOOK);
        } finally {
            resume.countDown();
        }
        firstPoll.get(5, TimeUnit.SECONDS);

        assertThat(watches.alerts(added)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alert", Integer.class)).isZero();
    }

    @Test
    void concurrentPollersProduceOneAlertPerWatchAndAccession() throws Exception {
        UUID watch = watches.create(CIK, null, WEBHOOK);
        var ready = new CountDownLatch(2);
        when(edgar.fetchRecentFilings(CIK)).thenAnswer(call -> {
            ready.countDown();
            await(ready);
            return List.of(ANNUAL, CURRENT, ANNUAL);
        });

        CompletableFuture.allOf(CompletableFuture.runAsync(poller::poll), CompletableFuture.runAsync(poller::poll))
                .get(10, TimeUnit.SECONDS);

        assertThat(watches.alerts(watch)).extracting(AlertView::accessionNumber)
                .containsExactlyInAnyOrder(ANNUAL.accessionNumber(), CURRENT.accessionNumber());
    }

    @Test
    void rollsBackFilingAndAlertInsertsIfRecordingSnapshotFails() {
        UUID watch = watches.create(CIK, null, WEBHOOK);
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(ANNUAL, filing("000003", "X".repeat(33))));

        assertThatThrownBy(poller::poll).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(watches.alerts(watch)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM filing", Integer.class)).isZero();
    }

    @Test
    void backsOffRecordsFailuresAndSucceedsUsingStableEventId() throws Exception {
        UUID watch = pendingWatch();
        UUID alert = onlyAlert(watch).id();
        var event = new WebhookEvent(alert, watch, CIK, ANNUAL.accessionNumber(), ANNUAL.form(),
                ANNUAL.filingDate(), ANNUAL.primaryDocument());
        when(sender.send(WEBHOOK, event)).thenReturn(503).thenReturn(204);
        delivery.deliverDue();

        AlertView failed = onlyAlert(watch);
        assertThat(failed.status()).isEqualTo("PENDING");
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.lastError()).isEqualTo("Webhook returned HTTP 503");
        assertThat(failed.nextAttemptAt()).isAfter(failed.createdAt());
        assertThat(failed.deliveredAt()).isNull();
        delivery.deliverDue();
        verify(sender, times(1)).send(WEBHOOK, event);

        expire(alert);
        delivery.deliverDue();

        AlertView delivered = onlyAlert(watch);
        assertThat(delivered.status()).isEqualTo("DELIVERED");
        assertThat(delivered.attempts()).isEqualTo(2);
        assertThat(delivered.deliveredAt()).isNotNull();
        assertThat(delivered.lastError()).isNull();
        assertThat(delivered.nextAttemptAt()).isNull();
        verify(sender, times(2)).send(WEBHOOK, event);
    }

    @Test
    void permanentlyFailsAfterThreeUnsuccessfulAttempts() throws Exception {
        UUID watch = pendingWatch();
        UUID alert = onlyAlert(watch).id();
        when(sender.send(eq(WEBHOOK), any())).thenThrow(new IOException("Secret destination details"));
        for (int attempt = 0; attempt < 3; attempt++) {
            expire(alert);
            delivery.deliverDue();
        }
        delivery.deliverDue();

        AlertView failed = onlyAlert(watch);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.attempts()).isEqualTo(3);
        assertThat(failed.lastError()).isEqualTo("Webhook request failed (IOException)");
        assertThat(failed.nextAttemptAt()).isNull();
        assertThat(failed.deliveredAt()).isNull();
        verify(sender, times(3)).send(eq(WEBHOOK), any());
    }

    @Test
    void leasesClaimedAlertsAndDiscardsLateResultsFromAnOlderAttempt() throws Exception {
        UUID watch = pendingWatch();
        UUID alert = onlyAlert(watch).id();
        var sending = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var sends = new AtomicInteger();
        when(sender.send(eq(WEBHOOK), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (sends.incrementAndGet() == 1) {
                sending.countDown();
                await(resume);
                return 204;
            }
            return 500;
        });

        var firstDelivery = CompletableFuture.runAsync(delivery::deliverDue);
        try {
            await(sending);
            assertThat(onlyAlert(watch).status()).isEqualTo("DELIVERING");

            delivery.deliverDue();
            assertThat(sends.get()).isEqualTo(1);

            expire(alert);
            delivery.deliverDue();
            assertThat(sends.get()).isEqualTo(2);
        } finally {
            resume.countDown();
        }
        firstDelivery.get(5, TimeUnit.SECONDS);

        AlertView newer = onlyAlert(watch);
        assertThat(newer.status()).isEqualTo("PENDING");
        assertThat(newer.attempts()).isEqualTo(2);
        assertThat(newer.lastError()).isEqualTo("Webhook returned HTTP 500");
    }

    @Test
    void recoversFinalAttemptAbandonedByWorkerWithoutSendingAgain() {
        UUID watch = pendingWatch();
        UUID alert = onlyAlert(watch).id();
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(store.claimDelivery(3, 60).orElseThrow().attempt()).isEqualTo(attempt);
            expire(alert);
        }

        delivery.deliverDue();

        AlertView failed = onlyAlert(watch);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.attempts()).isEqualTo(3);
        assertThat(failed.lastError()).contains("Delivery lease expired");
        assertThat(failed.nextAttemptAt()).isNull();
        verifyNoInteractions(sender);
    }

    private UUID pendingWatch() {
        UUID watch = watches.create(CIK, null, WEBHOOK);
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(ANNUAL));
        poller.poll();
        return watch;
    }

    private AlertView onlyAlert(UUID watch) {
        var alerts = watches.alerts(watch);
        assertThat(alerts).hasSize(1);
        return alerts.get(0);
    }

    private void expire(UUID alert) {
        jdbc.update("UPDATE alert SET next_attempt_at = statement_timestamp() - interval '1 second' WHERE id = ?", alert);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static EdgarFiling filing(String sequence, String form) {
        return new EdgarFiling("0000320193-26-" + sequence, form, LocalDate.of(2026, 3, 1), "filing.htm");
    }

    private static String envOr(String key, String defaultValue) {
        return System.getenv().getOrDefault(key, defaultValue);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableScheduling
    @Import({AlertStore.class, WatchService.class, AlertPoller.class, AlertDeliveryWorker.class, AlertScheduler.class,
            ApacheWebhookSender.class})
    static class TestApplication {
    }
}
