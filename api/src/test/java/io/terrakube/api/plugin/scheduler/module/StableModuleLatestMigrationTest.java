package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.module.ModuleVersion;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StableModuleLatestMigrationTest {
    private Connection connection;
    private Database database;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection("jdbc:h2:mem:defaults-" + UUID.randomUUID());
        database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        try (Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE module (id varchar(36) PRIMARY KEY, latest_version varchar(64))");
            sql.execute("""
                    CREATE TABLE module_version (module_id varchar(36), version varchar(256), status varchar(16),
                        git_tag varchar(256), UNIQUE (module_id, version))
                    """);
        }
    }

    @AfterEach
    void close() throws Exception {
        connection.close();
    }

    private void migrate() throws Exception {
        new Liquibase("db/changelog/local/changelog-2.35.0-module-latest-stable.xml",
                new ClassLoaderResourceAccessor(), database).update(new Contexts(), new LabelExpression());
    }

    @Test
    void repairsExistingCachesWithoutReinterpretingTagsOrRemovingHistory() throws Exception {
        String longVersion = "1.0.0+" + "x".repeat(250);
        try (Statement sql = connection.createStatement()) {
            sql.execute("""
                    INSERT INTO module VALUES
                        ('stable', '2.0.0-rc.1'), ('only-preview', NULL), ('removed', '5.0.0'),
                        ('empty', NULL), ('legacy', 'v9.0.0-rc.1'), ('malformed', 'unknown'),
                        ('build', '1.0.0+build-a'), ('long', NULL)
                    """);
            sql.execute("""
                    INSERT INTO module_version (module_id, version, status, git_tag) VALUES
                        ('stable', '1.9.0', 'active', NULL), ('stable', '1.10.0', 'deprecated', 'network/v1.10.0'),
                        ('stable', '2.0.0-rc.1', 'active', NULL), ('stable', '3.0.0', 'removed', NULL),
                        ('only-preview', '2.0.0-rc.2', 'active', NULL), ('only-preview', '2.0.0-rc.10', 'deprecated', NULL),
                        ('only-preview', '3.0.0', 'removed', NULL), ('removed', '5.0.0', 'removed', 'v5.0.0'),
                        ('legacy', 'v1.2.3', NULL, NULL), ('legacy', 'v9.0.0-rc.1', 'active', NULL),
                        ('malformed', 'main', 'active', 'v6.0.0'), ('malformed', NULL, 'active', NULL),
                        ('build', '1.0.0+build-a', 'active', NULL), ('build', '1.0.0+build-b', 'active', NULL)
                    """);
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO module_version VALUES ('long', ?, 'active', NULL)")) {
            insert.setString(1, longVersion);
            insert.executeUpdate();
        }
        migrate();
        assertThat(latest("stable")).isEqualTo("1.10.0");
        assertThat(latest("only-preview")).isEqualTo("2.0.0-rc.10");
        assertThat(latest("removed")).isEqualTo("Version pending");
        assertThat(latest("empty")).isEqualTo("Version pending");
        assertThat(latest("legacy")).isEqualTo("v1.2.3");
        assertThat(latest("malformed")).isEqualTo("Version pending");
        assertThat(latest("build")).isEqualTo("1.0.0+build-a");
        assertThat(latest("long")).isEqualTo(longVersion);
        assertColumn(256, ResultSetMetaData.columnNullable);
        try (Statement sql = connection.createStatement();
             ResultSet rows = sql.executeQuery("SELECT COUNT(*), COUNT(git_tag) FROM module_version")) {
            rows.next();
            assertThat(rows.getInt(1)).isEqualTo(15);
            assertThat(rows.getInt(2)).isEqualTo(3);
        }
        StableModuleLatestMigration replay = new StableModuleLatestMigration();
        replay.execute(database);
        assertThat(replay.getConfirmationMessage()).isEqualTo("Refreshed 0 cached module versions");
    }

    @Test
    void reversedRefreshAfterMigrationDoesNotRewriteAnEqualPrecedenceDefault() throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute("INSERT INTO module VALUES ('build', '1.0.0+build-b')");
            sql.execute("""
                    INSERT INTO module_version VALUES
                        ('build', '1.0.0+build-b', 'active', NULL),
                        ('build', '1.0.0+build-a', 'active', NULL)
                    """);
        }
        migrate();
        Module module = new Module();
        module.setId(UUID.randomUUID());
        module.setOrganization(new Organization());
        module.setLatestVersion(latest("build"));
        assertThat(module.getLatestVersion()).isEqualTo("1.0.0+build-a");

        var history = new ArrayList<ModuleVersion>();
        try (Statement sql = connection.createStatement();
             ResultSet rows = sql.executeQuery("SELECT version FROM module_version ORDER BY version DESC")) {
            while (rows.next()) {
                ModuleVersion version = new ModuleVersion();
                version.setVersion(rows.getString(1));
                history.add(version);
            }
        }
        ModuleRepository modules = mock(ModuleRepository.class);
        ModuleVersionRepository versions = mock(ModuleVersionRepository.class);
        when(versions.findAllByModuleId(module.getId())).thenReturn(history);
        new ModuleLatestVersion(modules, versions).recalculate(module);
        verify(versions).findAllByModuleId(module.getId());
        verifyNoInteractions(modules);
    }

    @Test
    void wideningPreservesExistingNotNullConstraints() throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute("ALTER TABLE module ALTER COLUMN latest_version SET NOT NULL");
        }
        migrate();
        assertColumn(256, ResultSetMetaData.columnNoNulls);
    }

    @Test
    void leavesAnAlreadyWiderColumnIntact() throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute("ALTER TABLE module ALTER COLUMN latest_version varchar(512) NOT NULL");
        }
        migrate();
        assertColumn(512, ResultSetMetaData.columnNoNulls);
    }

    @Test
    void skipsRemovedOrDeletedSelectionsEvenWhenTheCacheHasNotChanged() throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute("""
                    INSERT INTO module VALUES
                        ('removed', '2.0.0-rc.1'), ('deleted', NULL),
                        ('refreshed', '2.0.0-rc.1'), ('unchanged', '2.0.0-rc.1')
                    """);
            sql.execute("INSERT INTO module_version SELECT id, '1.9.0', 'active', NULL FROM module");
            sql.execute("INSERT INTO module_version SELECT id, '2.0.0-rc.1', 'active', NULL FROM module");
        }
        if (!connection.getAutoCommit()) {
            connection.commit();
        }
        String url = connection.getMetaData().getURL();
        // Commit another writer's changes after the migration has selected 1.9.0 for all four rows.
        database.setConnection(new JdbcConnection(connection) {
            @Override
            public PreparedStatement prepareStatement(String sql) throws DatabaseException {
                if (sql.startsWith("UPDATE ")) {
                    try (Connection writer = DriverManager.getConnection(url);
                         Statement edit = writer.createStatement()) {
                        assertThat(edit.executeUpdate("""
                                UPDATE module_version SET status = 'removed'
                                WHERE module_id = 'removed' AND version = '1.9.0'
                                """)).isOne();
                        assertThat(edit.executeUpdate("""
                                DELETE FROM module_version WHERE module_id = 'deleted' AND version = '1.9.0'
                                """)).isOne();
                        assertThat(edit.executeUpdate("""
                                UPDATE module SET latest_version = '3.0.0' WHERE id = 'refreshed'
                                """)).isOne();
                    } catch (SQLException e) {
                        throw new DatabaseException(e);
                    }
                }
                return super.prepareStatement(sql);
            }
        });
        StableModuleLatestMigration migration = new StableModuleLatestMigration();
        migration.execute(database);
        assertThat(latest("removed")).isEqualTo("2.0.0-rc.1");
        assertThat(latest("deleted")).isNull();
        assertThat(latest("refreshed")).isEqualTo("3.0.0");
        assertThat(latest("unchanged")).isEqualTo("1.9.0");
        assertThat(migration.getConfirmationMessage()).isEqualTo("Refreshed 1 cached module versions");
    }

    @Test
    void pagesBothModulesAndLongHistoriesWithBoundedStatements() throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.execute("INSERT INTO module SELECT 'm' || X, '3.0.0-rc.1' FROM SYSTEM_RANGE(1, 257)");
            sql.execute("INSERT INTO module_version SELECT id, '3.0.0-rc.1', 'active', NULL FROM module");
            sql.execute("INSERT INTO module_version SELECT id, '1.0.0', 'active', NULL FROM module");
            sql.execute("INSERT INTO module_version SELECT 'm1', '2.0.' || X, 'active', NULL FROM SYSTEM_RANGE(1, 2049)");
            sql.execute("SET QUERY_STATISTICS TRUE");
        }
        StableModuleLatestMigration migration = new StableModuleLatestMigration();
        migration.execute(database);
        assertThat(migration.getConfirmationMessage()).isEqualTo("Refreshed 257 cached module versions");
        // Three module pages, five version pages (one long history spans three), three updates.
        try (Statement sql = connection.createStatement();
             ResultSet rows = sql.executeQuery("""
                     SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                     WHERE SQL_STATEMENT LIKE 'SELECT id, latest_version FROM %'
                        OR SQL_STATEMENT LIKE 'SELECT module_id, version, status FROM %'
                        OR SQL_STATEMENT LIKE 'UPDATE % SET latest_version = CASE id%'
                     """)) {
            rows.next();
            assertThat(rows.getInt(1)).isEqualTo(11);
        }
        assertThat(latest("m1")).isEqualTo("2.0.2049");
        try (Statement sql = connection.createStatement();
             ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM module WHERE latest_version = '1.0.0'")) {
            rows.next();
            assertThat(rows.getInt(1)).isEqualTo(256);
        }
    }

    private String latest(String id) throws Exception {
        try (PreparedStatement sql = connection.prepareStatement("SELECT latest_version FROM module WHERE id = ?")) {
            sql.setString(1, id);
            try (ResultSet rows = sql.executeQuery()) {
                rows.next();
                return rows.getString(1);
            }
        }
    }

    private void assertColumn(int width, int nullability) throws Exception {
        try (Statement sql = connection.createStatement();
             ResultSet rows = sql.executeQuery("SELECT latest_version FROM module WHERE 1 = 0")) {
            assertThat(rows.getMetaData().getPrecision(1)).isEqualTo(width);
            assertThat(rows.getMetaData().isNullable(1)).isEqualTo(nullability);
        }
    }
}
