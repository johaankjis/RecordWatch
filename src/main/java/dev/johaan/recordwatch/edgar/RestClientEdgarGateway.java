package dev.johaan.recordwatch.edgar;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * EDGAR gateway over {@link RestClient}. Every attempt, on either endpoint, takes a token from one
 * bucket. Only 429 and 5xx responses are retried; transport failures are reported immediately.
 */
@Component
class RestClientEdgarGateway implements EdgarGateway, DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(RestClientEdgarGateway.class);
    private static final Pattern CIK = Pattern.compile("[0-9]{10}");
    static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    private final EdgarProperties properties;
    private final HttpComponentsClientHttpRequestFactory requestFactory;
    private final RestClient restClient;
    private final TokenBucket tokenBucket;
    private final TokenBucket.Sleeper sleeper;
    private final EdgarPayloadParser parser = new EdgarPayloadParser();

    @Autowired
    RestClientEdgarGateway(RestClient.Builder builder, EdgarProperties properties) {
        this(builder, properties, System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    RestClientEdgarGateway(RestClient.Builder builder, EdgarProperties properties,
                           LongSupplier nanoClock, TokenBucket.Sleeper sleeper) {
        this.properties = properties;
        this.sleeper = sleeper;
        this.tokenBucket = new TokenBucket(properties.requestsPerSecond(), nanoClock, sleeper);
        this.requestFactory = new HttpComponentsClientHttpRequestFactory(httpClient(properties));
        this.restClient = builder
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
        if (properties.userAgent().isEmpty()) {
            log.warn("recordwatch.edgar.user-agent is not set; SEC EDGAR requests will fail until it is");
        }
    }

    private static CloseableHttpClient httpClient(EdgarProperties properties) {
        Timeout connectTimeout = Timeout.ofMilliseconds(properties.connectTimeout().toMillis());
        Timeout readTimeout = Timeout.ofMilliseconds(properties.readTimeout().toMillis());
        return HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(connectTimeout)
                                .setSocketTimeout(readTimeout)
                                .setValidateAfterInactivity(TimeValue.ofSeconds(1))
                                .build())
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(connectTimeout)
                        .setResponseTimeout(readTimeout)
                        .build())
                // Built-in retries and redirects would send requests the token bucket never sees.
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .build();
    }

    @Override
    public List<EdgarCompany> fetchCompanies() {
        Response response = get(endpoint(properties.companiesBaseUrl(), "/files/company_tickers.json"));
        if (response.status() != 200) {
            throw unexpectedStatus(response.status());
        }
        return parser.parseCompanies(response.body());
    }

    @Override
    public List<EdgarFiling> fetchRecentFilings(String cik) {
        if (cik == null || !CIK.matcher(cik).matches()) {
            throw new IllegalArgumentException("CIK must be exactly ten digits");
        }
        Response response = get(endpoint(properties.submissionsBaseUrl(), "/submissions/CIK" + cik + ".json"));
        if (response.status() == 404) {
            throw new EdgarCompanyNotFoundException(cik);
        }
        if (response.status() != 200) {
            throw unexpectedStatus(response.status());
        }
        return parser.parseRecentFilings(cik, response.body());
    }

    @Override
    public void destroy() throws Exception {
        requestFactory.destroy();
    }

    private static URI endpoint(URI baseUrl, String path) {
        String base = baseUrl.toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + path);
    }

    /** Returns the first response that is not retryable. */
    private Response get(URI uri) {
        if (properties.userAgent().isEmpty()) {
            throw new EdgarUnavailableException("recordwatch.edgar.user-agent is not configured");
        }
        Duration backoff = properties.initialBackoff();
        try {
            for (int attempt = 1; ; attempt++) {
                tokenBucket.acquire();
                Response response = exchange(uri);
                int status = response.status();
                if (status != 429 && (status < 500 || status > 599)) {
                    return response;
                }
                Duration delay = response.retryAfter().compareTo(backoff) > 0 ? response.retryAfter() : backoff;
                // Retrying sooner than SEC asked only prolongs a block, so give up instead.
                if (attempt >= properties.maxAttempts() || delay.compareTo(properties.maxBackoff()) > 0) {
                    throw new EdgarUnavailableException(
                            "SEC EDGAR returned HTTP " + status + " after " + attempt + " attempt(s)");
                }
                log.debug("SEC EDGAR returned HTTP {}; retrying in {}", status, delay);
                sleeper.sleep(delay.toNanos());
                backoff = backoff.multipliedBy(2);
                if (backoff.compareTo(properties.maxBackoff()) > 0) {
                    backoff = properties.maxBackoff();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EdgarUnavailableException("Interrupted while waiting to call SEC EDGAR", e);
        }
    }

    private Response exchange(URI uri) {
        try {
            return restClient.get()
                    .uri(uri)
                    .header(HttpHeaders.USER_AGENT, properties.userAgent())
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        byte[] body = status == 200
                                ? response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1) : new byte[0];
                        if (body.length > MAX_RESPONSE_BYTES) {
                            throw new EdgarUnavailableException("SEC EDGAR response exceeds the 8 MiB limit");
                        }
                        return new Response(status, body,
                                retryAfter(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)));
                    });
        } catch (RestClientException e) {
            throw new EdgarUnavailableException("Could not read a response from SEC EDGAR", e);
        }
    }

    /** Parses either Retry-After form; absent or unintelligible values count as zero. */
    private static Duration retryAfter(String header) {
        if (header == null) {
            return Duration.ZERO;
        }
        String value = header.strip();
        if (value.matches("[0-9]+")) {
            return Duration.ofSeconds(value.length() > 9 ? 1_000_000_000L : Long.parseLong(value));
        }
        try {
            Instant retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration wait = Duration.between(Instant.now(), retryAt);
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (DateTimeParseException e) {
            return Duration.ZERO;
        }
    }

    private static EdgarUnavailableException unexpectedStatus(int status) {
        String hint = status == 403 ? " (check the configured User-Agent and request rate)" : "";
        return new EdgarUnavailableException("SEC EDGAR returned HTTP " + status + hint);
    }

    private record Response(int status, byte[] body, Duration retryAfter) {
    }
}
