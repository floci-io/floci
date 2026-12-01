package io.floci.aws.services.rds.integration;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.services.rds.integration.PgOutputMessages.Begin;
import io.floci.aws.services.rds.integration.PgOutputMessages.Commit;
import io.floci.aws.services.rds.integration.PgOutputMessages.Delete;
import io.floci.aws.services.rds.integration.PgOutputMessages.Insert;
import io.floci.aws.services.rds.integration.PgOutputMessages.Message;
import io.floci.aws.services.rds.integration.PgOutputMessages.Relation;
import io.floci.aws.services.rds.integration.PgOutputMessages.Truncate;
import io.floci.aws.services.rds.integration.PgOutputMessages.Tuple;
import io.floci.aws.services.rds.integration.PgOutputMessages.Update;
import io.floci.aws.services.rds.integration.PgOutputMessages.Value;
import io.floci.aws.services.rds.integration.PostgresRedshiftTypes.MappedColumn;
import io.floci.aws.services.rds.integration.RdsIntegrationSource.Change;
import io.floci.aws.services.rds.integration.RdsIntegrationSource.Source;
import io.floci.aws.services.rds.integration.RdsIntegrationSource.SourceTable;
import io.floci.aws.services.rds.integration.RdsIntegrationSource.StagedChanges;
import io.floci.aws.services.rds.model.Integration;
import io.floci.aws.services.redshiftdata.RedshiftZeroEtlWriter;
import io.floci.aws.services.redshiftdata.RedshiftZeroEtlWriter.ColumnValue;
import io.floci.aws.services.redshiftdata.RedshiftZeroEtlWriter.ReplicatedTable;
import io.floci.aws.services.redshiftdata.RedshiftZeroEtlWriter.RowChange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Replicates the changes made to the source of an RDS zero-ETL integration after its initial load: the inserts,
 * updates, deletes and truncates of the tables the load copied reach the destination database on the target.
 *
 * <p>Each loaded destination is followed by one background loop that reads its replication slot, applies the
 * changes of whole transactions to the target in one transaction, and only then advances the slot. The slot keeps
 * its position on the source, so a restart resumes from the first change not yet applied, and changes applied
 * again after a failure leave the same rows. Deleting the integration stops the loop, which drops the slot and the
 * publication from the source.
 */
@ApplicationScoped
public class RdsIntegrationReplicator implements Resettable {

    private static final Logger LOG = Logger.getLogger(RdsIntegrationReplicator.class);

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    static final Duration MAX_IDLE_INTERVAL = Duration.ofSeconds(15);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
    /** About how many changes one batch reads; a batch always ends on a transaction's commit. */
    static final int BATCH_CHANGES = 1000;

    private final RdsIntegrationService integrations;
    private final RdsIntegrationSource sources;
    private final RedshiftZeroEtlWriter writer;
    private final boolean mock;
    private final Executor workers;
    private final Duration pollInterval;
    private final Duration retryDelay;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, ReentrantLock> destinationLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Thread>> destinationThreads = new ConcurrentHashMap<>();
    /** Bumped by a reset, so a loop started before it stops. */
    private final AtomicLong generation = new AtomicLong();

    @Inject
    public RdsIntegrationReplicator(RdsIntegrationService integrations, RdsIntegrationSource sources,
                                    RedshiftZeroEtlWriter writer, EmulatorConfig config) {
        this(integrations, sources, writer, config.services().rds().mock(),
                task -> Thread.ofVirtual().name("rds-integration-replication").start(task), POLL_INTERVAL,
                RETRY_DELAY);
    }

    RdsIntegrationReplicator(RdsIntegrationService integrations, RdsIntegrationSource sources,
                             RedshiftZeroEtlWriter writer, boolean mock, Executor workers, Duration pollInterval,
                             Duration retryDelay) {
        this.integrations = integrations;
        this.sources = sources;
        this.writer = writer;
        this.mock = mock;
        this.workers = workers;
        this.pollInterval = pollInterval;
        this.retryDelay = retryDelay;
    }

    /** What one poll of a destination's slot did. */
    enum Poll { APPLIED, IDLE, RETRY, STOPPED }

