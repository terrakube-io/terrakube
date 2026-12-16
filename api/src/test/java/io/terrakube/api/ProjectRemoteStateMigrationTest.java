package io.terrakube.api;

import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.change.Change;
import liquibase.change.core.UpdateDataChange;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProjectRemoteStateMigrationTest {

    @Test
    void initializesExistingWorkspacesAndDefaultsNewOnesToFalse() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:project-remote-state-" + UUID.randomUUID());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE workspace (id VARCHAR(36) PRIMARY KEY)");
            statement.execute("INSERT INTO workspace (id) VALUES ('existing')");

            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            Liquibase liquibase = new Liquibase("db/changelog/local/changelog-2.35.0-project-remote-state.xml",
                    new ClassLoaderResourceAccessor(), database);
            liquibase.update(new Contexts());

            statement.execute("INSERT INTO workspace (id) VALUES ('new')");
            try (ResultSet result = statement.executeQuery(
                    "SELECT id, project_remote_state FROM workspace ORDER BY id")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString("id")).isEqualTo("existing");
                assertThat(result.getObject("project_remote_state")).isEqualTo(false);
                assertThat(result.next()).isTrue();
                assertThat(result.getString("id")).isEqualTo("new");
                assertThat(result.getObject("project_remote_state")).isEqualTo(false);
                assertThat(result.next()).isFalse();
            }
            assertThatThrownBy(() -> statement.execute(
                    "INSERT INTO workspace (id, project_remote_state) VALUES ('invalid', NULL)"))
                    .isInstanceOf(SQLException.class);

            statement.execute("ALTER TABLE workspace ALTER COLUMN project_remote_state DROP NOT NULL");
            statement.execute("UPDATE workspace SET project_remote_state = NULL WHERE id = 'existing'");
            statement.execute("UPDATE workspace SET project_remote_state = TRUE WHERE id = 'new'");
            DatabaseChangeLog changelog = liquibase.getDatabaseChangeLog();
            List<Change> updates = changelog.getChangeSets().getFirst().getChanges().stream()
                    .filter(UpdateDataChange.class::isInstance)
                    .toList();
            assertThat(updates).hasSize(1);
            database.executeStatements(updates.getFirst(), changelog, List.of());
            try (ResultSet result = statement.executeQuery(
                    "SELECT id, project_remote_state FROM workspace ORDER BY id")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getObject("project_remote_state")).isEqualTo(false);
                assertThat(result.next()).isTrue();
                assertThat(result.getObject("project_remote_state")).isEqualTo(true);
            }
        }
    }
}
