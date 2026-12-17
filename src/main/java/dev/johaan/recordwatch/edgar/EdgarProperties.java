package dev.johaan.recordwatch.edgar;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;

/**
 * SEC EDGAR client settings. SEC requires a User-Agent that names the application and a contact
 * address, so {@code userAgent} deliberately has no default: without one no request is sent.
 */
@ConfigurationProperties("recordwatch.edgar")
public record EdgarProperties(
        @DefaultValue("https://www.sec.gov") URI companiesBaseUrl,
        @DefaultValue("https://data.sec.gov") URI submissionsBaseUrl,
        String userAgent,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("15s") Duration readTimeout,
        @DefaultValue("8") double requestsPerSecond,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("500ms") Duration initialBackoff,
        @DefaultValue("8s") Duration maxBackoff) {

    public EdgarProperties {
        requireHttpUrl(companiesBaseUrl, "companies-base-url");
        requireHttpUrl(submissionsBaseUrl, "submissions-base-url");
        userAgent = userAgent == null ? "" : userAgent.strip();
        if (userAgent.chars().anyMatch(Character::isISOControl)) {
            throw invalid("user-agent", "must not contain control characters");
        }
        requireAtLeastOneMillisecond(connectTimeout, "connect-timeout");
        requireAtLeastOneMillisecond(readTimeout, "read-timeout");
        // With a burst of one, any one-second window holds fewer than ten requests.
        if (!(requestsPerSecond > 0 && requestsPerSecond < 9)) {
            throw invalid("requests-per-second", "must be greater than 0 and less than 9");
        }
        if (maxAttempts < 1 || maxAttempts > 5) {
            throw invalid("max-attempts", "must be between 1 and 5");
        }
        requireAtLeastOneMillisecond(initialBackoff, "initial-backoff");
        requireAtLeastOneMillisecond(maxBackoff, "max-backoff");
        if (initialBackoff.compareTo(maxBackoff) > 0) {
            throw invalid("initial-backoff", "must not exceed max-backoff");
        }
    }

    private static void requireHttpUrl(URI url, String name) {
        if (url == null
                || !("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                || url.getHost() == null
                || url.getRawQuery() != null
                || url.getRawFragment() != null) {
            throw invalid(name, "must be an absolute http(s) URL without query or fragment");
        }
    }

    private static void requireAtLeastOneMillisecond(Duration value, String name) {
        // Anything shorter truncates to zero, which HTTP clients treat as "no timeout".
        if (value == null || value.compareTo(Duration.ofMillis(1)) < 0) {
            throw invalid(name, "must be at least 1ms");
        }
    }

    private static IllegalArgumentException invalid(String name, String reason) {
        return new IllegalArgumentException("recordwatch.edgar." + name + " " + reason);
    }
}
