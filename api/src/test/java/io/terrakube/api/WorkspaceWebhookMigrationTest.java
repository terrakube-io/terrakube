package io.terrakube.api;

import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceWebhookMigrationTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preservesDuplicateWebhooksAndRestoresOnlyMissingIndex(boolean existingIndex) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID());
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE workspace (id VARCHAR(36) PRIMARY KEY)");
            sql.execute("CREATE TABLE template (id VARCHAR(36) PRIMARY KEY)");
            sql.execute("CREATE TABLE webhook (id VARCHAR(36) PRIMARY KEY, reference_id VARCHAR(36), "
                    + "template_mapping VARCHAR, type VARCHAR)");
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            var resources = new ClassLoaderResourceAccessor();
            new Liquibase("db/changelog/local/changelog-2.22.2-webhook-triggers.xml", resources, database)
                    .update(new Contexts());
            sql.execute("INSERT INTO workspace VALUES ('w')");
            sql.execute("INSERT INTO webhook (id, workspace_id, branch) VALUES ('a','w','main'), ('b','w','dev')");
            if (existingIndex) {
                sql.execute("CREATE INDEX idx_webhook_workspace_id ON webhook(workspace_id)");
            }

            var migration = new Liquibase("db/changelog/local/changelog-2.35.0-workspace-webhook-index.xml",
                    resources, database);
            migration.update(new Contexts());
            migration.update(new Contexts());

            try (var rows = sql.executeQuery("SELECT id, workspace_id, branch FROM webhook ORDER BY id")) {
                for (String[] expected : new String[][] {{"a", "main"}, {"b", "dev"}}) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("id")).isEqualTo(expected[0]);
                    assertThat(rows.getString("workspace_id")).isEqualTo("w");
                    assertThat(rows.getString("branch")).isEqualTo(expected[1]);
                }
                assertThat(rows.next()).isFalse();
            }
            try (var indexes = connection.getMetaData().getIndexInfo(null, null, "WEBHOOK", false, false)) {
                int matches = 0;
                while (indexes.next()) {
                    if ("IDX_WEBHOOK_WORKSPACE_ID".equals(indexes.getString("INDEX_NAME"))) {
                        matches++;
                        assertThat(indexes.getBoolean("NON_UNIQUE")).isTrue();
                        assertThat(indexes.getString("COLUMN_NAME")).isEqualTo("WORKSPACE_ID");
                    }
                }
                assertThat(matches).isOne();
            }
            try (var keys = connection.getMetaData().getExportedKeys(null, null, "WORKSPACE")) {
                assertThat(keys.next()).isTrue();
                assertThat(keys.getString("FK_NAME")).isEqualTo("FK_WEBHOOK_WORKSPACE_ID");
                assertThat(keys.getString("FKCOLUMN_NAME")).isEqualTo("WORKSPACE_ID");
                assertThat(keys.getString("PKCOLUMN_NAME")).isEqualTo("ID");
                assertThat(keys.getInt("DELETE_RULE")).isEqualTo(DatabaseMetaData.importedKeyCascade);
                assertThat(keys.next()).isFalse();
            }
        }
    }
}
