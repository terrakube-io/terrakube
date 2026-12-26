package io.terrakube.api;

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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitHubAppTokenUniqueMigrationTest {

    @Test
    void removesDuplicatesAndRejectsNewOnes() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:github-app-token-" + UUID.randomUUID());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE github_app_token (id VARCHAR(36) PRIMARY KEY, app_id VARCHAR(36), "
                    + "owner VARCHAR(255) NOT NULL)");
            statement.execute("CREATE INDEX index_app_id_owner ON github_app_token (app_id, owner)");
            statement.execute("INSERT INTO github_app_token (id, app_id, owner) VALUES "
                    + "('1', 'app-a', 'acme'), ('2', 'app-a', 'acme'), ('3', 'app-a', 'acme'), "
                    + "('4', 'app-a', 'other'), ('5', 'app-b', 'acme')");

            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            new Liquibase("db/changelog/local/changelog-2.35.0-github-app-token-unique.xml",
                    new ClassLoaderResourceAccessor(), database).update(new Contexts());

            List<String> ids = new ArrayList<>();
            try (ResultSet result = statement.executeQuery("SELECT id FROM github_app_token ORDER BY id")) {
                while (result.next()) {
                    ids.add(result.getString("id"));
                }
            }
            assertThat(ids).containsExactly("1", "4", "5");
            assertThatThrownBy(() -> statement.execute(
                    "INSERT INTO github_app_token (id, app_id, owner) VALUES ('6', 'app-a', 'acme')"))
                    .isInstanceOf(SQLException.class);
        }
    }
}
