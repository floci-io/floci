package io.floci.aws.services.dms;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dms.migration.DmsMigrationRun;
import io.floci.aws.services.dms.migration.DmsMigrationWorker;
import io.floci.aws.services.dms.migration.TableMappings;
import io.floci.aws.services.dms.migration.TaskSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runs replication tasks in the background through the {@link DmsMigrationWorker} that supports their endpoints, and
 * reports each change of state to a {@link Journal}, which {@link DmsService} keeps. The runner holds no task state of
 * its own beyond the runs in progress, so a task's status and statistics always come from storage.
 */
@ApplicationScoped
public class DmsTaskRunner {

    private static final Logger LOG = Logger.getLogger(DmsTaskRunner.class);

    static final String BEFORE_LOAD = "Before load";
    static final String FULL_LOAD = "Full load";
    static final String TABLE_COMPLETED = "Table completed";
    static final String TABLE_CANCELLED = "Table cancelled";
    static final String TABLE_ERROR = "Table error";
    static final String TABLE_RELOADING = "Table is being reloaded";

    /** How a run ended. */
    enum Outcome {
        /** A full-load task loaded every table it selected: {@code stopped}, {@code FULL_LOAD_ONLY_FINISHED}. */
        FULL_LOAD_FINISHED,
        /** The full load of a task that also replicates changes is done; the task stays {@code running}. */
        CHANGES_PENDING,
        /** The task was asked to stop: {@code stopped}, {@code NORMAL}. */
        STOPPED,
        /** The task cannot go on: {@code failed}, {@code FATAL_ERROR}. */
        FAILED
    }

    /**
     * Where a run records its progress, under the account and Region of its task. Each call checks {@code current}
     * under the lock its write takes and records nothing once it is {@code false}, so a run a reset cancelled cannot
     * write to the task, or to a task created after the reset under the same identifier.
     */
    interface Journal {

        /** The run has begun: the task goes from {@code starting} to {@code running}. */
        void running(Submission run, BooleanSupplier current);

        /**
         * The statistics of one table, which the run has just selected or moved to another state. The journal
         * takes them from {@code table} under the lock {@code ReloadTables} holds, so a reload it accepted
         * before the write still shows.
         */
        void table(Submission run, BooleanSupplier current, Supplier<ObjectNode> table);

        /**
         * The run is over; {@code failure} is the reason for {@link Outcome#FAILED}, else {@code null}. The journal
         * calls {@code release} while it records the outcome, under the lock {@code StopReplicationTask} takes, so a
         * stop either reaches the run before its outcome is recorded or finds no run in progress.
         */
        void finished(Submission run, BooleanSupplier current, Outcome outcome, String failure, Runnable release);
    }

    /**
     * What a run needs from the task, read when it starts.
     *
     * @param sourcePassword the source endpoint's {@code Password}, or {@code null}
     * @param targetPassword the target endpoint's {@code Password}, or {@code null}
     * @param previousTables the statistics of an earlier run, which a resumed run carries on from; empty when the
     *                       run starts afresh
     * @param reloadTables   the tables {@code ReloadTables} asked to load again, which are all a run given some loads;
     *                       empty for a run that loads the task's tables
     */
    record Submission(String accountId, String region, String key, String taskArn, String migrationType,
                      ObjectNode sourceEndpoint, ObjectNode targetEndpoint, String sourcePassword,
                      String targetPassword, String tableMappings, String taskSettings,
                      List<ObjectNode> previousTables, Set<DmsMigrationRun.TableName> reloadTables) {

        /** Leaves out the endpoint passwords, which no log may carry. */
        @Override
        public String toString() {
            return "Submission[taskArn=" + taskArn + ", migrationType=" + migrationType + "]";
        }
    }

    private final Supplier<List<DmsMigrationWorker>> workers;
    private final Executor executor;
    private final Map<String, ActiveRun> active = new ConcurrentHashMap<>();
    /** Bumped by a reset, so a run started before it records nothing more. */
    private final AtomicLong generation = new AtomicLong();

    @Inject
    public DmsTaskRunner(@Any Instance<DmsMigrationWorker> workers) {
        this(() -> workers.stream().toList(), task -> Thread.ofVirtual().name("dms-task").start(task));
    }

