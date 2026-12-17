package dev.johaan.recordwatch.alerts;

import dev.johaan.recordwatch.api.ApiException;
import dev.johaan.recordwatch.api.ApiInputs;
import dev.johaan.recordwatch.edgar.EdgarCompanyNotFoundException;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class WatchService {
    private final AlertStore store;
    private final EdgarGateway edgar;

    WatchService(AlertStore store, EdgarGateway edgar) {
        this.store = store;
        this.edgar = edgar;
    }

    UUID create(String cik, String form, String webhookUrl) {
        URI destination;
        try {
            destination = WebhookDestination.parse(webhookUrl);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }

        String paddedCik = "0".repeat(10 - cik.length()) + cik;
        if (!store.companyExists(paddedCik)) {
            throw companyNotFound(paddedCik);
        }

        List<String> baseline;
        try {
            baseline = edgar.fetchRecentFilings(paddedCik).stream()
                    .map(EdgarFiling::accessionNumber)
                    .distinct()
                    .toList();
        } catch (EdgarCompanyNotFoundException ex) {
            throw companyNotFound(paddedCik);
        } catch (EdgarUnavailableException ex) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SEC EDGAR filings are unavailable");
        }

        UUID id = UUID.randomUUID();
        if (!store.insertWatch(id, paddedCik, ApiInputs.normalizeForm(form), destination.toASCIIString(), baseline)) {
            throw companyNotFound(paddedCik);
        }
        return id;
    }

    List<AlertView> alerts(UUID id) {
        return store.findAlerts(id).orElseThrow(() -> watchNotFound(id));
    }

    void delete(UUID id) {
        if (!store.deleteWatch(id)) {
            throw watchNotFound(id);
        }
    }

    private ApiException companyNotFound(String cik) {
        return new ApiException(HttpStatus.NOT_FOUND, "Company not found for CIK " + cik);
    }

    private ApiException watchNotFound(UUID id) {
        return new ApiException(HttpStatus.NOT_FOUND, "Watch not found: " + id);
    }
}
