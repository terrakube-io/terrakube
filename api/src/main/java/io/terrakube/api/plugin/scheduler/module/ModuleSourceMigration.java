package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.plugin.vcs.RepoUrlNormalizer;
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

/** Backfill the lookup column with the same URI handling as a write through the API. */
public class ModuleSourceMigration implements CustomTaskChange {

    private static final int BATCH_SIZE = 500;

    @Override
    public void execute(Database database) throws CustomChangeException {
        JdbcConnection connection = (JdbcConnection) database.getConnection();
        // Page by the UUID primary key before filtering. A newly added column has no statistics,
        // so WHERE normalized_source IS NULL can make PostgreSQL scan and sort the table for each page.
        try (PreparedStatement page = connection.prepareStatement(
                "SELECT id, CASE WHEN normalized_source IS NULL THEN source END AS pending_source "
                        + "FROM module WHERE id > ? ORDER BY id OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY");
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE module SET normalized_source = ? WHERE id = ? AND normalized_source IS NULL")) {
            page.setInt(2, BATCH_SIZE);
            String lastId = "";
            while (lastId != null) {
                page.setString(1, lastId);
                lastId = migratePage(page, update);
            }
        } catch (SQLException | DatabaseException e) {
            throw new CustomChangeException("Failed to backfill module repository URLs", e);
        }
    }

    private String migratePage(PreparedStatement page, PreparedStatement update) throws SQLException {
        String lastId = null;
        boolean pending = false;
        try (ResultSet result = page.executeQuery()) {
            while (result.next()) {
                lastId = result.getString("id");
                String source = result.getString("pending_source");
                if (source != null) {
                    update.setString(1, RepoUrlNormalizer.lookupKey(RepoUrlNormalizer.normalize(source)));
                    update.setString(2, lastId);
                    update.addBatch();
                    pending = true;
                }
            }
        }
        // SQL Server can require the page's result set to be closed before the updates.
        if (pending) {
            update.executeBatch();
            update.clearBatch();
        }
        return lastId;
    }

    @Override
    public String getConfirmationMessage() {
        return "Backfilled module repository URLs";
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
