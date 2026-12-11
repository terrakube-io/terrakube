package io.terrakube.api;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves that the unique constraints {@code const_provider}, {@code const_version} and {@code const_implementation}
 * from changelog-1.2 are enforced on PostgreSQL. They are declared with {@code disabled="true"}, which Liquibase
 * applies only on Oracle; on PostgreSQL they are created {@code DEFERRABLE INITIALLY DEFERRED}, so a duplicate is
 * rejected when its transaction commits (here: at once, with auto-commit).
 *
 * <p>Result (research O7, 2026-12-10): all three are created and enforced on PostgreSQL 16, so the provider hosting
 * changelog adds no constraint. Publishing relies on them to resolve concurrent creates of the same version.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderHostedConstraintTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("terrakube")
            .withUsername("terrakube")
            .withPassword("terrakube");

    private static final String ORG = "00000000-0000-0000-0000-00000000c001";
    private static final String PROVIDER = "00000000-0000-0000-0000-00000000c002";
    private static final String VERSION = "00000000-0000-0000-0000-00000000c003";

    @BeforeAll
    void migrate() throws Exception {
        try (Connection connection = connect()) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            new Liquibase("db/changelog/changelog.xml", new ClassLoaderResourceAccessor(), database)
                    .update(new Contexts(), new LabelExpression());
        }
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO organization (id, name) VALUES ('" + ORG + "', 'constraint-org')");
            statement.executeUpdate("INSERT INTO provider (id, name, organization_id) VALUES ('" + PROVIDER
                    + "', 'internal', '" + ORG + "')");
            statement.executeUpdate("INSERT INTO version (id, version_number, protocols, provider_id) VALUES ('"
                    + VERSION + "', '1.0.0', '5.0', '" + PROVIDER + "')");
            statement.executeUpdate(implementationInsert("00000000-0000-0000-0000-00000000c004"));
        }
    }

    @Test
    void constraintsExist() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM pg_constraint WHERE contype = 'u' AND conname IN "
                     + "('const_provider', 'const_version', 'const_implementation')")) {
            result.next();
            assertThat(result.getInt(1)).isEqualTo(3);
        }
    }

    @Test
    void duplicateProviderNameIsRejected() {
        assertThatThrownBy(() -> execute("INSERT INTO provider (id, name, organization_id) VALUES "
                + "('00000000-0000-0000-0000-00000000c010', 'internal', '" + ORG + "')"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("const_provider");
    }

    @Test
    void duplicateVersionNumberIsRejected() {
        assertThatThrownBy(() -> execute("INSERT INTO version (id, version_number, protocols, provider_id) VALUES "
                + "('00000000-0000-0000-0000-00000000c011', '1.0.0', '5.0', '" + PROVIDER + "')"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("const_version");
    }

    @Test
    void duplicatePlatformIsRejected() {
        assertThatThrownBy(() -> execute(implementationInsert("00000000-0000-0000-0000-00000000c012")))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("const_implementation");
    }

    private static String implementationInsert(String id) {
        return "INSERT INTO implementation (id, os, arch, filename, download_url, shasums_url, shasums_signature_url, "
                + "shasum, key_id, trust_signature, source, source_url, version_id) VALUES ('" + id
                + "', 'linux', 'amd64', 'f.zip', 'u', 'u', 'u', 's', 'k', 't', 's', 'u', '" + VERSION + "')";
    }

    private void execute(String sql) throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private Connection connect() throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        SQLException lastFailure;
        do {
            try {
                return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            } catch (SQLException exception) {
                lastFailure = exception;
                Thread.sleep(200);
            }
        } while (System.nanoTime() < deadline);
        throw lastFailure;
    }
}
