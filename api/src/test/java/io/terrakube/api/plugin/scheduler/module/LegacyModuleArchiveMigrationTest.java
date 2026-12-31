package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.common.storage.ModuleArchivePath;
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

class LegacyModuleArchiveMigrationTest {

    @Test
    void snapshotsExistingRowsAcrossPagesWithoutRebindingOnRestart() throws Exception {
        String original = "a".repeat(40);
        String id = UUID.randomUUID().toString();
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:legacy-archives-" + UUID.randomUUID());
             Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE organization (id VARCHAR(36) PRIMARY KEY, name VARCHAR(32))");
            sql.execute("CREATE TABLE module (id VARCHAR(36) PRIMARY KEY, name VARCHAR(32), organization_id VARCHAR(36), "
                    + "provider VARCHAR(64), folder VARCHAR(256))");
            sql.execute("CREATE TABLE module_version (id VARCHAR(36) PRIMARY KEY, module_id VARCHAR(36), "
                    + "version VARCHAR(256), commit_info VARCHAR(256))");
            sql.execute("INSERT INTO organization VALUES ('org-id', 'org')");
            sql.execute("INSERT INTO module VALUES ('m', 'network', 'org-id', 'aws', 'vpc')");
            sql.execute("INSERT INTO module_version SELECT RANDOM_UUID(), 'm', '1.1.' || X, REPEAT('f', 64) "
                    + "FROM SYSTEM_RANGE(1, 1001)");
            sql.execute("INSERT INTO module_version VALUES ('" + id + "', 'm', '1.0.0', '" + original + "'), "
                    + "(RANDOM_UUID(), 'm', '0.9.0', '0000000'), "
                    + "(REPEAT('x', 36), 'm', '0.8.0', REPEAT('a', 40))");

            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            Liquibase liquibase = new Liquibase("db/changelog/local/changelog-2.35.0-legacy-module-archive.xml",
                    new ClassLoaderResourceAccessor(), database);
            liquibase.update(new Contexts());
            String key = ModuleArchivePath.legacyArchiveKey("org", "network", "aws", "1.0.0", id, original, "vpc");
            assertThat(value(sql, "SELECT COUNT(legacy_archive_key) FROM module_version")).isEqualTo("1002");
            assertThat(keyFor(sql, "1.0.0")).isEqualTo(key);
            assertThat(keyFor(sql, "0.9.0")).isNull();
            assertThat(keyFor(sql, "0.8.0")).isNull();

            sql.execute("UPDATE module_version SET commit_info = REPEAT('b', 40) WHERE version = '1.0.0'");
            new LegacyModuleArchiveMigration().execute(database);
            assertThat(keyFor(sql, "1.0.0")).isEqualTo(key);
            sql.execute("INSERT INTO module_version(id, module_id, version, commit_info) "
                    + "VALUES (RANDOM_UUID(), 'm', '2.0.0', REPEAT('c', 40))");
            liquibase.update(new Contexts());
            assertThat(keyFor(sql, "1.0.0")).isEqualTo(key);
            assertThat(keyFor(sql, "2.0.0")).isNull();
        }
    }

    private String keyFor(Statement sql, String version) throws Exception {
        return value(sql, "SELECT legacy_archive_key FROM module_version WHERE version = '" + version + "'");
    }

    private String value(Statement sql, String query) throws Exception {
        try (ResultSet rows = sql.executeQuery(query)) {
            assertThat(rows.next()).isTrue();
            return rows.getString(1);
        }
    }
}
