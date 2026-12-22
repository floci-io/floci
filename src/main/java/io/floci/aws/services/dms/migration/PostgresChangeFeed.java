package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeFeed;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.NetChanges.Table;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.TableChange;
import io.floci.aws.services.rds.integration.PgOutputMessages;
import io.floci.aws.services.rds.integration.PgOutputMessages.Commit;
import io.floci.aws.services.rds.integration.PgOutputMessages.Message;
import io.floci.aws.services.rds.integration.PgOutputMessages.Value;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The changes of a PostgreSQL source on their way to Amazon Redshift: each call reads the changes of the whole
 * transactions the source's replication slot holds, applies their net effect to the target, and only then moves the
 * slot past them, so a run that fails or is stopped between the two applies the same transactions again.
 */
final class PostgresChangeFeed implements ChangeFeed {

    /** About how many changes one batch reads; a batch always ends on a transaction's commit. */
    static final int BATCH_CHANGES = 1000;

    private final DmsMigrationRun run;
    private final Map<TableName, ChangeTable> tables;
    private final ChangeSource.Opener sources;
    private final RedshiftChangeApplier applier;
    private final RedshiftTarget target;
    private final RedshiftEndpointOptions options;
    private final CdcStopPosition stop;
    private boolean commitStopReached;

    PostgresChangeFeed(DmsMigrationRun run, Map<TableName, ChangeTable> tables, ChangeSource.Opener sources,
                       RedshiftChangeApplier applier, RedshiftTarget target, RedshiftEndpointOptions options,
                       CdcStopPosition stop) {
        this.run = run;
        this.tables = tables;
        this.sources = sources;
        this.applier = applier;
        this.target = target;
        this.options = options;
        this.stop = stop;
    }

    @Override
    public ChangeStep applyNext() throws Exception {
        if (commitStopReached) {
            return ChangeStep.STOPPED_AT_COMMIT_TIME;
        }
        if (stop != null && !stop.commitTime() && !Instant.now().isBefore(stop.at())) {
            return ChangeStep.STOPPED_AT_SERVER_TIME;
        }
        try (ChangeSource source = sources.open()) {
            List<Message> messages = new ArrayList<>();
            Commit last = read(source, messages);
            if (last == null) {
                return commitStopReached ? ChangeStep.STOPPED_AT_COMMIT_TIME : ChangeStep.IDLE;
            }
            NetChanges net = new NetChanges(tables);
            messages.forEach(net::add);
            List<Table> changed = net.tables();
            List<TableChange> changes = new ArrayList<>(changed.size());
            for (Table table : changed) {
                changes.add(resolve(source, table));
            }
            if (!changes.isEmpty()) {
                applier.apply(run, target, options, changes);
            }
            source.advance(last.endLsn());
            for (Table table : changed) {
                run.tableChanges(table.table.name(), table.inserts, table.updates, table.deleted);
            }
            run.checkpoint(last.endLsn());
            return ChangeStep.APPLIED;
        }
    }

    @Override
    public void close() {
        // Each batch opens and closes its own connection to the source, so the feed holds nothing.
    }

    /**
     * Reads the slot's next transactions into {@code messages}, up to the last commit before the stop position.
     *
     * @return the last commit read, or {@code null} when there is none
     */
    private Commit read(ChangeSource source, List<Message> messages) throws SQLException {
        List<Message> transaction = new ArrayList<>();
        Commit last = null;
        for (byte[] data : source.peek(BATCH_CHANGES)) {
            Message message = PgOutputMessages.decode(data);
            transaction.add(message);
            if (message instanceof Commit commit) {
                if (stop != null && stop.commitTime() && commit.commitTime().isAfter(stop.at())) {
                    commitStopReached = true;
                    break;
                }
                messages.addAll(transaction);
                transaction.clear();
                last = commit;
            }
        }
        return last;
    }

    /** The table's net change with its values as the full load stages them, unchanged TOASTed values read back. */
    private TableChange resolve(ChangeSource source, Table table) throws SQLException {
        List<SourceColumn> columns = table.table.readColumns();
        List<List<String>> rows = new ArrayList<>(table.upserts.size());
        for (Map.Entry<List<String>, List<Value>> entry : table.upserts.entrySet()) {
            List<Value> values = entry.getValue();
            List<String> current = null;
            List<String> row = new ArrayList<>(values.size());
            for (int i = 0; i < values.size(); i++) {
                Value value = values.get(i);
                String text = value.text();
                if (value.kind() == Value.Kind.UNCHANGED) {
                    if (current == null) {
                        Optional<List<String>> read = source.currentRow(table.table, entry.getKey());
                        if (read.isEmpty()) {
                            row = null;
                            break;
                        }
                        current = read.get();
                    }
                    text = current.get(i);
                }
                row.add(PostgresChangeValues.staged(columns.get(i), text));
            }
            if (row != null) {
                rows.add(row);
            }
        }
        List<List<String>> deleted = new ArrayList<>(table.deletes.size());
        for (List<String> key : table.deletes) {
            deleted.add(stagedKey(table.table, key));
        }
        return new TableChange(table.table, table.truncated, rows, deleted);
    }

    private static List<String> stagedKey(ChangeTable table, List<String> key) {
        List<String> staged = new ArrayList<>(key.size());
        for (int i = 0; i < key.size(); i++) {
            staged.add(PostgresChangeValues.staged(table.readColumns().get(table.keyColumns().get(i)), key.get(i)));
        }
        return staged;
    }
}
