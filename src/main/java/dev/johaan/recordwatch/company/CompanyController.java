package dev.johaan.recordwatch.company;

import dev.johaan.recordwatch.api.ApiInputs;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Comparator;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/companies")
class CompanyController {
    private static final int PAGE_SIZE = 25;

    private final CompanyCatalog catalog;
    private final EdgarGateway gateway;

    CompanyController(CompanyCatalog catalog, EdgarGateway gateway) {
        this.catalog = catalog;
        this.gateway = gateway;
    }

    @GetMapping
    List<CompanyResponse> search(@RequestParam("q") @NotBlank @Size(max = 120) String query) {
        return catalog.search(query).stream().map(CompanyResponse::from).toList();
    }

    @GetMapping("/{cik}")
    CompanyResponse company(@PathVariable @Pattern(regexp = ApiInputs.CIK_PATTERN) String cik) {
        return CompanyResponse.from(catalog.requireCompany(ApiInputs.normalizeCik(cik)));
    }

    @GetMapping("/{cik}/filings")
    FilingPage filings(@PathVariable @Pattern(regexp = ApiInputs.CIK_PATTERN) String cik,
                       @RequestParam(required = false) @Pattern(regexp = ApiInputs.FORM_PATTERN) String form,
                       @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page) {
        String normalizedCik = ApiInputs.normalizeCik(cik);
        String normalizedForm = ApiInputs.normalizeForm(form);
        catalog.requireCompany(normalizedCik);
        List<EdgarFiling> filings = gateway.fetchRecentFilings(normalizedCik).stream()
                .filter(filing -> normalizedForm == null || normalizedForm.equals(filing.form()))
                .sorted(Comparator.comparing(EdgarFiling::filingDate)
                        .thenComparing(EdgarFiling::accessionNumber).reversed())
                .toList();
        List<EdgarFiling> items = filings.stream().skip((long) page * PAGE_SIZE).limit(PAGE_SIZE).toList();
        return new FilingPage(items, page, PAGE_SIZE, filings.size());
    }

    record CompanyResponse(String cik, String name, String ticker, List<String> tickers) {
        static CompanyResponse from(Company company) {
            return new CompanyResponse(company.getCik(), company.getName(), company.getTicker(), company.getTickers());
        }
    }

    record FilingPage(List<EdgarFiling> items, int page, int size, int total) {
    }
}
