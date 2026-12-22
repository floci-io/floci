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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Applies the net changes of a batch of source transactions to Amazon Redshift tables the full load created. Each
 * table's changed rows are staged as CSV in S3 and loaded with {@code COPY} into a work table; then, in one
 * transaction over every table of the batch, the target rows with a changed key are deleted, the deleted keys are
 * deleted, and the work tables' rows are inserted. Applying a batch again therefore leaves the same rows.
 */
@ApplicationScoped
public class RedshiftChangeApplier {

    /** The net change of one table, its values already in the text the full load stages. */
    record TableChange(ChangeTable table, boolean truncated, List<List<String>> rows, List<List<String>> deletedKeys) {
    }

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
    private record Staged(TableChange change, TargetTable work, List<String> keys) {
    }

    void apply(DmsMigrationRun run, RedshiftTarget target, RedshiftEndpointOptions options,
               List<TableChange> changes) throws Exception {
        List<Staged> staged = new ArrayList<>();
        try (Connection connection = tableLoader.openConnection(target)) {
            try {
                String runId = UUID.randomUUID().toString();
                for (TableChange change : changes) {
                    if (!change.rows().isEmpty()) {
                        stage(run, connection, runId, change, options, staged);
                    }
                }
                connection.setAutoCommit(false);
                try {
                    for (TableChange change : changes) {
                        Staged work = staged.stream().filter(s -> s.change() == change).findFirst().orElse(null);
                        applyTable(connection, change, work);
                    }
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
    }

    private void stage(DmsMigrationRun run, Connection connection, String runId, TableChange change,
                       RedshiftEndpointOptions options, List<Staged> staged)
            throws SQLException, IOException, StageCancelledException {
        ChangeTable table = change.table();
        TargetTable target = table.plan().target();
        TargetTable work = new TargetTable(target.schema(), "dms_cdc_" + runId.replace("-", "") + "_"
                + Integer.toHexString(target.table().hashCode()), target.columns().stream()
                .filter(column -> column.sourceName() != null)
                .map(column -> new TargetColumn(column.sourceName(), column.name(), column.type(), column.nullable(),
                        column.primaryKeyPosition(), null))
                .toList(), null);
        try (Statement statement = connection.createStatement()) {
            statement.execute(RedshiftTableLoader.createTableSql(qualified(work), false, work, run.settings(),
                    options));
        }
        Staged entry = new Staged(change, work, new ArrayList<>());
        staged.add(entry);
        StagedTable csv = stager.stage(run.accountId(), run.region(), run.taskArn(), runId, table.plan().read(),
                options, out -> writeRows(out, change.rows()), run::stopRequested);
        entry.keys().addAll(csv.keys());
        tableLoader.copyFiles(connection, run.accountId(), run.taskArn(), work, csv.keys(), options,
                run::stopRequested);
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

    private static long writeRows(OutputStream out, List<List<String>> rows) throws IOException {
        for (List<String> row : rows) {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) {
                    line.append(',');
                }
                String value = row.get(i);
                if (value != null) {
                    line.append('"').append(value.replace("\"", "\"\"")).append('"');
                }
            }
            out.write(line.append('\n').toString().getBytes(StandardCharsets.UTF_8));
        }
        return rows.size();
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