    /** One destination being replicated, and what it learnt of its source. */
    static final class Replication {
        final Integration integration;
        final String sourceDatabase;
        final String databaseName;
        final String loadId;
        final String name;
        /** The tables replicated, by schema and name; read from the source's catalog when the loop starts. */
        Map<String, ReplicatedSourceTable> tables;
        /** Commit LSN applied to the target whose slot advance has not yet succeeded. */
        String pendingAdvanceLsn;

        Replication(Integration integration, String sourceDatabase, String databaseName, String loadId) {
            this.integration = integration;
            this.sourceDatabase = sourceDatabase;
            this.databaseName = databaseName;
            this.loadId = loadId;
            this.name = RdsIntegrationSource.replicationName(integration, sourceDatabase);
        }
    }

    /** A replicated table: the target table and how each of its columns' values is converted, by column name. */
    record ReplicatedSourceTable(ReplicatedTable target, Map<String, MappedColumn> columns) {}

    /**
     * Reads the current text of some columns of the source row under a primary key, or nothing when no row has
     * that key.
     */
    @FunctionalInterface
    interface CurrentValues {
        Optional<Map<String, String>> read(ReplicatedSourceTable table, Map<String, String> keys,
                                           List<String> columns);
    }

    /**
     * Starts replicating {@code sourceDatabase} of the integration into {@code databaseName} for load
     * {@code loadId} in the background.
     */
    public void start(Integration integration, String sourceDatabase, String databaseName, String loadId) {
        if (mock) {
            return;
        }
        String key = integration.getIntegrationArn() + "\u0000" + sourceDatabase + "\u0000" + databaseName
                + "\u0000" + loadId;
        if (!running.add(key)) {
            return;
        }
        long startedIn = generation.get();
        String destKey = destinationKey(integration, sourceDatabase);
        Replication replication = new Replication(integration, sourceDatabase, databaseName, loadId);
        workers.execute(() -> {
            Thread current = Thread.currentThread();
            Set<Thread> threads = destinationThreads.computeIfAbsent(destKey,
                    ignored -> ConcurrentHashMap.newKeySet());
            threads.add(current);
            try {
                RequestScopes.runAs(integration.getAccountId(), integration.getRegion(),
                        () -> run(replication, startedIn));
            } finally {
                threads.remove(current);
                if (threads.isEmpty()) {
                    destinationThreads.remove(destKey, threads);
                }
                running.remove(key);
            }
        });
    }

