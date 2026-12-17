package dev.johaan.recordwatch.edgar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class EdgarPropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RestClientAutoConfiguration.class))
            .withUserConfiguration(Config.class);

    @Test
    void defaultsAreSafeAndTheGatewayIsWiredWithoutAUserAgent() {
        context.run(run -> {
            assertThat(run).hasSingleBean(EdgarGateway.class);
            EdgarProperties properties = run.getBean(EdgarProperties.class);
            assertThat(properties.companiesBaseUrl()).isEqualTo(URI.create("https://www.sec.gov"));
            assertThat(properties.submissionsBaseUrl()).isEqualTo(URI.create("https://data.sec.gov"));
            assertThat(properties.userAgent()).isEmpty();
            assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(15));
            assertThat(properties.requestsPerSecond()).isEqualTo(8);
            assertThat(properties.maxAttempts()).isEqualTo(3);
            assertThat(properties.initialBackoff()).isEqualTo(Duration.ofMillis(500));
            assertThat(properties.maxBackoff()).isEqualTo(Duration.ofSeconds(8));
        });
    }

    @Test
    void bindsTheDocumentedPropertyNames() {
        context.withPropertyValues(
                "recordwatch.edgar.companies-base-url=http://localhost:1/www",
                "recordwatch.edgar.submissions-base-url=http://localhost:2/data",
                "recordwatch.edgar.user-agent=RecordWatch test@example.com",
                "recordwatch.edgar.connect-timeout=1s",
                "recordwatch.edgar.read-timeout=2s",
                "recordwatch.edgar.requests-per-second=4",
                "recordwatch.edgar.max-attempts=2",
                "recordwatch.edgar.initial-backoff=10ms",
                "recordwatch.edgar.max-backoff=20ms"
        ).run(run -> assertThat(run.getBean(EdgarProperties.class)).isEqualTo(new EdgarProperties(
                URI.create("http://localhost:1/www"), URI.create("http://localhost:2/data"),
                "RecordWatch test@example.com", Duration.ofSeconds(1), Duration.ofSeconds(2), 4, 2,
                Duration.ofMillis(10), Duration.ofMillis(20))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "companies-base-url=/relative",
            "submissions-base-url=ftp://example.com",
            "submissions-base-url=https://example.com?x=1",
            "user-agent=bad\u0001agent",
            "connect-timeout=0",
            "connect-timeout=-1s",
            "read-timeout=0",
            "read-timeout=1ns",
            "requests-per-second=0",
            "requests-per-second=9",
            "requests-per-second=NaN",
            "max-attempts=0",
            "max-attempts=6",
            "initial-backoff=0",
            "initial-backoff=9s"
    })
    void rejectsUnsafeSettingsAtStartup(String setting) {
        context.withPropertyValues("recordwatch.edgar." + setting).run(run -> {
            assertThat(run).hasFailed();
            assertThat(run.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("recordwatch.edgar.");
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(EdgarProperties.class)
    @Import(RestClientEdgarGateway.class)
    static class Config {
    }
}