    DmsTaskRunner(Supplier<List<DmsMigrationWorker>> workers, Executor executor) {
        this.workers = workers;
        this.executor = executor;
    }

    /** The worker that moves data from {@code sourceEngine} to {@code targetEngine}, if any. */
    public Optional<DmsMigrationWorker> workerFor(String sourceEngine, String targetEngine) {
        if (sourceEngine == null || targetEngine == null) {
            return Optional.empty();
        }
        return workers.get().stream().filter(worker -> worker.supports(sourceEngine, targetEngine)).findFirst();
    }

    /** Starts a run of the task in the background. The task must have no run in progress. */
    void submit(Submission submission, DmsMigrationWorker worker, Journal journal) {
        ActiveRun run = new ActiveRun(submission, worker, journal, generation.get());
        if (active.putIfAbsent(submission.taskArn(), run) != null) {
            throw new IllegalStateException("Replication task " + submission.taskArn() + " is already running.");
        }
        executor.execute(() -> RequestScopes.runAs(submission.accountId(), submission.region(), run::execute));
    }

    /** Asks the run of the task to stop; {@code false} when the task has no run in progress. */
    boolean requestStop(String taskArn) {
        ActiveRun run = active.get(taskArn);
        if (run == null) {
            return false;
        }
        run.stopRequested = true;
        return true;
    }

    /**
     * Asks the run of the task to load {@code tables} again once its current pass ends; {@code false} when the task
     * has no run in progress, or its run has already decided how it ends and takes no more tables.
     */
    boolean requestReload(String taskArn, Set<DmsMigrationRun.TableName> tables) {
        ActiveRun run = active.get(taskArn);
        return run != null && run.addReloads(tables);
    }

    boolean isActive(String taskArn) {
        return active.containsKey(taskArn);
    }

    /**
     * Cancels every run in progress: each is asked to stop, and records nothing more. {@link DmsService} calls this
     * under its lock when the emulator resets, before storage is wiped and again after.
     */
    void cancelAll() {
        generation.incrementAndGet();
        active.values().forEach(run -> run.stopRequested = true);
        active.clear();
    }

