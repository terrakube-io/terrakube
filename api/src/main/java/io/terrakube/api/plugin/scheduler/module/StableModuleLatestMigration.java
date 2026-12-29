package io.terrakube.api.plugin.scheduler.module;

import io.terrakube.api.rs.VersionStatus;
import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.CustomChangeException;
import liquibase.exception.DatabaseException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;
import org.postgresql.PGConnection;
import org.postgresql.jdbc.PreferQueryMode;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

/** Repair only the cached module defaults. No VCS access, version mutations or polling required. */
public final class StableModuleLatestMigration implements CustomTaskChange {
    private static final int MODULE_PAGE_SIZE = 128;
    private static final int VERSION_PAGE_SIZE = 1024;

    private record CachedModule(String id, String previous, ModuleLatestVersion.Selection selection) {
        boolean changed() {
            return !Objects.equals(previous, selection.latest());
        }
    }

    private long updated;

    @Override
    public void execute(Database database) throws CustomChangeException {
        JdbcConnection connection = (JdbcConnection) database.getConnection();
        try {
            boolean cursor = "postgresql".equals(database.getShortName()) && !connection.getAutoCommit()
                    && connection.getUnderlyingConnection().isWrapperFor(PGConnection.class)
                    && connection.getUnderlyingConnection().unwrap(PGConnection.class).getPreferQueryMode() != PreferQueryMode.SIMPLE;
            repair(database, connection, cursor);
        } catch (SQLException | DatabaseException e) {
            throw new CustomChangeException("Could not refresh cached module versions", e);
        }
    }

    private void repair(Database database, JdbcConnection connection, boolean cursor) throws SQLException, DatabaseException {
        String modules = database.escapeTableName(null, database.getDefaultSchemaName(), "module");
        String versions = database.escapeTableName(null, database.getDefaultSchemaName(), "module_version");
        // Constant zero offset for SQL Server compatibility. Advance by the indexed key on every page.
        String modulePage = """
                SELECT id, latest_version FROM %s WHERE id > ?
                ORDER BY id OFFSET 0 ROWS FETCH NEXT %d ROWS ONLY
                """.formatted(modules, MODULE_PAGE_SIZE);
        // PostgreSQL can stream a forward-only result in an extended-protocol transaction. This
        // avoids repeatedly sorting the same large tag history. Otherwise bound each SELECT in SQL.
        String versionPage = """
                SELECT module_id, version, status FROM %s
                WHERE module_id >= ? AND module_id <= ? AND version IS NOT NULL
                """.formatted(versions)
                + (cursor ? "" : "AND (module_id > ? OR version > ?) ")
                + "ORDER BY module_id, version"
                + (cursor ? "" : " OFFSET 0 ROWS FETCH NEXT " + VERSION_PAGE_SIZE + " ROWS ONLY");
        updated = 0;
        try (PreparedStatement readModules = connection.prepareStatement(modulePage);
             PreparedStatement readVersions = connection.prepareStatement(versionPage)) {
            if (cursor) {
                readVersions.setFetchSize(VERSION_PAGE_SIZE);
            }
            String after = "";
            while (true) {
                var page = new LinkedHashMap<String, CachedModule>();
                readModules.setString(1, after);
                try (ResultSet rows = readModules.executeQuery()) {
                    while (rows.next()) {
                        String id = rows.getString(1);
                        page.put(id, new CachedModule(id, rows.getString(2), new ModuleLatestVersion.Selection()));
                    }
                }
                if (page.isEmpty()) {
                    break;
                }
                selectDefaults(readVersions, page, cursor);
                updated += writeChanges(connection, modules, versions,
                        page.values().stream().filter(CachedModule::changed).toList());
                if (page.size() < MODULE_PAGE_SIZE) {
                    break;
                }
                after = page.lastEntry().getKey();
            }
        }
    }

    // (module_id, version) is unique since 2.33. A single large history can span many pages.
    private static void selectDefaults(PreparedStatement read, LinkedHashMap<String, CachedModule> page, boolean cursor)
            throws SQLException {
        String module = page.firstEntry().getKey();
        String version = "";
        read.setString(2, page.lastEntry().getKey());
        int count;
        do {
            read.setString(1, module);
            if (!cursor) {
                read.setString(3, module);
                read.setString(4, version);
            }
            count = 0;
            try (ResultSet rows = read.executeQuery()) {
                while (rows.next()) {
                    count++;
                    module = rows.getString(1);
                    version = rows.getString(2);
                    CachedModule current = page.get(module);
                    if (current != null) {
                        current.selection().accept(version, VersionStatus.removed.name().equals(rows.getString(3)));
                    }
                }
            }
        } while (!cursor && count == VERSION_PAGE_SIZE);
    }

    // One UPDATE per changed page, with at most 768 parameters (SQL Server's limit is 2100).
    private static int writeChanges(JdbcConnection connection, String modules, String versions, List<CachedModule> changes)
            throws SQLException, DatabaseException {
        if (changes.isEmpty()) {
            return 0;
        }
        StringJoiner where = new StringJoiner(" OR ");
        StringJoiner candidates = new StringJoiner(", ");
        for (CachedModule change : changes) {
            where.add(change.previous() == null ? "(id = ? AND latest_version IS NULL)" : "(id = ? AND latest_version = ?)");
            candidates.add("(CAST(? AS varchar(36)), CAST(? AS varchar(256)))");
        }
        // Removing the chosen version need not change the old cache. Check both in the same
        // statement, using the unique (module_id, version) key. A null candidate means pending.
        String sql = """
                UPDATE %s SET latest_version = CASE id%s ELSE latest_version END
                WHERE (%s) AND id IN (
                    SELECT c.module_id FROM (VALUES %s) AS c(module_id, version)
                    LEFT JOIN %s v ON v.module_id = c.module_id AND v.version = c.version
                    WHERE c.version IS NULL OR (v.version IS NOT NULL AND (v.status IS NULL OR v.status <> 'removed'))
                )
                """.formatted(modules, " WHEN ? THEN ?".repeat(changes.size()), where, candidates, versions);
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            int index = 1;
            for (CachedModule change : changes) {
                update.setString(index++, change.id());
                update.setString(index++, change.selection().latest());
            }
            for (CachedModule change : changes) {
                update.setString(index++, change.id());
                if (change.previous() != null) {
                    update.setString(index++, change.previous());
                }
            }
            for (CachedModule change : changes) {
                update.setString(index++, change.id());
                update.setString(index++, change.selection().selectedVersion());
            }
            return update.executeUpdate();
        }
    }

    @Override
    public String getConfirmationMessage() {
        return "Refreshed " + updated + " cached module versions";
    }

    @Override
    public void setUp() { }

    @Override
    public void setFileOpener(ResourceAccessor resourceAccessor) { }

    @Override
    public ValidationErrors validate(Database database) {
        return new ValidationErrors();
    }
}
