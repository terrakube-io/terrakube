package io.terrakube.api.plugin.scheduler.module;

import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModuleRefreshRevisionMigrationTest {

    @Test
    void existingAndNewModulesStartAtZeroWithoutChangingRefreshHistory() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:refresh-revision-" + UUID.randomUUID());
                var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE module (id INT PRIMARY KEY, last_refresh TIMESTAMP)");
            sql.execute("INSERT INTO module VALUES (1, TIMESTAMP '2025-01-01 12:00:00'), (2, NULL)");
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            var claim = new Liquibase("db/changelog/local/changelog-2.35.0-module-refresh-claim.xml",
                    new ClassLoaderResourceAccessor(), database);
            claim.update(new Contexts());
            var migration = new Liquibase("db/changelog/local/changelog-2.35.0-module-refresh-revision.xml",
                    new ClassLoaderResourceAccessor(), database);
            migration.update(new Contexts());

            sql.execute("INSERT INTO module (id) VALUES (3)");
            try (var rows = sql.executeQuery("SELECT refresh_revision, refresh_claim_id, last_refresh FROM module ORDER BY id")) {
                for (int id = 1; id <= 3; id++) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getObject("refresh_revision")).isEqualTo(0L);
                    assertThat(rows.getObject("refresh_claim_id")).isNull();
                    assertThat(rows.getTimestamp("last_refresh") != null).isEqualTo(id == 1);
                }
            }
            assertThatThrownBy(() -> sql.execute("UPDATE module SET refresh_revision = NULL WHERE id = 1"))
                    .isInstanceOf(SQLException.class);
        }
    }
}