    /** The statistics DMS reports for a table no run has loaded yet. */
    static ObjectNode newTableStatistics(DmsMigrationRun.TableName table) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("SchemaName", table.schema());
        node.put("TableName", table.table());
        for (String counter : List.of("Inserts", "Deletes", "Updates", "Ddls", "AppliedInserts", "AppliedDeletes",
                "AppliedUpdates", "AppliedDdls", "FullLoadRows", "FullLoadCondtnlChkFailedRows",
                "FullLoadErrorRows", "ValidationPendingRecords", "ValidationFailedRecords",
                "ValidationSuspendedRecords")) {
            node.put(counter, 0L);
        }
        node.put("FullLoadReloaded", false);
        node.put("TableState", BEFORE_LOAD);
        node.put("ValidationState", "Not enabled");
        node.put("LastUpdateTime", now());
        return node;
    }

    private static double now() {
        return EpochSeconds.fromInstant(Instant.now());
    }

    private final class ActiveRun implements DmsMigrationRun {

        private final Submission submission;
        private final DmsMigrationWorker worker;
        private final Journal journal;
        private final long startedIn;
        private final Map<TableName, ObjectNode> tables = new LinkedHashMap<>();
        private final BooleanSupplier current = this::current;
        private final Set<TableName> completedBefore = new LinkedHashSet<>();
        /** The tables the current pass reloads, whose loading is reported as {@code Table is being reloaded}. */
        private final Set<TableName> reloading = new LinkedHashSet<>();
        /** The tables {@code ReloadTables} asked for while a pass was running, for the next pass. */
        private final Set<TableName> pendingReloads = new LinkedHashSet<>();
        /**
         * Guards {@link #pendingReloads} and {@link #acceptsReloads}. It is never held while the journal is called,
         * as {@code ReloadTables} takes it under the service lock the journal takes.
         */
        private final Object reloadLock = new Object();
        private boolean acceptsReloads = true;
        private volatile boolean stopRequested;
        private TableMappings mappings;
        private volatile TableMappings passMappings;
        private volatile Set<TableName> passCompleted;
        private TaskSettings settings;

        private ActiveRun(Submission submission, DmsMigrationWorker worker, Journal journal, long startedIn) {
            this.submission = submission;
            this.worker = worker;
            this.journal = journal;
            this.startedIn = startedIn;
            for (ObjectNode previous : submission.previousTables()) {
                TableName name = new TableName(JsonNodes.asText(previous.path("SchemaName")),
                        JsonNodes.asText(previous.path("TableName")));
                tables.put(name, previous.deepCopy());
                String state = JsonNodes.asText(previous.path("TableState"), null);
                if (TABLE_COMPLETED.equals(state)) {
                    completedBefore.add(name);
                } else if (TABLE_RELOADING.equals(state)) {
                    reloading.add(name);
                }
            }
        }

        /**
         * Takes no more reloads. Tables still waiting for one, which a stop or a failure leaves unloaded, are
         * reported as cancelled.
         */
        private void closeReloads() {
            List<TableName> abandoned;
            synchronized (reloadLock) {
                acceptsReloads = false;
                abandoned = List.copyOf(pendingReloads);
                pendingReloads.clear();
            }
            for (TableName table : abandoned) {
                cancelIfKnown(table);
            }
        }

        private synchronized void cancelIfKnown(TableName table) {
            if (tables.containsKey(table)) {
                update(table, TABLE_CANCELLED, node -> { });
            }
        }

        /** Queues {@code reloads} for the pass after this one; {@code false} once the run takes no more. */
        private boolean addReloads(Set<TableName> reloads) {
            synchronized (reloadLock) {
                if (!acceptsReloads) {
                    return false;
                }
                pendingReloads.addAll(reloads);
                return true;
            }
        }

        /** The tables to reload next, or {@code null} once there are none, after which the run takes no more. */
        private Set<TableName> takeReloads() {
            synchronized (reloadLock) {
                if (pendingReloads.isEmpty() || stopRequested()) {
                    acceptsReloads = false;
                    return null;
                }
                Set<TableName> next = new LinkedHashSet<>(pendingReloads);
                pendingReloads.clear();
                return next;
            }
        }

        /**
         * Loads {@code reloads} again: the worker sees the task's mappings narrowed to those tables, with none of
         * them completed, so it loads them and nothing else.
         */
        private void reloadPass(Set<TableName> reloads) throws Exception {
            synchronized (this) {
                reloading.clear();
                reloading.addAll(reloads);
                passMappings = mappings.onlyTables(reloads);
                passCompleted = Set.of();
                for (TableName table : reloads) {
                    if (tables.containsKey(table)) {
                        update(table, TABLE_RELOADING, node -> { });
                    }
                }
            }
            worker.fullLoad(this);
            settleReloads();
        }

        /**
         * Ends the reload of each table the worker reported no end for, such as one the source no longer has:
         * {@code Table cancelled} on a stop, else {@code Table error}.
         */
        private synchronized void settleReloads() {
            for (TableName table : reloading) {
                ObjectNode node = tables.get(table);
                if (node == null || !TABLE_RELOADING.equals(node.path("TableState").asString(null))) {
                    continue;
                }
                if (stopRequested) {
                    tableCancelled(table);
                } else {
                    tableFailed(table, "the reload did not load it");
                }
            }
        }

        /** {@code node} as it is journaled: a table still waiting for a reload stays reloading. */
        private ObjectNode reported(TableName table, ObjectNode node) {
            synchronized (reloadLock) {
                if (pendingReloads.contains(table)) {
                    node.put("TableState", TABLE_RELOADING);
                    node.put("FullLoadReloaded", true);
                }
            }
            return node;
        }

        private void execute() {
            Outcome outcome;
            String failure = null;
            VirtualMachineError fatal = null;
            try {
                if (!current()) {
                    return;
                }
                journal.running(submission, current);
                mappings = TableMappings.parse(submission.tableMappings());
                settings = TaskSettings.parse(submission.taskSettings());
                passMappings = mappings;
                passCompleted = completedBefore;
                if (!submission.reloadTables().isEmpty()) {
                    reloadPass(submission.reloadTables());
                } else if (!"cdc".equals(submission.migrationType())) {
                    worker.fullLoad(this);
                    settleReloads();
                }
                Set<TableName> reloads;
                while ((reloads = takeReloads()) != null) {
                    reloadPass(reloads);
                }
                if (stopRequested) {
                    outcome = Outcome.STOPPED;
                } else {
                    outcome = "full-load".equals(submission.migrationType())
                            ? Outcome.FULL_LOAD_FINISHED : Outcome.CHANGES_PENDING;
                }
            } catch (Throwable e) {
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (stopRequested) {
                    outcome = Outcome.STOPPED;
                    LOG.warnv("Replication task {0} failed while it was stopping, so it stops: {1}",
                            submission.taskArn(), message);
                } else {
                    outcome = Outcome.FAILED;
                    failure = message;
                    LOG.warnv("Replication task {0} failed: {1}", submission.taskArn(), message);
                }
                LOG.debugv(e, "Replication task {0} failed", submission.taskArn());
                if (e instanceof VirtualMachineError error) {
                    fatal = error;
                }
            }
            settleReloads();
            closeReloads();
            Runnable release = () -> active.remove(submission.taskArn(), this);
            try {
                if (current()) {
                    journal.finished(submission, current, outcome, failure, release);
                }
            } finally {
                release.run();
            }
            if (fatal != null) {
                throw fatal;
            }
        }

        private boolean current() {
            return generation.get() == startedIn;
        }

        @Override
        public String accountId() {
            return submission.accountId();
        }

        @Override
        public String region() {
            return submission.region();
        }

        @Override
        public String taskArn() {
            return submission.taskArn();
        }

        @Override
        public String migrationType() {
            return submission.migrationType();
        }

        @Override
        public ObjectNode sourceEndpoint() {
            return submission.sourceEndpoint().deepCopy();
        }

        @Override
        public ObjectNode targetEndpoint() {
            return submission.targetEndpoint().deepCopy();
        }

        @Override
        public String sourcePassword() {
            return submission.sourcePassword();
        }

        @Override
        public String targetPassword() {
            return submission.targetPassword();
        }

        @Override
        public TableMappings tableMappings() {
            return passMappings;
        }

        @Override
        public TaskSettings settings() {
            return settings;
        }

        @Override
        public Set<TableName> completedTables() {
            return Set.copyOf(passCompleted);
        }

        @Override
        public boolean stopRequested() {
            return stopRequested || !current();
        }

        @Override
        public void tableQueued(TableName table) {
            update(table, BEFORE_LOAD, node -> { });
        }

        @Override
        public void tableLoading(TableName table) {
            update(table, FULL_LOAD, node -> {
                node.put("FullLoadStartTime", now());
                node.remove("FullLoadEndTime");
                node.put("FullLoadRows", 0L);
            });
        }

        @Override
        public void tableCompleted(TableName table, long rows) {
            update(table, TABLE_COMPLETED, node -> {
                node.put("FullLoadRows", rows);
                node.put("FullLoadEndTime", now());
            });
        }

        @Override
        public void tableFailed(TableName table, String message) {
            LOG.warnv("Replication task {0} could not load {1}.{2}: {3}", submission.taskArn(), table.schema(),
                    table.table(), message);
            update(table, TABLE_ERROR, node -> node.put("FullLoadEndTime", now()));
        }

        @Override
        public void tableCancelled(TableName table) {
            update(table, TABLE_CANCELLED, node -> { });
        }

        private synchronized void update(TableName table, String state, Consumer<ObjectNode> change) {
            ObjectNode node = tables.computeIfAbsent(table, DmsTaskRunner::newTableStatistics);
            boolean reload = reloading.contains(table);
            node.put("TableState", reload && (BEFORE_LOAD.equals(state) || FULL_LOAD.equals(state))
                    ? TABLE_RELOADING : state);
            if (reload) {
                node.put("FullLoadReloaded", true);
            }
            change.accept(node);
            node.put("LastUpdateTime", now());
            if (current()) {
                ObjectNode copy = node.deepCopy();
                journal.table(submission, current, () -> reported(table, copy));
            }
        }
    }
}
