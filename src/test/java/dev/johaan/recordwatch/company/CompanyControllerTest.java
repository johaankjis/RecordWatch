package dev.johaan.recordwatch.company;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.johaan.recordwatch.api.ApiException;
import dev.johaan.recordwatch.edgar.EdgarCompanyNotFoundException;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CompanyController.class)
class CompanyControllerTest {
    private static final String CIK = "0000320193";
    private static final Company APPLE = new Company(CIK, "Apple Inc.", List.of("AAPL"));

    @Autowired
    MockMvc mvc;
    @MockitoBean
    CompanyCatalog catalog;
    @MockitoBean
    EdgarGateway gateway;

    @Test
    void searchReturnsStructuredCompanyResults() throws Exception {
        when(catalog.search("apple")).thenReturn(List.of(APPLE));

        mvc.perform(get("/api/v1/companies").param("q", "apple"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].cik").value(CIK))
                .andExpect(jsonPath("$[0].tickers[0]").value("AAPL"));
    }

    @Test
    void resolvesShortCik() throws Exception {
        when(catalog.requireCompany(CIK)).thenReturn(APPLE);

        mvc.perform(get("/api/v1/companies/320193"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticker").value("AAPL"));
    }

    @Test
    void filtersAndOrdersRecentFilings() throws Exception {
        when(catalog.requireCompany(CIK)).thenReturn(APPLE);
        when(gateway.fetchRecentFilings(CIK)).thenReturn(List.of(
                filing("0000320193-25-000001", "10-K", "2025-10-30"),
                filing("0000320193-26-000003", "8-K", "2026-11-01"),
                filing("0000320193-26-000002", "10-K", "2026-10-30")));

        mvc.perform(get("/api/v1/companies/320193/filings").param("form", "10-k"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].accessionNumber").value("0000320193-26-000002"))
                .andExpect(jsonPath("$.items[1].accessionNumber").value("0000320193-25-000001"))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.page").value(0));
    }

    @Test
    void rejectsInvalidParametersBeforeCallingServices() throws Exception {
        mvc.perform(get("/api/v1/companies").param("q", " "))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(get("/api/v1/companies/not-a-cik"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/companies/320193/filings").param("page", "-1"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(catalog, gateway);
    }

    @Test
    void returnsProblemForUnknownCompany() throws Exception {
        when(catalog.requireCompany(CIK)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "Unknown company"));

        mvc.perform(get("/api/v1/companies/320193"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Unknown company"));
    }

    @Test
    void mapsMissingEdgarIssuerToNotFound() throws Exception {
        when(catalog.requireCompany(CIK)).thenReturn(APPLE);
        when(gateway.fetchRecentFilings(CIK)).thenThrow(new EdgarCompanyNotFoundException(CIK));

        mvc.perform(get("/api/v1/companies/320193/filings"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("SEC EDGAR has no submissions for CIK " + CIK));
    }

    @Test
    void mapsUpstreamOutageToServiceUnavailable() throws Exception {
        when(catalog.requireCompany(CIK)).thenReturn(APPLE);
        when(gateway.fetchRecentFilings(CIK)).thenThrow(new EdgarUnavailableException("internal diagnostics"));

        mvc.perform(get("/api/v1/companies/320193/filings"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("SEC EDGAR is temporarily unavailable."));
    }

    private EdgarFiling filing(String accession, String form, String date) {
        return new EdgarFiling(accession, form, LocalDate.parse(date), "report.htm");
    }
}
