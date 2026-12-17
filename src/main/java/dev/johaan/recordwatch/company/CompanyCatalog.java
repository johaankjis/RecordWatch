package dev.johaan.recordwatch.company;

import dev.johaan.recordwatch.api.ApiException;
import dev.johaan.recordwatch.edgar.EdgarCompany;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class CompanyCatalog {
    private static final Logger LOG = LoggerFactory.getLogger(CompanyCatalog.class);

    private final CompanyRepository companies;
    private final CompanyCatalogWriter writer;
    private final EdgarGateway gateway;

    CompanyCatalog(CompanyRepository companies, CompanyCatalogWriter writer, EdgarGateway gateway) {
        this.companies = companies;
        this.writer = writer;
        this.gateway = gateway;
    }

    public List<Company> search(String query) {
        String term = query.strip().toLowerCase(Locale.ROOT);
        String escaped = term.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        ensureLoaded();
        return companies.search(term, "%" + escaped + "%", escaped + "%");
    }

    public Company requireCompany(String cik) {
        ensureLoaded();
        return companies.findById(cik)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Unknown company CIK " + cik));
    }

    public void ensureLoaded() {
        if (!companies.catalogExists()) {
            loadIfEmpty();
        }
    }

    private synchronized void loadIfEmpty() {
        if (!companies.catalogExists()) {
            refresh();
        }
    }

    @Scheduled(initialDelayString = "${recordwatch.catalog.initial-delay:PT15M}",
            fixedDelayString = "${recordwatch.catalog.refresh-delay:PT24H}")
    synchronized void refreshScheduled() {
        try {
            refresh();
        } catch (EdgarUnavailableException e) {
            LOG.warn("Company catalog refresh failed. Existing entries are still available.");
        }
    }

    private void refresh() {
        Map<String, List<EdgarCompany>> issuers = gateway.fetchCompanies().stream()
                .collect(Collectors.groupingBy(EdgarCompany::cik, TreeMap::new, Collectors.toList()));
        if (issuers.isEmpty()) {
            throw new EdgarUnavailableException("SEC EDGAR returned an empty company catalog");
        }
        List<Company> snapshot = issuers.entrySet().stream().map(entry -> {
            List<EdgarCompany> listings = entry.getValue();
            List<String> tickers = listings.stream().map(EdgarCompany::ticker)
                    .map(ticker -> ticker.toUpperCase(Locale.ROOT)).distinct().toList();
            return new Company(entry.getKey(), listings.get(0).name(), tickers);
        }).toList();
        writer.upsert(snapshot);
    }
}
