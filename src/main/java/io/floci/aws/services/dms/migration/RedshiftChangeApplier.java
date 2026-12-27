package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

/**
 * Applies the net changes of a batch of source transactions to Amazon Redshift tables the full load created. Each
 * table's changed rows are staged as CSV in S3 and loaded with {@code COPY} into a work table; then, in one
 * transaction over every table of the batch, the values an update left unchanged are copied into the work table from
 * the target row it replaces, the target rows with a changed key are deleted, the deleted keys are deleted, and the
 * work tables' rows are inserted. Applying a batch again therefore leaves the same rows.
 */
@ApplicationScoped
public class RedshiftChangeApplier {

    /** The net change of one table, its values already in the text the full load stages. */
    record TableChange(ChangeTable table, boolean truncated, List<ChangedRow> rows, List<List<String>> deletedKeys) {
    }

    /**
     * A row a change leaves.
     *
     * @param values    the values in the order of the read columns; one in {@code unchanged} is a placeholder
     * @param unchanged the places of the values an update left unchanged, which the target row still holds
     * @param priorKey  the key of the target row that holds them
     */
    record ChangedRow(List<String> values, Set<Integer> unchanged, List<String> priorKey) {
    }

    private static final String UNCHANGED_COLUMN = "dms_unchanged";
    private static final String NULLS_COLUMN = "dms_nulls";
    /** The control table, in {@code ControlTablesSettings.ControlSchema}, that keeps where each task's changes end. */
    static final String CHECKPOINT_TABLE = "awsdms_txn_state";
    private static final String DEFAULT_CONTROL_SCHEMA = "public";
    private static final String WORK_TABLE_PREFIX = "awsdms_changes";
    /** A marker of no places. Never empty, so COPY cannot load it as NULL or an empty string. */
    private static final String NO_PLACES = ",";
    private static final String PRIOR_KEY_COLUMN = "dms_prior_key_";

    private static final Logger LOG = Logger.getLogger(RedshiftChangeApplier.class);

    private final RedshiftCsvStager stager;
    private final RedshiftTableLoader tableLoader;

    @Inject
    public RedshiftChangeApplier(RedshiftCsvStager stager, RedshiftTableLoader tableLoader) {
        this.stager = stager;
        this.tableLoader = tableLoader;
    }

    /**
     * One table's work table, which is dropped with the objects staged for it whether or not staging succeeds. The keys
     * of the staged objects are added once they exist.
     */
    private record Staged(TableChange change, TargetTable work, List<String> keys, Helpers helpers) {
    }

    /** The names of the work table's own columns, none of which is a name of the table's columns. */
    private record Helpers(List<String> priorKey, String unchanged, String nulls) {
    }

    /**
     * Where the target's changes from the task's source end: the end of the last transaction applied in the target's
     * own transaction. A run that does not resume forgets it, as its source position starts again.
     *
     * <p>The position is looked for in the control table of every schema, as {@code ControlSchema} may have changed
     * since it was saved, and is moved into the current one. Otherwise a resumed run would apply a committed batch
     * again.
     *
     * @return the end of the last transaction the target holds, or {@code null} when none
     */
    String appliedThrough(DmsMigrationRun run, RedshiftTarget target) throws SQLException {
        return appliedThrough(run, target, PostgresChangeSource::isBefore);
    }