    /**
     * Interrupts any running replication loop for {@code sourceDatabase} and waits until any in-flight target
     * write or slot advance finishes, so a replacement load cannot be overwritten by an older worker.
     */
    void drain(Integration integration, String sourceDatabase) {
        String destKey = destinationKey(integration, sourceDatabase);
        Set<Thread> threads = destinationThreads.get(destKey);
        if (threads != null) {
            for (Thread thread : threads) {
                thread.interrupt();
            }
        }
        ReentrantLock lock = destinationLock(integration, sourceDatabase);
        lock.lock();
        try {
            // Wait for any in-flight write or advance to finish.
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock destinationLock(Integration integration, String sourceDatabase) {
        return destinationLocks.computeIfAbsent(destinationKey(integration, sourceDatabase),
                ignored -> new ReentrantLock());
    }

    private static String destinationKey(Integration integration, String sourceDatabase) {
        return integration.getIntegrationArn() + "\u0000" + sourceDatabase;
    }

    /** Starts again the replication of each loaded destination, which a restart stopped. */
    public void resumeReplication() {
        for (Integration integration : integrations.integrationsWithLoadedDestinations()) {
            for (Integration.Destination destination : integration.getDestinations()) {
                if (Integration.Destination.STATE_SYNCED.equals(destination.getState())) {
                    start(integration, destination.getSourceDatabase(), destination.getDatabaseName(),
                            destination.getLoadId());
                }
            }
        }
    }

    private void run(Replication replication, long startedIn) {
        LOG.infov("Integration {0} replicates {1} into {2}", replication.integration.getIntegrationArn(),
                replication.sourceDatabase, replication.databaseName);
        Duration idleWait = pollInterval;
        while (generation.get() == startedIn) {
            Poll result = poll(replication);
            Duration wait = switch (result) {
                case APPLIED -> {
                    idleWait = pollInterval;
                    yield Duration.ZERO;
                }
                case IDLE -> {
                    Duration current = idleWait;
                    idleWait = nextIdleWait(idleWait, MAX_IDLE_INTERVAL);
                    yield current;
                }
                case RETRY -> {
                    idleWait = pollInterval;
                    yield retryDelay;
                }
                case STOPPED -> null;
            };
            if (wait == null) {
                return;
            }
            if (!wait.isZero()) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    static Duration nextIdleWait(Duration current, Duration max) {
        if (current.isZero() || current.isNegative() || current.compareTo(max) >= 0) {
            return current;
        }
        Duration doubled = current.multipliedBy(2);
        return doubled.compareTo(max) > 0 ? max : doubled;
    }

    /** Reads one batch of the slot's changes and applies it to the target. */
    Poll poll(Replication replication) {
        Integration integration = replication.integration;
        if (!integrations.isReplicating(integration, replication.sourceDatabase, replication.databaseName,
                replication.loadId)) {
            if (!integrations.exists(integration)) {
                release(replication);
            }
            return Poll.STOPPED;
        }
        Source source = null;
        if (replication.pendingAdvanceLsn != null) {
            try {
                source = sources.source(integration);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Integration {0} could not reach the source of {1}; trying again",
                        integration.getIntegrationArn(), replication.sourceDatabase);
                return Poll.RETRY;
            }
            return advancePending(replication, source);
        }
        StagedChanges changes;
        try {
            source = sources.source(integration);
            if (replication.tables == null) {
                if (!sources.slotExists(source, replication.sourceDatabase, replication.name)) {
                    LOG.warnv("Integration {0} does not replicate {1} into {2}: the source has no replication slot {3}."
                                    + " Turn on rds.logical_replication and create the database again to load it"
                                    + " and replicate it.", integration.getIntegrationArn(), replication.sourceDatabase,
                            replication.databaseName, replication.name);
                    return Poll.STOPPED;
                }
                replication.tables = replicatedTables(source, integration, replication.sourceDatabase);
            }
            changes = sources.peekChanges(source, replication.sourceDatabase, replication.name, BATCH_CHANGES);
        } catch (RdsIntegrationSource.RowUnreadableException e) {
            fail(replication, source, "could not read the source's changes: " + e.getMessage());
            return Poll.STOPPED;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Integration {0} could not read the changes of {1}; trying again",
                    integration.getIntegrationArn(), replication.sourceDatabase);
            return Poll.RETRY;
        }
        String[] lastCommitLsn = new String[1];
        try (StagedChanges staged = changes) {
            if (staged.isEmpty()) {
                return Poll.IDLE;
            }
            ReentrantLock lock = destinationLock(integration, replication.sourceDatabase);
            lock.lock();
            try {
                if (!integrations.isReplicating(integration, replication.sourceDatabase, replication.databaseName,
                        replication.loadId)) {
                    if (!integrations.exists(integration)) {
                        release(replication);
                    }
                    return Poll.STOPPED;
                }
                CurrentValues current = currentValues(replication, source);
                writer.applyRowChanges(integration.getAccountId(), integration.getTargetArn(),
                        replication.databaseName,
                        sink -> lastCommitLsn[0] = translate(replication, staged, current, sink));
                if (lastCommitLsn[0] == null) {
                    // A peek does not consume the slot, so returning APPLIED would re-peek the same batch in a tight
                    // loop.
                    LOG.warnv("Integration {0} read changes of {1} that hold no committed transaction; trying again",
                            integration.getIntegrationArn(), replication.sourceDatabase);
                    return Poll.RETRY;
                }
                replication.pendingAdvanceLsn = lastCommitLsn[0];
                if (!integrations.isReplicating(integration, replication.sourceDatabase, replication.databaseName,
                        replication.loadId)) {
                    return Poll.STOPPED;
                }
                return advanceCommitted(replication, source);
            } finally {
                lock.unlock();
            }
        } catch (TranslationException e) {
            fail(replication, source, "could not read the source's changes: " + e.getMessage());
            return Poll.STOPPED;
        } catch (SourceReadException e) {
            LOG.warnv(e, "Integration {0} could not read rows of {1} on the source; trying again",
                    integration.getIntegrationArn(), replication.sourceDatabase);
            return Poll.RETRY;
        } catch (RedshiftZeroEtlWriter.TargetUnavailableException e) {
            LOG.warnv(e, "Integration {0} could not reach {1} on the target; trying again",
                    integration.getIntegrationArn(), replication.databaseName);
            return Poll.RETRY;
        } catch (RuntimeException e) {
            fail(replication, source, message(e));
            return Poll.STOPPED;
        }
    }

    /**
     * Reads source rows for {@link #translate}; a failure is a {@link SourceReadException}, so the batch is tried
     * again rather than failing the destination, except a row no attempt can read, which fails it.
     */
    private CurrentValues currentValues(Replication replication, Source source) {
        return (table, keys, columns) -> {
            try {
                return sources.currentValues(source, replication.sourceDatabase, table.target().schema(),
                        table.target().table(), keys, columns);
            } catch (RdsIntegrationSource.RowUnreadableException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new SourceReadException(message(e), e);
            }
        };
    }

    private Poll advancePending(Replication replication, Source source) {
        Integration integration = replication.integration;
        ReentrantLock lock = destinationLock(integration, replication.sourceDatabase);
        lock.lock();
        try {
            if (!integrations.isReplicating(integration, replication.sourceDatabase, replication.databaseName,
                    replication.loadId)) {
                if (!integrations.exists(integration)) {
                    release(replication);
                }
                return Poll.STOPPED;
            }
            return advanceCommitted(replication, source);
        } finally {
            lock.unlock();
        }
    }

    private Poll advanceCommitted(Replication replication, Source source) {
        try {
            sources.advance(source, replication.sourceDatabase, replication.name, replication.pendingAdvanceLsn);
            replication.pendingAdvanceLsn = null;
            return Poll.APPLIED;
        } catch (RuntimeException e) {
            // The batch is already committed on the target; retry advancing the slot directly without replaying.
            LOG.warnv(e, "Integration {0} could not advance replication slot {1}; trying again",
                    replication.integration.getIntegrationArn(), replication.name);
            return Poll.RETRY;
        }
    }

    private void fail(Replication replication, Source source, String failure) {
        if (integrations.isReplicating(replication.integration, replication.sourceDatabase, replication.databaseName,
                replication.loadId) || !integrations.exists(replication.integration)) {
            try {
                sources.dropReplication(source, replication.sourceDatabase, replication.name);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Integration {0} could not drop replication slot {1} from the source",
                        replication.integration.getIntegrationArn(), replication.name);
            }
        }
        integrations.failReplication(replication.integration, replication.sourceDatabase, replication.databaseName,
                replication.loadId, failure);
    }

    /** Drops the slot and the publication of a deleted integration from its source. */
    private void release(Replication replication) {
        try {
            sources.dropReplication(sources.source(replication.integration), replication.sourceDatabase,
                    replication.name);
            LOG.infov("Integration {0} was deleted: dropped replication slot {1} from the source",
                    replication.integration.getIntegrationArn(), replication.name);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Integration {0} was deleted but replication slot {1} could not be dropped from the source",
                    replication.integration.getIntegrationArn(), replication.name);
        }
    }

