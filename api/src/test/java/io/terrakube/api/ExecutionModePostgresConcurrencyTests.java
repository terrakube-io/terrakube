package io.terrakube.api;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "EXECUTION_TEST_POSTGRES_HOST", matches = ".+")
class ExecutionModePostgresConcurrencyTests extends ExecutionModeConcurrencyTests {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("io.terrakube.api.plugin.datasource.type", () -> "POSTGRESQL");
        registry.add("io.terrakube.api.plugin.datasource.hostname", () -> System.getenv("EXECUTION_TEST_POSTGRES_HOST"));
        registry.add("io.terrakube.api.plugin.datasource.databasePort", () -> System.getenv("EXECUTION_TEST_POSTGRES_PORT"));
        registry.add("io.terrakube.api.plugin.datasource.databaseName", () -> System.getenv("EXECUTION_TEST_POSTGRES_DATABASE"));
        registry.add("io.terrakube.api.plugin.datasource.databaseUser", () -> System.getenv("EXECUTION_TEST_POSTGRES_USER"));
        registry.add("io.terrakube.api.plugin.datasource.databasePassword", () -> System.getenv("EXECUTION_TEST_POSTGRES_PASSWORD"));
        registry.add("io.terrakube.api.plugin.scheduler.instanceName", () -> "executionModePostgresIT");
    }
}
