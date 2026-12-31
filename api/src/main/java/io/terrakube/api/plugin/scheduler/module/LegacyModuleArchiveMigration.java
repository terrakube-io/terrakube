package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.common.storage.ModuleArchivePath;
import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.CustomChangeException;
import liquibase.exception.DatabaseException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Remember the archive each existing version could use before the storage layout changed. */
public final class LegacyModuleArchiveMigration implements CustomTaskChange {

    private static final int PAGE_SIZE = 500;

    @Override
    public void execute(Database database) throws CustomChangeException {
        JdbcConnection connection = (JdbcConnection) database.getConnection();
        String schema = database.getDefaultSchemaName();
        String versions = database.escapeTableName(null, schema, "module_version");
        // Page by the indexed primary key. A constant zero offset also works on SQL Server.
        String select = """
                SELECT v.id, v.version, v.commit_info, v.legacy_archive_key, m.folder, m.provider,
                       m.name AS module_name, o.name AS organization_name
                FROM %s v
                JOIN %s m ON m.id = v.module_id
                JOIN %s o ON o.id = m.organization_id
                WHERE v.id > ?
                ORDER BY v.id OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY
                """.formatted(versions, database.escapeTableName(null, schema, "module"),
                database.escapeTableName(null, schema, "organization"));
        try (PreparedStatement page = connection.prepareStatement(select);
             PreparedStatement update = connection.prepareStatement("UPDATE " + versions
                     + " SET legacy_archive_key = ? WHERE id = ? AND legacy_archive_key IS NULL")) {
            page.setInt(2, PAGE_SIZE);
            String last = "";
            while (last != null) {
                page.setString(1, last);
                last = snapshot(page, update);
            }
        } catch (SQLException | DatabaseException e) {
            throw new CustomChangeException("Could not record the pre-upgrade module archive keys", e);
        }
    }

    private String snapshot(PreparedStatement page, PreparedStatement update) throws SQLException {
        String last = null;
        boolean pending = false;
        try (ResultSet rows = page.executeQuery()) {
            while (rows.next()) {
                last = rows.getString("id");
                if (rows.getString("legacy_archive_key") != null) {
                    continue;
                }
                String key = ModuleArchivePath.legacyArchiveKey(rows.getString("organization_name"),
                        rows.getString("module_name"), rows.getString("provider"), rows.getString("version"),
                        last, rows.getString("commit_info"), rows.getString("folder"));
                if (key != null) {
                    update.setString(1, key);
                    update.setString(2, last);
                    update.addBatch();
                    pending = true;
                }
            }
        }
        // Close the reader before issuing the writes on the same connection.
        if (pending) {
            update.executeBatch();
            update.clearBatch();
        }
        return last;
    }

    @Override
    public String getConfirmationMessage() {
        return "Recorded pre-upgrade module archive keys";
    }

    @Override
    public void setUp() {
    }

    @Override
    public void setFileOpener(ResourceAccessor resourceAccessor) {
    }

    @Override
    public ValidationErrors validate(Database database) {
        return new ValidationErrors();
    }
}
