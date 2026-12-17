package dev.johaan.recordwatch.integration;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "RECORDWATCH_TEST_JDBC_URL", matches = "jdbc:postgresql:.*")
class RecordWatchStandalonePostgresTest extends RecordWatchHttpScenario {
    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> System.getenv("RECORDWATCH_TEST_JDBC_URL"));
        properties.add("spring.datasource.username", () -> System.getenv().getOrDefault(
                "RECORDWATCH_TEST_DATABASE_USER", "recordwatch"));
        properties.add("spring.datasource.password", () -> System.getenv().getOrDefault(
                "RECORDWATCH_TEST_DATABASE_PASSWORD", "recordwatch"));
    }
}
