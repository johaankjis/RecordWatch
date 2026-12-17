package dev.johaan.recordwatch.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import dev.johaan.recordwatch.alerts.AlertDeliveryWorker;
import dev.johaan.recordwatch.alerts.AlertPoller;
import dev.johaan.recordwatch.alerts.WebhookEvent;
import dev.johaan.recordwatch.alerts.WebhookSender;
import dev.johaan.recordwatch.edgar.EdgarFiling;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(RecordWatchHttpScenario.SecFixture.class)
abstract class RecordWatchHttpScenario {
    protected static final String CIK = "0000320193";
    protected static final EdgarFiling PREVIOUS = new EdgarFiling(
            "0000320193-25-000001", "10-K", LocalDate.of(2025, 10, 30), "prior.htm");

    @Autowired
    protected MockMvc mvc;

    @Autowired
    private WireMockServer sec;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AlertPoller poller;

    @Autowired
    private AlertDeliveryWorker delivery;

    @MockitoBean
    private WebhookSender sender;

    @BeforeEach
    void resetWatchData() {
        jdbc.update("DELETE FROM watch");
        jdbc.update("DELETE FROM filing");
    }

    @Test
    void searchesPostgresCatalogAndReturnsFilings() throws Exception {
        stubCatalog();
        stubFilings(PREVIOUS);

        mvc.perform(get("/api/v1/companies").param("q", "aple"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].cik").value(CIK));

        mvc.perform(get("/api/v1/companies").param("q", "AAPLX"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].tickers[1]").value("AAPLX"));

        mvc.perform(get("/api/v1/companies").param("q", "!%_"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(get("/api/v1/companies/320193/filings").param("form", "10-K"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].accessionNumber").value(PREVIOUS.accessionNumber()));

        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void createsWatchPollsNewFilingAndDeliversWebhook() throws Exception {
        stubCatalog();
        stubFilings(PREVIOUS);
        mvc.perform(get("/api/v1/companies").param("q", "apple"))
                .andExpect(status().isOk());

        String created = mvc.perform(post("/api/v1/watches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cik":"320193","form":"10-K","webhookUrl":"https://webhook.example/events"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String watchId = json.readTree(created).get("id").asText();

        mvc.perform(get("/api/v1/watches/{id}/alerts", watchId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        EdgarFiling current = new EdgarFiling("0000320193-26-000010", "10-K",
                LocalDate.of(2026, 11, 5), "current.htm");
        stubFilings(PREVIOUS, current);
        when(sender.send(anyString(), any(WebhookEvent.class))).thenReturn(204);

        poller.poll();
        mvc.perform(get("/api/v1/watches/{id}/alerts", watchId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].accessionNumber").value(current.accessionNumber()))
                .andExpect(jsonPath("$[0].status").value("PENDING"));

        delivery.deliverDue();
        mvc.perform(get("/api/v1/watches/{id}/alerts", watchId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("DELIVERED"))
                .andExpect(jsonPath("$[0].attempts").value(1));
        verify(sender).send(eq("https://webhook.example/events"), any(WebhookEvent.class));

        mvc.perform(delete("/api/v1/watches/{id}", watchId))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/watches/{id}/alerts", watchId))
                .andExpect(status().isNotFound());
    }

    protected void stubCatalog() {
        sec.stubFor(WireMock.get("/files/company_tickers.json").willReturn(okJson("""
                {"0":{"cik_str":320193,"ticker":"AAPL","title":"Apple Inc."},
                 "1":{"cik_str":320193,"ticker":"AAPLX","title":"Apple Inc."},
                 "2":{"cik_str":789019,"ticker":"MSFT","title":"Microsoft Corp."}}
                """)));
    }

    protected void stubFilings(EdgarFiling... filings) throws JsonProcessingException {
        List<EdgarFiling> snapshot = List.of(filings);
        String payload = json.writeValueAsString(Map.of("cik", CIK, "filings", Map.of("recent", Map.of(
                "accessionNumber", snapshot.stream().map(EdgarFiling::accessionNumber).toList(),
                "form", snapshot.stream().map(EdgarFiling::form).toList(),
                "filingDate", snapshot.stream().map(filing -> filing.filingDate().toString()).toList(),
                "primaryDocument", snapshot.stream().map(EdgarFiling::primaryDocument).toList()))));
        sec.stubFor(WireMock.get("/submissions/CIK" + CIK + ".json").willReturn(okJson(payload)));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SecFixture {
        @Bean(initMethod = "start", destroyMethod = "stop")
        WireMockServer sec() {
            return new WireMockServer(options().dynamicPort());
        }

        @Bean
        DynamicPropertyRegistrar edgarFixtureProperties(WireMockServer sec) {
            return properties -> {
                properties.add("recordwatch.edgar.companies-base-url", sec::baseUrl);
                properties.add("recordwatch.edgar.submissions-base-url", sec::baseUrl);
                properties.add("recordwatch.edgar.user-agent", () -> "RecordWatch integration test tests@example.org");
            };
        }
    }
}