    /** The tables the initial load copies, and so the ones replicated: the same rules give the same tables. */
    private Map<String, ReplicatedSourceTable> replicatedTables(Source source, Integration integration,
                                                                String sourceDatabase) {
        IntegrationDataFilter filter = IntegrationDataFilter.parsePostgres(integration.getDataFilter());
        Map<String, ReplicatedSourceTable> tables = new HashMap<>();
        for (SourceTable table : sources.catalog(source, sourceDatabase)) {
            Optional<List<MappedColumn>> columns = RdsIntegrationSource.mappedColumns(table);
            if (!filter.includes(sourceDatabase, table.schema(), table.table()) || table.primaryKey().isEmpty()
                    || columns.isEmpty()) {
                continue;
            }
            tables.put(tableKey(table.schema(), table.table()), replicatedTable(table, columns.get()));
        }
        return tables;
    }

    static ReplicatedSourceTable replicatedTable(SourceTable table, List<MappedColumn> columns) {
        List<ReplicatedTable.Column> targetColumns = new ArrayList<>();
        Map<String, MappedColumn> byName = new LinkedHashMap<>();
        for (MappedColumn column : columns) {
            targetColumns.add(new ReplicatedTable.Column(column.name(), column.redshiftType()));
            byName.put(column.name(), column);
        }
        return new ReplicatedSourceTable(
                new ReplicatedTable(table.schema(), table.table(), targetColumns, table.primaryKey()), byName);
    }

