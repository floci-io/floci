package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeFeed;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.MySqlChangeSource.MySqlTransaction;
import io.floci.aws.services.dms.migration.MySqlChangeSource.RowEvent;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.ChangedRow;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.TableChange;

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The changes of a MySQL or MariaDB source on their way to Amazon Redshift: each call reads complete transactions
 * from the binary log, computes their net effect per table, applies them in one Redshift transaction through
 * {@link RedshiftChangeApplier}, and only then advances the checkpoint. A run that fails or stops between the two
 * resumes from the previous position and skips any transaction the target already recorded in {@code awsdms_txn_state}.
 */
final class MySqlChangeFeed implements ChangeFeed {

    static final int BATCH_CHANGES = 1000;
    private static final Duration POLL_WAIT = Duration.ofMillis(200);

    private final DmsMigrationRun run;
    private final Map<TableName, ChangeTable> tables;
    private final Map<TableName, MySqlTableLayout> layouts;
    private final MySqlChangeSource.Opener sources;
    private final RedshiftChangeApplier applier;
    private final RedshiftTarget target;
    private final RedshiftEndpointOptions options;
    private final CdcStopPosition stop;
    private final Instant startTime;
    private final int lobMaxSizeKb;

    private MySqlBinlogPosition currentPosition;
    private MySqlChangeSource source;
    private boolean stopReached;
    private String appliedThrough;
    private boolean appliedThroughRead;

    MySqlChangeFeed(DmsMigrationRun run, Map<TableName, ChangeTable> tables, Map<TableName, MySqlTableLayout> layouts,
                    MySqlChangeSource.Opener sources, RedshiftChangeApplier applier, RedshiftTarget target,
                    RedshiftEndpointOptions options, CdcStopPosition stop, MySqlBinlogPosition startPosition,
                    Instant startTime, int lobMaxSizeKb) {
        this.run = run;
        this.tables = tables;
        this.layouts = layouts;
        this.sources = sources;
        this.applier = applier;
        this.target = target;
        this.options = options;
        this.stop = stop;
        this.currentPosition = startPosition;
        this.startTime = startTime;
        this.lobMaxSizeKb = lobMaxSizeKb;
    }

    @Override
    public ChangeStep applyNext() throws Exception {
        if (stopReached && stop != null && stop.commitTime()) {
            return ChangeStep.STOPPED_AT_COMMIT_TIME;
        }
        if (stop != null && !stopReached && !stop.commitTime() && !Instant.now().isBefore(stop.at())) {
            stopReached = true;
        }
        try {
            ChangeStep step = applyBatch();
            if (step == ChangeStep.IDLE && stopReached) {
                return stopStep();
            }
            return step;
        } catch (Exception e) {
            closeSource();
            throw e;
        }
    }

    private ChangeStep stopStep() {
        return stop.commitTime() ? ChangeStep.STOPPED_AT_COMMIT_TIME : ChangeStep.STOPPED_AT_SERVER_TIME;
    }

    private ChangeStep applyBatch() throws Exception {
        if (source == null) {
            source = sources.open(currentPosition);
        }
        if (!appliedThroughRead) {
            appliedThrough = applier.appliedThrough(run, target, MySqlBinlogPosition::isBefore);
            appliedThroughRead = true;
        }
        List<MySqlTransaction> polled = source.pollTransactions(BATCH_CHANGES, POLL_WAIT);
        if (polled.isEmpty()) {
            return ChangeStep.IDLE;
        }
        List<MySqlTransaction> accepted = new ArrayList<>(polled.size());
        MySqlBinlogPosition skippedThrough = null;
        for (MySqlTransaction transaction : polled) {
            if (startTime != null && transaction.commitTime().isBefore(startTime)) {
                skippedThrough = transaction.endPosition();
                continue;
            }
            if (stop != null && (stop.commitTime() || stopReached) && transaction.commitTime().isAfter(stop.at())) {
                stopReached = true;
                break;
            }
            accepted.add(transaction);
        }
        if (accepted.isEmpty()) {
            if (skippedThrough != null) {
                currentPosition = skippedThrough;
                run.checkpoint(skippedThrough.format());
            }
            return ChangeStep.IDLE;
        }

        Map<TableName, NetTable> net = new LinkedHashMap<>();
        MySqlBinlogPosition lastPosition = accepted.getLast().endPosition();
        String lastEnd = lastPosition.format();
        for (MySqlTransaction transaction : accepted) {
            String txEnd = transaction.endPosition().format();
            boolean alreadyApplied = appliedThrough != null
                    && !MySqlBinlogPosition.isBefore(appliedThrough, txEnd);
            for (RowEvent event : transaction.events()) {
                ChangeTable changeTable = tables.get(event.table());
                if (changeTable == null) {
                    continue;
                }
                NetTable table = net.computeIfAbsent(event.table(), name -> new NetTable(changeTable));
                boolean count = shouldCount(event.table(), txEnd);
                applyEvent(table, event, count, alreadyApplied);
            }
        }

        Set<TableName> failed = run.erroredTables();
        List<NetTable> changed = net.values().stream()
                .filter(table -> !failed.contains(table.table.name()))
                .filter(table -> !table.isEmpty() || table.counted())
                .toList();
        List<TableChange> changes = new ArrayList<>(changed.size());
        for (NetTable table : changed) {
            if (!table.isEmpty()) {
                changes.add(toTableChange(table));
            }
        }
        if (!changes.isEmpty()) {
            applier.apply(run, target, options, changes, lastEnd);
            appliedThrough = lastEnd;
        }
        for (NetTable table : changed) {
            run.tableChanges(table.table.name(), table.inserts, table.updates, table.deleted, lastEnd);
        }
        currentPosition = lastPosition;
        run.checkpoint(lastEnd);
        if (changed.isEmpty()) {
            return stopReached ? stopStep() : ChangeStep.IDLE;
        }
        return ChangeStep.APPLIED;
    }