    /**
     * Where the target's changes from the task's source end, ordering positions with {@code isBefore}.
     *
     * @return the end of the last transaction the target holds, or {@code null} when none
     */
    String appliedThrough(DmsMigrationRun run, RedshiftTarget target, BiPredicate<String, String> isBefore)
            throws SQLException {
        try (Connection connection = tableLoader.openConnection(target)) {
            String table = createCheckpointTable(connection, run);
            // Only the tables that hold this task's position are touched; another task's may be read-only to us.
            Map<String, String> holding = new LinkedHashMap<>();
            for (String saved : checkpointTables(connection)) {
                try {
                    String found = savedPosition(connection, saved, run, isBefore);
                    if (found != null) {
                        holding.put(saved, found);
                    }
                } catch (SQLException e) {
                    if (saved.equalsIgnoreCase(table)) {
                        throw e;
                    }
                    LOG.debugv(e, "Skipping the control table {0}, which this task cannot read", saved);
                }
            }
            String through = null;
            if (run.resumed()) {
                for (String found : holding.values()) {
                    if (through == null || isBefore.test(through, found)) {
                        through = found;
                    }
                }
            }
            if (holding.isEmpty() || holding.size() == 1 && through != null
                    && through.equals(holding.get(table))) {
                return through;
            }
            connection.setAutoCommit(false);
            try {
                for (String saved : holding.keySet()) {
                    forget(connection, saved, run);
                }
                if (through != null) {
                    record(connection, table, run, through);
                }
                connection.commit();
                return through;
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /** Every control table that keeps applied positions, in whatever schema it is. */
    private static List<String> checkpointTables(Connection connection) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT table_schema FROM"
                + " information_schema.columns WHERE table_name = ? AND column_name IN ('task_arn', 'checkpoint')"
                + " GROUP BY table_schema HAVING COUNT(DISTINCT column_name) = 2")) {
            statement.setString(1, CHECKPOINT_TABLE);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    tables.add(PostgresWire.quoteIdentifier(rows.getString(1)) + "."
                            + PostgresWire.quoteIdentifier(CHECKPOINT_TABLE));
                }
            }
        }
        return tables;
    }

    private static String savedPosition(Connection connection, String table, DmsMigrationRun run,
                                        BiPredicate<String, String> isBefore) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT "
                + PostgresWire.quoteIdentifier("checkpoint") + " FROM " + table + " WHERE "
                + PostgresWire.quoteIdentifier("task_arn") + " = ?")) {
            statement.setString(1, run.taskArn());
            String through = null;
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String found = rows.getString(1);
                    if (found != null && (through == null || isBefore.test(through, found))) {
                        through = found;
                    }
                }
            }
            return through;
        }
    }

    private static void record(Connection connection, String table, DmsMigrationRun run, String through)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + table + " VALUES (?, ?)")) {
            statement.setString(1, run.taskArn());
            statement.setString(2, through);
            statement.executeUpdate();
        }
    }

    /**
     * Applies {@code changes} in one transaction, which also records {@code endLsn} as where the target's changes
     * end, so a batch the target committed is never applied twice.
     *
     * @return for each table, the number of updated rows that were not written because the target no longer holds
     *         the row their unchanged values are in; a table that wrote every row is left out
     */
    Map<ChangeTable, Long> apply(DmsMigrationRun run, RedshiftTarget target, RedshiftEndpointOptions options,
                                 List<TableChange> changes, String endLsn) throws Exception {
        List<Staged> staged = new ArrayList<>();
        Map<ChangeTable, Long> dropped = new IdentityHashMap<>();
        try (Connection connection = tableLoader.openConnection(target)) {
            createCheckpointTable(connection, run);
            try {
                String runId = UUID.randomUUID().toString();
                for (TableChange change : changes) {
                    if (!change.rows().isEmpty()) {
                        stage(run, connection, runId, change, options, staged);
                    }
                }
                connection.setAutoCommit(false);
                try {
                    for (Staged work : staged) {
                        restoreNulls(connection, work);
                        long missing = fillUnchanged(connection, work);
                        if (missing > 0) {
                            dropped.put(work.change().table(), missing);
                        }
                    }
                    for (TableChange change : changes) {
                        Staged work = staged.stream().filter(s -> s.change() == change).findFirst().orElse(null);
                        applyTable(connection, change, work);
                    }
                    forget(connection, checkpointTable(run), run);
                    record(connection, checkpointTable(run), run, endLsn);
                    connection.commit();
                } catch (SQLException | RuntimeException e) {
                    rollback(connection, e);
                    throw e;
                } finally {
                    connection.setAutoCommit(true);
                }
            } finally {
                for (Staged work : staged) {
                    cleanUp(run, connection, work, options);
                }
            }
        }
        return dropped;
    }

    private void stage(DmsMigrationRun run, Connection connection, String runId, TableChange change,
                       RedshiftEndpointOptions options, List<Staged> staged)
            throws SQLException, IOException, StageCancelledException {
        ChangeTable table = change.table();
        TargetTable target = table.plan().target();
        List<TargetColumn> columns = new ArrayList<>();
        for (TargetColumn column : target.columns()) {
            if (column.sourceName() != null) {
                // A value an update left unchanged is loaded as NULL until it is copied from the target.
                columns.add(new TargetColumn(column.sourceName(), column.name(), column.type(), true, 0, null));
            }
        }
        Set<String> taken = new HashSet<>();
        for (TargetColumn column : target.columns()) {
            taken.add(column.name().toLowerCase(Locale.ROOT));
        }
        List<String> priorKey = new ArrayList<>();
        for (int i = 0; i < table.targetKey().size(); i++) {
            String keyColumn = table.targetKey().get(i);
            TargetColumn key = target.columns().stream().filter(column -> column.name().equals(keyColumn))
                    .findFirst().orElseThrow();
            String name = unusedName(PRIOR_KEY_COLUMN + (i + 1), taken);
            priorKey.add(name);
            columns.add(new TargetColumn(name, name, key.type(), true, 0, null));
        }
        Helpers helpers = new Helpers(priorKey, unusedName(UNCHANGED_COLUMN, taken), unusedName(NULLS_COLUMN, taken));
        DmsDataType places = DmsDataType.string(Math.max(64, 8 * table.readColumns().size()));
        columns.add(new TargetColumn(helpers.unchanged(), helpers.unchanged(), places, true, 0, null));
        columns.add(new TargetColumn(helpers.nulls(), helpers.nulls(), places, true, 0, null));
        TargetTable work = new TargetTable(target.schema(), WORK_TABLE_PREFIX + runId.replace("-", "") + "_"
                + Integer.toHexString(target.table().hashCode()), columns, null);
        try (Statement statement = connection.createStatement()) {
            statement.execute(RedshiftTableLoader.createTableSql(qualified(work), false, work, run.settings(),
                    options));
        }
        Staged entry = new Staged(change, work, new ArrayList<>(), helpers);
        staged.add(entry);
        StagedTable csv = stager.stage(run.accountId(), run.region(), run.taskArn(), runId, table.plan().read(),
                options, out -> writeRows(out, change.rows()), run::stopRequested);
        entry.keys().addAll(csv.keys());
        tableLoader.copyFiles(connection, run.accountId(), run.taskArn(), work, csv.keys(), options,
                run::stopRequested);
    }

    /**
     * Sets the NULL values back to NULL. A NULL is staged as an empty field, which {@code COPY} loads into a character
     * column as an empty string unless the endpoint sets {@code EmptyAsNull}.
     */
    private static void restoreNulls(Connection connection, Staged staged) throws SQLException {
        Set<Integer> places = new TreeSet<>();
        for (ChangedRow row : staged.change().rows()) {
            places.addAll(nulls(row));
        }
        if (places.isEmpty()) {
            return;
        }
        String work = qualified(staged.work());
        String marker = PostgresWire.quoteIdentifier(staged.helpers().nulls());
        List<String> columns = staged.change().table().targetColumns();
        StringBuilder sql = new StringBuilder("UPDATE ").append(work).append(" SET ");
        for (int place : places) {
            String column = PostgresWire.quoteIdentifier(columns.get(place));
            sql.append(column).append(" = CASE WHEN ").append(marker).append(" LIKE '%,").append(place)
                    .append(",%' THEN NULL ELSE ").append(column).append(" END, ");
        }
        sql.append(marker).append(" = '").append(NO_PLACES).append("' WHERE ").append(marker).append(" <> '")
                .append(NO_PLACES).append('\'');
        execute(connection, sql.toString());
    }

    /** The places of the row's NULL values, which are neither unchanged nor empty strings. */
    private static Set<Integer> nulls(ChangedRow row) {
        Set<Integer> places = new TreeSet<>();
        for (int i = 0; i < row.values().size(); i++) {
            if (row.values().get(i) == null && !row.unchanged().contains(i)) {
                places.add(i);
            }
        }
        return places;
    }

    private static String places(Set<Integer> places) {
        return places.isEmpty() ? NO_PLACES : "," + places.stream().sorted().map(String::valueOf)
                .collect(Collectors.joining(",")) + ",";
    }

    /**
     * Copies the values updates left unchanged from the target rows they replace into the work table, then removes the
     * work rows whose target row is gone, which a later delete in the source accounts for.
     *
     * @return the number of work rows removed
     */
    private static long fillUnchanged(Connection connection, Staged staged) throws SQLException {
        TableChange change = staged.change();
        Set<Integer> places = new TreeSet<>();
        for (ChangedRow row : change.rows()) {
            places.addAll(row.unchanged());
        }
        if (places.isEmpty()) {
            return 0;
        }
        ChangeTable table = change.table();
        String work = qualified(staged.work());
        String marker = PostgresWire.quoteIdentifier(staged.helpers().unchanged());
        List<String> columns = table.targetColumns();
        StringBuilder sql = new StringBuilder("UPDATE ").append(work).append(" SET ");
        for (int place : places) {
            String column = PostgresWire.quoteIdentifier(columns.get(place));
            sql.append(column).append(" = CASE WHEN ").append(work).append('.').append(marker)
                    .append(" LIKE '%,").append(place).append(",%' THEN t.").append(column).append(" ELSE ")
                    .append(work).append('.').append(column).append(" END, ");
        }
        sql.append(marker).append(" = '").append(NO_PLACES).append("' FROM ").append(qualified(table.plan().target()))
                .append(" t WHERE ").append(work).append('.').append(marker).append(" <> '").append(NO_PLACES).append('\'');
        for (int i = 0; i < table.targetKey().size(); i++) {
            sql.append(" AND t.").append(PostgresWire.quoteIdentifier(table.targetKey().get(i))).append(" = ")
                    .append(work).append('.').append(PostgresWire.quoteIdentifier(staged.helpers().priorKey().get(i)));
        }
        execute(connection, sql.toString());
        try (Statement statement = connection.createStatement()) {
            return statement.executeUpdate("DELETE FROM " + work + " WHERE " + marker + " <> '" + NO_PLACES + "'");
        }
    }

    private void applyTable(Connection connection, TableChange change, Staged staged) throws SQLException {
        ChangeTable table = change.table();
        TargetTable target = table.plan().target();
        String qualified = qualified(target);
        if (change.truncated()) {
            execute(connection, "DELETE FROM " + qualified);
        }
        if (!change.deletedKeys().isEmpty()) {
            deleteKeys(connection, qualified, table.targetKey(), change.deletedKeys());
        }
        if (staged != null) {
            String work = qualified(staged.work());
            StringBuilder match = new StringBuilder();
            for (String column : table.targetKey()) {
                if (!match.isEmpty()) {
                    match.append(" AND ");
                }
                String name = PostgresWire.quoteIdentifier(column);
                match.append("w.").append(name).append(" = ").append(qualified).append('.').append(name);
            }
            execute(connection, "DELETE FROM " + qualified + " WHERE EXISTS (SELECT 1 FROM " + work + " w WHERE "
                    + match + ")");
            String columns = String.join(", ", table.targetColumns().stream()
                    .map(PostgresWire::quoteIdentifier).toList());
            execute(connection, "INSERT INTO " + qualified + " (" + columns + ") SELECT " + columns + " FROM "
                    + work);
        }
    }

    private static void deleteKeys(Connection connection, String qualified, List<String> keyColumns,
                                   List<List<String>> keys) throws SQLException {
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(qualified).append(" WHERE ");
        for (int i = 0; i < keyColumns.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            sql.append(PostgresWire.quoteIdentifier(keyColumns.get(i))).append(" = ?");
        }
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (List<String> key : keys) {
                for (int i = 0; i < key.size(); i++) {
                    statement.setString(i + 1, key.get(i));
                }
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void cleanUp(DmsMigrationRun run, Connection connection, Staged staged, RedshiftEndpointOptions options) {
        try {
            connection.setAutoCommit(true);
            execute(connection, "DROP TABLE IF EXISTS " + qualified(staged.work()));
        } catch (SQLException e) {
            LOG.warnv(e, "Could not drop the work table {0}", staged.work().table());
        }
        if (!staged.keys().isEmpty()) {
            stager.deleteStagedKeys(run.accountId(), run.region(), run.taskArn(), options, staged.keys());
        }
    }

    private static long writeRows(OutputStream out, List<ChangedRow> rows) throws IOException {
        for (ChangedRow row : rows) {
            List<String> values = new ArrayList<>(row.values().size() + row.priorKey().size() + 1);
            for (int i = 0; i < row.values().size(); i++) {
                values.add(row.unchanged().contains(i) ? null : row.values().get(i));
            }
            values.addAll(row.priorKey());
            values.add(places(row.unchanged()));
            values.add(places(nulls(row)));
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    line.append(',');
                }
                String value = values.get(i);
                if (value != null) {
                    line.append('"').append(value.replace("\"", "\"\"")).append('"');
                }
            }
            out.write(line.append('\n').toString().getBytes(StandardCharsets.UTF_8));
        }
        return rows.size();
    }

    private static String controlSchema(DmsMigrationRun run) {
        String schema = run.settings().controlSchema();
        return schema != null ? schema : DEFAULT_CONTROL_SCHEMA;
    }

    private static String checkpointTable(DmsMigrationRun run) {
        return PostgresWire.quoteIdentifier(controlSchema(run)) + "." + PostgresWire.quoteIdentifier(CHECKPOINT_TABLE);
    }

    /**
     * Creates the control table that keeps each task's applied position, and the control schema when the task names
     * one, and checks the table is that one.
     */
    private static String createCheckpointTable(Connection connection, DmsMigrationRun run) throws SQLException {
        String schema = controlSchema(run);
        String table = checkpointTable(run);
        if (run.settings().controlSchema() != null) {
            execute(connection, "CREATE SCHEMA IF NOT EXISTS " + PostgresWire.quoteIdentifier(schema));
        }
        execute(connection, "CREATE TABLE IF NOT EXISTS " + table + " (" + PostgresWire.quoteIdentifier("task_arn")
                + " VARCHAR(2048), " + PostgresWire.quoteIdentifier("checkpoint") + " VARCHAR(64))");
        Set<String> columns = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT column_name FROM"
                + " information_schema.columns WHERE table_schema = ? AND table_name = ?")) {
            statement.setString(1, schema);
            statement.setString(2, CHECKPOINT_TABLE);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    columns.add(rows.getString(1).toLowerCase(Locale.ROOT));
                }
            }
        }
        if (!columns.contains("task_arn") || !columns.contains("checkpoint")) {
            throw new IllegalStateException("The target table " + schema + "." + CHECKPOINT_TABLE
                    + " is not the one that keeps where replicated changes end: it lacks a task_arn or checkpoint"
                    + " column. Rename or drop it.");
        }
        return table;
    }

    private static void forget(Connection connection, String table, DmsMigrationRun run) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM " + table
                + " WHERE " + PostgresWire.quoteIdentifier("task_arn") + " = ?")) {
            statement.setString(1, run.taskArn());
            statement.executeUpdate();
        }
    }

    /** {@code base}, or {@code base} with a number after it when a column already has that name. */
    private static String unusedName(String base, Set<String> taken) {
        String name = base;
        for (int n = 2; taken.contains(name.toLowerCase(Locale.ROOT)); n++) {
            name = base + "_" + n;
        }
        taken.add(name.toLowerCase(Locale.ROOT));
        return name;
    }

    private static String qualified(TargetTable table) {
        return PostgresWire.quoteIdentifier(table.schema()) + "." + PostgresWire.quoteIdentifier(table.table());
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void rollback(Connection connection, Exception failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            failure.addSuppressed(rollbackError);
        }
    }
}
