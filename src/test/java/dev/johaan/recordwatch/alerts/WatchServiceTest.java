package dev.johaan.recordwatch.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.johaan.recordwatch.api.ApiException;
import dev.johaan.recordwatch.edgar.EdgarCompanyNotFoundException;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class WatchServiceTest {
    private static final String CIK = "0000320193";
    private static final String WEBHOOK = "https://webhook.example/receipts";
    private final AlertStore store = mock(AlertStore.class);
    private final EdgarGateway edgar = mock(EdgarGateway.class);
    private final WatchService watches = new WatchService(store, edgar);

    @Test
    void padsCikAndCapturesDistinctAccessionsFromFreshSnapshot() {
        var filing = new EdgarFiling("0000320193-26-000001", "8-K", LocalDate.of(2026, 1, 1), "filing.htm");
        when(store.companyExists(CIK)).thenReturn(true);
        when(edgar.fetchRecentFilings(CIK)).thenReturn(List.of(filing, filing));
        when(store.insertWatch(any(), eq(CIK), eq("10-K"), eq(WEBHOOK),
                eq(List.of(filing.accessionNumber())))).thenReturn(true);

        var id = watches.create("320193", "10-k", WEBHOOK);

        verify(store).insertWatch(id, CIK, "10-K", WEBHOOK, List.of(filing.accessionNumber()));
    }

    @Test
    void missingCatalogCompanyReturns404WithoutFetchingEdgar() {
        assertThatThrownBy(() -> watches.create("320193", null, WEBHOOK))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(edgar);
    }

    @Test
    void mapsMissingEdgarIssuerAndTemporaryFailure() {
        when(store.companyExists(CIK)).thenReturn(true);
        when(edgar.fetchRecentFilings(CIK))
                .thenThrow(new EdgarCompanyNotFoundException(CIK))
                .thenThrow(new EdgarUnavailableException("Unavailable"));

        assertThatThrownBy(() -> watches.create(CIK, null, WEBHOOK))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> watches.create(CIK, null, WEBHOOK))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void rejectsForbiddenUrlBeforeFetchingSnapshot() {
        assertThatThrownBy(() -> watches.create(CIK, null, "https://localhost.example:8443/hook"))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(edgar, store);
    }
}