    private static String tableKey(String schema, String table) {
        return schema + "\u0000" + table;
    }

    /**
     * Streams the slot's messages into row changes as they are read from {@code changes}, returning the end LSN of
     * the last transaction so the slot advances once they apply. An insert is an upsert, so a row the initial load
     * already copied is written over rather than refused. An update is an upsert of the new row, after a delete of
     * the old key when the key changed.
     *
     * <p>Every change names a whole row or a key, so applying the slot's changes over rows the initial load copied
     * after the slot started converges on the source's rows. An update from which PostgreSQL left an unchanged
     * TOASTed value out is made whole from {@code current}: the source row now under the update's key. When a later
     * change touched that row, the value read may be newer than the update, but that later change is in the slot
     * and is applied after it.
     */
    static String translate(Replication replication, StagedChanges changes, CurrentValues current,
                            Consumer<RowChange> sink) {
        Map<Integer, Relation> relations = new HashMap<>();
        String lastCommitLsn = null;
        boolean inTransaction = false;
        while (true) {
            Change change = translationStep(changes::next);
            if (change == null) {
                break;
            }
            Message message = translationStep(() -> PgOutputMessages.decode(change.data()));
            if (message instanceof Begin) {
                inTransaction = true;
            } else if (message instanceof Relation relation) {
                relations.put(relation.relationId(), relation);
            } else if (message instanceof Commit commit) {
                inTransaction = false;
                lastCommitLsn = commit.endLsn();
            } else {
                for (RowChange rowChange : translationStep(
                        () -> translateMessage(replication, relations, current, message))) {
                    sink.accept(rowChange);
                }
            }
        }
        if (inTransaction) {
            throw new TranslationException("The source's changes ended before committing a transaction", null);
        }
        return lastCommitLsn;
    }

    private static List<RowChange> translateMessage(Replication replication, Map<Integer, Relation> relations,
                                                    CurrentValues current, Message message) {
        return switch (message) {
            case Insert insert -> table(replication, relations, insert.relationId())
                    .map(table -> List.of(upsert(table, row(relations.get(insert.relationId()), insert.row()))))
                    .orElse(List.of());
            case Update update -> table(replication, relations, update.relationId())
                    .map(table -> update(table, relations.get(update.relationId()), update, current))
                    .orElse(List.of());
            case Delete delete -> table(replication, relations, delete.relationId())
                    .map(table -> List.of(new RowChange(RowChange.Kind.DELETE, table.target(), List.of(),
                            keys(table, row(relations.get(delete.relationId()), delete.oldRow())))))
                    .orElse(List.of());
            case Truncate truncate -> {
                List<RowChange> result = new ArrayList<>();
                for (int relationId : truncate.relationIds()) {
                    table(replication, relations, relationId).ifPresent(table -> result.add(
                            new RowChange(RowChange.Kind.TRUNCATE, table.target(), List.of(), List.of())));
                }
                yield result;
            }
            default -> List.of();
        };
    }

    private static <T> T translationStep(Supplier<T> step) {
        try {
            return step.get();
        } catch (SourceReadException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TranslationException(message(e), e);
        }
    }

    private static final class TranslationException extends RuntimeException {
        private TranslationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The source could not be read while translating a batch, which is tried again. */
    private static final class SourceReadException extends RuntimeException {
        private SourceReadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static Optional<ReplicatedSourceTable> table(Replication replication, Map<Integer, Relation> relations,
                                                         int relationId) {
        Relation relation = relations.get(relationId);
        if (relation == null) {
            throw new IllegalStateException("A change names relation " + relationId + " before describing it");
        }
        return Optional.ofNullable(replication.tables.get(tableKey(relation.schema(), relation.table())));
    }

