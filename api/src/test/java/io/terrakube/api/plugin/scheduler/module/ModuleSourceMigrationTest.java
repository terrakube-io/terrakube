package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ModuleSourceMigrationTest {

    @Test
    void backfillsEveryPageIncludingSharedRepositoriesAndPreservesExistingKeysOnRetry() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:module-source-" + UUID.randomUUID());
                Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE module (id VARCHAR(36) PRIMARY KEY, source VARCHAR(1024))");
            sql.execute("INSERT INTO module SELECT X, 'https://org@dev.azure.com/Org/Project/_git/Repo.GIT/' "
                    + "FROM SYSTEM_RANGE(1, 1001)");
            sql.execute("INSERT INTO module VALUES ('long', REPEAT('a', 1024)), ('missing', NULL)");
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            Liquibase liquibase = new Liquibase("db/changelog/local/changelog-2.35.0-module-normalized-source.xml",
                    new ClassLoaderResourceAccessor(), database);
            liquibase.update(new Contexts());

            String expected = RepoUrlNormalizer.lookupKey("https://dev.azure.com/org/project/repo");
            assertCount(sql, "SELECT COUNT(*) FROM module WHERE normalized_source = '" + expected + "'", 1001);
            assertCount(sql, "SELECT COUNT(*) FROM module WHERE LENGTH(normalized_source) = 64", 1002);
            assertCount(sql, "SELECT COUNT(*) FROM module WHERE normalized_source IS NULL", 1);
            assertCount(sql, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE INDEX_NAME = 'IDX_MODULE_NORMALIZED_SOURCE'", 1);

            sql.execute("UPDATE module SET normalized_source = 'stored' WHERE id = 'long'");
            sql.execute("UPDATE module SET source = 'https://GitHub.com/ORG/example.git' WHERE id = 'missing'");
            new ModuleSourceMigration().execute(database);
            assertCount(sql, "SELECT COUNT(*) FROM module WHERE normalized_source = 'stored'", 1);
            String updated = RepoUrlNormalizer.lookupKey("https://github.com/org/example");
            assertCount(sql, "SELECT COUNT(*) FROM module WHERE normalized_source = '" + updated + "'", 1);
        }
    }

    private static void assertCount(Statement statement, String query, int expected) throws Exception {
        try (ResultSet result = statement.executeQuery(query)) {
            assertThat(result.next()).isTrue();
            assertThat(result.getInt(1)).isEqualTo(expected);
        }
    }
}