    @Override
    public void close() {
        closeSource();
    }

    private void closeSource() {
        if (source != null) {
            source.close();
            source = null;
        }
    }

    private boolean shouldCount(TableName table, String txEnd) {
        String countedThrough = run.changesCountedThrough(table);
        return countedThrough == null || MySqlBinlogPosition.isBefore(countedThrough, txEnd);
    }

    private void applyEvent(NetTable table, RowEvent event, boolean count, boolean alreadyApplied) {
        switch (event) {
            case RowEvent.Insert insert -> {
                if (count) {
                    table.inserts++;
                }
                if (!alreadyApplied) {
                    List<String> row = stagedRow(table, insert.row(), layoutOf(insert.table(), insert.layout()));
                    List<String> key = extractKey(table.table, row);
                    table.upsert(key, key, row);
                }
            }
            case RowEvent.Update update -> {
                if (count) {
                    table.updates++;
                }
                if (!alreadyApplied) {
                    MySqlTableLayout layout = layoutOf(update.table(), update.layout());
                    List<String> before = stagedRow(table, update.before(), layout);
                    List<String> after = stagedRow(table, update.after(), layout);
                    List<String> priorKey = extractKey(table.table, before);
                    List<String> newKey = extractKey(table.table, after);
                    table.upsert(newKey, priorKey, after);
                }
            }
            case RowEvent.Delete delete -> {
                if (count) {
                    table.deleted++;
                }
                if (!alreadyApplied) {
                    List<String> before = stagedRow(table, delete.before(), layoutOf(delete.table(), delete.layout()));
                    table.delete(extractKey(table.table, before));
                }
            }
            case RowEvent.Truncate ignored -> {
                if (!alreadyApplied) {
                    table.truncated = true;
                    table.upserts.clear();
                    table.priorKeys.clear();
                    table.deletes.clear();
                }
            }
        }
    }

    private MySqlTableLayout layoutOf(TableName table, MySqlTableLayout eventLayout) {
        return eventLayout != null ? eventLayout : layouts.get(table);
    }

    /**
     * The row as the full load stages it. A column the task replicates that the source table no longer has fails the
     * task: its value would otherwise silently become NULL in the target.
     */
    private List<String> stagedRow(NetTable table, Map<String, Serializable> raw, MySqlTableLayout layout) {
        List<SourceColumn> columns = table.table.readColumns();
        List<String> row = new ArrayList<>(columns.size());
        for (SourceColumn column : columns) {
            if (layout != null && !layout.hasColumn(column.name())) {
                throw new IllegalStateException("Column " + column.name() + " of source table "
                        + table.table.name().schema() + "." + table.table.name().table()
                        + ", which the task replicates, is no longer on the source. Start the task with reload-target.");
            }
            Serializable value = raw.get(column.name());
            row.add(MySqlChangeValues.staged(column, value, layout, lobMaxSizeKb));
        }
        return row;
    }

    private static List<String> extractKey(ChangeTable table, List<String> row) {
        List<String> key = new ArrayList<>(table.keyColumns().size());
        for (int place : table.keyColumns()) {
            String value = row.get(place);
            if (value == null) {
                throw new IllegalStateException("A change of " + table.name().schema() + "." + table.name().table()
                        + " does not carry the value of its key column "
                        + table.readColumns().get(place).name() + ".");
            }
            key.add(value);
        }
        return key;
    }

    private static TableChange toTableChange(NetTable table) {
        List<ChangedRow> rows = new ArrayList<>(table.upserts.size());
        for (Map.Entry<List<String>, List<String>> entry : table.upserts.entrySet()) {
            rows.add(new ChangedRow(entry.getValue(), Set.of(), table.priorKeys.get(entry.getKey())));
        }
        return new TableChange(table.table, table.truncated, rows, new ArrayList<>(table.deletes));
    }

    private static final class NetTable {
        final ChangeTable table;
        boolean truncated;
        final Map<List<String>, List<String>> upserts = new LinkedHashMap<>();
        final Map<List<String>, List<String>> priorKeys = new HashMap<>();
        final Set<List<String>> deletes = new LinkedHashSet<>();
        long inserts;
        long updates;
        long deleted;

        NetTable(ChangeTable table) {
            this.table = table;
        }

        boolean isEmpty() {
            return !truncated && upserts.isEmpty() && deletes.isEmpty();
        }

        boolean counted() {
            return inserts + updates + deleted > 0;
        }

        void upsert(List<String> key, List<String> priorKey, List<String> row) {
            List<String> origin = priorKeys.getOrDefault(priorKey, priorKey);
            if (!priorKey.equals(key)) {
                delete(priorKey);
            }
            deletes.remove(key);
            upserts.put(key, row);
            priorKeys.put(key, origin);
        }

        void delete(List<String> key) {
            upserts.remove(key);
            priorKeys.remove(key);
            deletes.add(key);
        }
    }
}