    private static List<RowChange> update(ReplicatedSourceTable table, Relation relation, Update update,
                                          CurrentValues current) {
        Map<String, Value> row = row(relation, update.row());
        Map<String, Value> oldRow = update.oldRow() != null ? row(relation, update.oldRow()) : null;
        if (oldRow != null) {
            // Under REPLICA IDENTITY FULL, which a customer may set, the old row carries the values the new one
            // leaves out. An old key alone gives NULL for every other column, and a value left out is never NULL.
            row.replaceAll((column, value) -> {
                Value prior = oldRow.get(column);
                return value.kind() == Value.Kind.UNCHANGED && prior != null && prior.kind() == Value.Kind.TEXT
                        ? prior : value;
            });
        }
        List<ColumnValue> newKeys = keys(table, row);
        List<RowChange> changes = new ArrayList<>();
        if (oldRow != null) {
            List<ColumnValue> oldKeys = keys(table, oldRow);
            if (!sameKeyValues(oldKeys, newKeys)) {
                changes.add(new RowChange(RowChange.Kind.DELETE, table.target(), List.of(), oldKeys));
            }
        }
        List<String> unchanged = new ArrayList<>();
        row.forEach((column, value) -> {
            if (value.kind() == Value.Kind.UNCHANGED && table.columns().containsKey(column)) {
                unchanged.add(column);
            }
        });
        if (!unchanged.isEmpty()) {
            Map<String, String> keys = new LinkedHashMap<>();
            for (ColumnValue key : newKeys) {
                keys.put(key.column(), key.text());
            }
            Optional<Map<String, String>> values = current.read(table, keys, unchanged);
            if (values.isEmpty()) {
                // The row has left this key since; the change that moved or deleted it is in the slot.
                return changes;
            }
            values.get().forEach((column, text) -> row.put(column,
                    text == null ? Value.NULL : new Value(Value.Kind.TEXT, text)));
        }
        changes.add(upsert(table, row));
        return changes;
    }

    private static boolean sameKeyValues(List<ColumnValue> first, List<ColumnValue> second) {
        if (first.size() != second.size()) {
            return false;
        }
        for (int i = 0; i < first.size(); i++) {
            if (!Objects.equals(first.get(i).column(), second.get(i).column())
                    || !Objects.equals(first.get(i).text(), second.get(i).text())) {
                return false;
            }
        }
        return true;
    }

    private static RowChange upsert(ReplicatedSourceTable table, Map<String, Value> row) {
        return new RowChange(RowChange.Kind.UPSERT, table.target(), values(table, row), List.of());
    }

    /** A tuple's values by column name. */
    private static Map<String, Value> row(Relation relation, Tuple tuple) {
        Map<String, Value> row = new LinkedHashMap<>();
        List<String> columns = relation.columns();
        for (int i = 0; i < columns.size() && i < tuple.values().size(); i++) {
            row.put(columns.get(i), tuple.values().get(i));
        }
        return row;
    }

    /** The row's values of the replicated columns, leaving out those the target lacks. */
    private static List<ColumnValue> values(ReplicatedSourceTable table, Map<String, Value> row) {
        List<ColumnValue> values = new ArrayList<>();
        for (Map.Entry<String, Value> entry : row.entrySet()) {
            MappedColumn column = table.columns().get(entry.getKey());
            if (column != null) {
                values.add(new ColumnValue(column.name(), column.valueExpression(), entry.getValue().text()));
            }
        }
        return values;
    }

    private static List<ColumnValue> keys(ReplicatedSourceTable table, Map<String, Value> row) {
        List<ColumnValue> keys = new ArrayList<>();
        for (String key : table.target().primaryKey()) {
            Value value = row.get(key);
            if (value == null || value.kind() != Value.Kind.TEXT) {
                throw new IllegalStateException("A change to " + table.target().schema() + "."
                        + table.target().table() + " does not carry its primary key column " + key);
            }
            MappedColumn column = table.columns().get(key);
            keys.add(new ColumnValue(key, column.valueExpression(), value.text()));
        }
        return keys;
    }

    private static String message(RuntimeException e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    @Override
    public void clear() {
        generation.incrementAndGet();
        for (Set<Thread> threads : destinationThreads.values()) {
            for (Thread thread : threads) {
                thread.interrupt();
            }
        }
        destinationThreads.clear();
        destinationLocks.clear();
    }
}
