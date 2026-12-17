package dev.johaan.recordwatch.edgar;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestClientEdgarGatewayTest {
    private static final String CIK = "0000320193";
    private static final String COMPANIES_PATH = "/www/files/company_tickers.json";
    private static final String SUBMISSIONS_PATH = "/data/submissions/CIK" + CIK + ".json";
    private static final String USER_AGENT = "RecordWatch test@example.com";
    private static final Duration INTERVAL = Duration.ofMillis(125);

    private static final String COMPANIES = """
            {"0":{"cik_str":320193,"ticker":"AAPL","title":"Apple Inc.","extra":true},
             "1":{"cik_str":1652044,"ticker":"GOOGL","title":"Alphabet Inc."},
             "2":{"cik_str":1652044,"ticker":"GOOG","title":"Alphabet Inc."}}
            """;
    private static final String SUBMISSIONS = """
            {"cik":"0000320193","name":"Apple Inc.","unknown":{"a":[1]},
             "filings":{"files":[],"recent":{
               "accessionNumber":["0000320193-26-000002","0000320193-26-000001"],
               "form":["10-K","8-K"],
               "filingDate":["2026-10-30","2026-01-02"],
               "primaryDocument":["aapl-10k.htm",""],
               "size":[1,2]}}}
            """;

    @RegisterExtension
    static final WireMockExtension SEC = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private final List<RestClientEdgarGateway> gateways = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();
    private final List<Duration> sleeps = new ArrayList<>();

    @AfterEach
    void closeGateways() throws Exception {
        for (RestClientEdgarGateway gateway : gateways) {
            gateway.destroy();
        }
    }

    @Test
    void returnsEveryTickerAndPadsCik() {
        stubCompanies(okJson(COMPANIES));

        assertThat(gateway().fetchCompanies()).containsExactly(
                new EdgarCompany("0000320193", "AAPL", "Apple Inc."),
                new EdgarCompany("0001652044", "GOOGL", "Alphabet Inc."),
                new EdgarCompany("0001652044", "GOOG", "Alphabet Inc."));
        SEC.verify(getRequestedFor(urlEqualTo(COMPANIES_PATH)).withHeader("User-Agent", equalTo(USER_AGENT)));
    }

    @Test
    void returnsRecentFilings() {
        stubSubmissions(okJson(SUBMISSIONS));

        assertThat(gateway().fetchRecentFilings(CIK)).containsExactly(
                new EdgarFiling("0000320193-26-000002", "10-K", LocalDate.of(2026, 10, 30), "aapl-10k.htm"),
                new EdgarFiling("0000320193-26-000001", "8-K", LocalDate.of(2026, 1, 2), ""));
        SEC.verify(getRequestedFor(urlEqualTo(SUBMISSIONS_PATH)).withHeader("User-Agent", equalTo(USER_AGENT)));
    }

    @Test
    void rejectsAnOversizedSuccessfulResponse() {
        stubCompanies(okJson(" ".repeat(RestClientEdgarGateway.MAX_RESPONSE_BYTES + 1)));

        assertThatThrownBy(gateway()::fetchCompanies)
                .isInstanceOf(EdgarUnavailableException.class)
                .hasMessageContaining("8 MiB");
    }

    @Test
    void acceptsAnIssuerWithNoRecentFilings() {
        stubSubmissions(okJson("""
                {"filings":{"recent":{"accessionNumber":[],"form":[],"filingDate":[],"primaryDocument":[]}}}
                """));

        assertThat(gateway().fetchRecentFilings(CIK)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "null",
            "{}",
            "[]",
            "<html>Request Rate Threshold Exceeded</html>",
            "{\"0\":{\"cik_str\":1,\"ticker\":\"A\",\"title\":\"A\"}",
            "{\"0\":{\"cik_str\":1,\"ticker\":\"A\",\"title\":\"A\"}} trailing",
            "{\"0\":null}",
            "{\"0\":{\"ticker\":\"A\",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":0,\"ticker\":\"A\",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":10000000000,\"ticker\":\"A\",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":1.5,\"ticker\":\"A\",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":\"1\",\"ticker\":\"A\",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":1,\"ticker\":7,\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":1,\"ticker\":\" \",\"title\":\"A\"}}",
            "{\"0\":{\"cik_str\":1,\"ticker\":\"A\"}}",
            "{\"0\":{\"cik_str\":1,\"ticker\":\"A\",\"title\":\"A\"},\"0\":{\"cik_str\":2,\"ticker\":\"B\",\"title\":\"B\"}}"
    })
    void rejectsMalformedCompanyLists(String body) {
        stubCompanies(okJson(body));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(gateway::fetchCompanies).isInstanceOf(EdgarUnavailableException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "null",
            "{}",
            "[]",
            "{\"filings\":null}",
            "{\"filings\":{}}",
            "{\"filings\":{\"recent\":{\"accessionNumber\":[],\"form\":[],\"filingDate\":[]}}}"
    })
    void rejectsSubmissionsWithoutTheExpectedStructure(String body) {
        assertRejectedSubmissions(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // original fragment | replacement
            "\"cik\":\"0000320193\"|\"cik\":\"0000000001\"",
            "\"cik\":\"0000320193\"|\"cik\":\"apple\"",
            "\"0000320193-26-000002\"|\"not-an-accession\"",
            "\"0000320193-26-000002\"|null",
            "\"0000320193-26-000002\"|\"0000320193-26-000001\"",
            "\"10-K\",|",
            "\"10-K\"|\"\"",
            "\"10-K\"|10",
            "\"10-K\"|\"123456789012345678901234567890123\"",
            "\"2026-10-30\"|\"2026-02-30\"",
            "\"2026-10-30\"|\"\"",
            "\"2026-10-30\"|null",
            "\"aapl-10k.htm\"|null",
            "\"aapl-10k.htm\",|"
    })
    void rejectsAWholeSnapshotWhenOneFieldIsBad(String edit) {
        String[] parts = edit.split("\\|", -1);
        assertThat(SUBMISSIONS).contains(parts[0]);

        assertRejectedSubmissions(SUBMISSIONS.replace(parts[0], parts[1]));
    }

    @Test
    void reportsAMissingIssuerWithoutRetrying() {
        stubSubmissions(aResponse().withStatus(404));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK))
                .isInstanceOf(EdgarCompanyNotFoundException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @Test
    void aMissingCompanyListIsAnOutageNotAMissingIssuer() {
        stubCompanies(aResponse().withStatus(404));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(gateway::fetchCompanies).isInstanceOf(EdgarUnavailableException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "320193", "00003201930", "../../etc/x", "000032019a"})
    void rejectsInvalidCikBeforeSendingAnything(String cik) {
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(cik)).isInstanceOf(IllegalArgumentException.class);
        SEC.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void sendsNothingWithoutAUserAgent() {
        EdgarGateway gateway = gateway(" ", 3, Duration.ofSeconds(2));

        assertThatThrownBy(gateway::fetchCompanies)
                .isInstanceOf(EdgarUnavailableException.class)
                .hasMessageContaining("recordwatch.edgar.user-agent");
        SEC.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 502, 503, 599})
    void retriesThrottlingAndServerErrorsAFixedNumberOfTimes(int status) {
        stubSubmissions(aResponse().withStatus(status));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK))
                .isInstanceOf(EdgarUnavailableException.class)
                .hasMessageContaining("HTTP " + status + " after 3 attempt(s)");
        SEC.verify(3, getRequestedFor(urlEqualTo(SUBMISSIONS_PATH)).withHeader("User-Agent", equalTo(USER_AGENT)));
        // Backoff doubles; both exceed the token interval, so the bucket never has to wait.
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofSeconds(1));
    }

    @Test
    void recoversWhenARetrySucceeds() {
        stubFailureThenSuccess(aResponse().withStatus(503), COMPANIES_PATH, COMPANIES);

        assertThat(gateway().fetchCompanies()).hasSize(3);
        SEC.verify(2, anyRequestedFor(anyUrl()));
    }

    @Test
    void waitsAtLeastAsLongAsRetryAfterAsks() {
        stubFailureThenSuccess(aResponse().withStatus(429).withHeader("Retry-After", "3"),
                SUBMISSIONS_PATH, SUBMISSIONS);

        assertThat(gateway().fetchRecentFilings(CIK)).hasSize(2);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"600", "99999999999999999999"})
    void givesUpRatherThanRetryingEarlierThanAsked(String retryAfter) {
        stubSubmissions(aResponse().withStatus(429).withHeader("Retry-After", retryAfter));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK)).isInstanceOf(EdgarUnavailableException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
        assertThat(sleeps).isEmpty();
    }

    @Test
    void understandsRetryAfterDates() {
        String later = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusHours(1));
        stubSubmissions(aResponse().withStatus(503).withHeader("Retry-After", later));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK)).isInstanceOf(EdgarUnavailableException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 301, 400, 403})
    void doesNotRetryOrFollowOtherStatuses(int status) {
        stubSubmissions(aResponse().withStatus(status).withHeader("Location", SEC.baseUrl() + "/elsewhere"));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK))
                .isInstanceOf(EdgarUnavailableException.class)
                .hasMessageContaining("HTTP " + status);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "MALFORMED_RESPONSE_CHUNK",
            "RANDOM_DATA_THEN_CLOSE"})
    void translatesBrokenConnectionsWithoutHiddenRetries(Fault fault) {
        stubSubmissions(aResponse().withFault(fault));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK)).isInstanceOf(EdgarUnavailableException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @Test
    void readTimeoutIsEnforced() {
        stubSubmissions(okJson(SUBMISSIONS).withFixedDelay(3_000));
        EdgarGateway gateway = gateway(USER_AGENT, 3, Duration.ofMillis(200));

        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK))
                .isInstanceOf(EdgarUnavailableException.class)
                .hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    @Test
    void translatesRefusedConnections() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        EdgarGateway gateway = track(new RestClientEdgarGateway(RestClient.builder(), new EdgarProperties(
                URI.create("http://127.0.0.1:" + closedPort), URI.create("http://127.0.0.1:" + closedPort),
                USER_AGENT, Duration.ofSeconds(1), Duration.ofSeconds(1), 8, 3,
                Duration.ofMillis(500), Duration.ofSeconds(8))));

        assertThatThrownBy(gateway::fetchCompanies).isInstanceOf(EdgarUnavailableException.class);
    }

    @Test
    void bothEndpointsAndRetriesDrawFromOneBucket() {
        stubCompanies(okJson(COMPANIES));
        stubFailureThenSuccess(aResponse().withStatus(503), SUBMISSIONS_PATH, SUBMISSIONS);
        // A 1ms backoff leaves the bucket, not the backoff, to space the retry.
        EdgarGateway gateway = track(new RestClientEdgarGateway(RestClient.builder(),
                properties(USER_AGENT, 3, Duration.ofSeconds(2), Duration.ofMillis(1)),
                clock::get, this::fakeSleep));

        gateway.fetchCompanies();
        gateway.fetchRecentFilings(CIK);
        gateway.fetchCompanies();

        SEC.verify(4, anyRequestedFor(anyUrl()));
        assertThat(sleeps).containsExactly(
                INTERVAL,
                Duration.ofMillis(1), INTERVAL.minusMillis(1),
                INTERVAL);
    }

    @Test
    void throttlesInRealTime() {
        stubCompanies(okJson(COMPANIES));
        stubSubmissions(okJson(SUBMISSIONS));
        EdgarGateway gateway = track(new RestClientEdgarGateway(RestClient.builder(),
                properties(USER_AGENT, 3, Duration.ofSeconds(2), Duration.ofMillis(500))));

        long start = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            gateway.fetchCompanies();
            gateway.fetchRecentFilings(CIK);
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(INTERVAL.multipliedBy(5));
    }

    @Test
    void interruptionStopsRetryingAndKeepsTheFlag() {
        stubSubmissions(aResponse().withStatus(503));
        EdgarGateway gateway = track(new RestClientEdgarGateway(RestClient.builder(),
                properties(USER_AGENT, 3, Duration.ofSeconds(2), Duration.ofMillis(500)),
                clock::get, nanos -> {
                    throw new InterruptedException();
                }));

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK))
                .isInstanceOf(EdgarUnavailableException.class)
                .hasCauseInstanceOf(InterruptedException.class);
        // Thread.interrupted() also clears the flag so it cannot leak into later tests.
        assertThat(Thread.interrupted()).isTrue();
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    private void assertRejectedSubmissions(String body) {
        stubSubmissions(okJson(body));
        EdgarGateway gateway = gateway();

        assertThatThrownBy(() -> gateway.fetchRecentFilings(CIK)).isInstanceOf(EdgarUnavailableException.class);
        SEC.verify(1, anyRequestedFor(anyUrl()));
    }

    private static void stubCompanies(ResponseDefinitionBuilder response) {
        SEC.stubFor(get(urlEqualTo(COMPANIES_PATH)).willReturn(response));
    }

    private static void stubSubmissions(ResponseDefinitionBuilder response) {
        SEC.stubFor(get(urlEqualTo(SUBMISSIONS_PATH)).willReturn(response));
    }

    private static void stubFailureThenSuccess(ResponseDefinitionBuilder failure, String path, String body) {
        SEC.stubFor(get(urlEqualTo(path)).inScenario("retry").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(failure).willSetStateTo("recovered"));
        SEC.stubFor(get(urlEqualTo(path)).inScenario("retry").whenScenarioStateIs("recovered")
                .willReturn(okJson(body)));
    }

    /** A gateway on a fake clock that only advances when the gateway sleeps. */
    private EdgarGateway gateway() {
        return gateway(USER_AGENT, 3, Duration.ofSeconds(2));
    }

    private EdgarGateway gateway(String userAgent, int maxAttempts, Duration readTimeout) {
        return track(new RestClientEdgarGateway(RestClient.builder(),
                properties(userAgent, maxAttempts, readTimeout, Duration.ofMillis(500)),
                clock::get, this::fakeSleep));
    }

    private void fakeSleep(long nanos) {
        sleeps.add(Duration.ofNanos(nanos));
        clock.addAndGet(TimeUnit.NANOSECONDS.toNanos(nanos));
    }

    private static EdgarProperties properties(String userAgent, int maxAttempts, Duration readTimeout,
                                              Duration initialBackoff) {
        return new EdgarProperties(URI.create(SEC.baseUrl() + "/www/"), URI.create(SEC.baseUrl() + "/data"),
                userAgent, Duration.ofSeconds(2), readTimeout, 8, maxAttempts,
                initialBackoff, Duration.ofSeconds(8));
    }

    private RestClientEdgarGateway track(RestClientEdgarGateway gateway) {
        gateways.add(gateway);
        return gateway;
    }
}
