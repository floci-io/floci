package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The full load of a task into an Amazon Redshift cluster or Serverless workgroup, whatever its source: each selected
 * table is prepared on the target, streamed from the source as CSV into S3 staging objects, and loaded with
 * {@code COPY}. Tables load in {@code load-order}, up to {@code MaxFullLoadSubTasks} at a time; a table that fails is
 * reported and the others still load.
 */
final class RedshiftFullLoad {

    /** The source side of a load: where the source is, which tables it has, and how their rows are read. */
    interface Source {

        /** The local database the run's source endpoint names. */
        SourceDatabase resolve(DmsMigrationRun run);

        /** The tables and views the run's table mappings select, in load order. */
        List<SourceTable> readTables(Connection connection, DmsMigrationRun run) throws SQLException;

        /** Writes the rows of {@code table} as CSV, a {@code NULL} as an unquoted empty field. */
        RowStreamer rows(Connection connection, SourceTable table);
    }

    private static final Logger LOG = Logger.getLogger(RedshiftFullLoad.class);

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftCsvStager stager;
    private final RedshiftTableLoader tableLoader;

    RedshiftFullLoad(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                     RedshiftTableLoader tableLoader) {
        this.endpointResolver = endpointResolver;
        this.stager = stager;
        this.tableLoader = tableLoader;
    }

    void run(DmsMigrationRun run, Source source) throws Exception {
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(run.targetEndpoint());
        SourceDatabase database = source.resolve(run);
        RedshiftTarget target = endpointResolver.resolveRedshiftTarget(run);

        List<SourceTable> selected;
        try (BackendConnection sourceConnection = endpointResolver.openSource(database)) {
            selected = source.readTables(sourceConnection.connection(), run);
        }

        Set<TableName> completed = run.completedTables();
        List<RedshiftTargetPlan> plans = RedshiftTargetPlan.of(selected,
                TableTransformations.from(run.tableMappings()), run.settings().targetSchema());
        List<RedshiftTargetPlan> remaining = plans.stream()
                .filter(plan -> !completed.contains(plan.read().name()))
                .toList();
        for (RedshiftTargetPlan plan : remaining) {
            run.tableQueued(plan.read().name());
        }
        if (remaining.isEmpty()) {
            return;
        }
        if (run.stopRequested()) {
            for (RedshiftTargetPlan plan : remaining) {
                run.tableCancelled(plan.read().name());
            }
            return;
        }

        Load load = new Load(run, UUID.randomUUID().toString(), source, database, target, options);
        int concurrency = Math.min(Math.max(1, run.settings().maxFullLoadSubTasks()), remaining.size());
        Queue<RedshiftTargetPlan> queue = new ConcurrentLinkedQueue<>(remaining);
        if (concurrency == 1) {
            drainQueue(load, queue);
            cancelRemaining(run, queue);
            return;
        }

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<?>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> RequestScopes.callAs(run.accountId(), run.region(), () -> {
                    drainQueue(load, queue);
                    return null;
                })));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Exception exception) {
                        throw exception;
                    }
                    if (cause instanceof Error error) {
                        throw error;
                    }
                    throw new IllegalStateException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
            cancelRemaining(run, queue);
        }
    }

    /** What every table of one run shares. */
    private record Load(DmsMigrationRun run, String runId, Source source, SourceDatabase database,
                        RedshiftTarget target, RedshiftEndpointOptions options) {
    }

    private static void cancelRemaining(DmsMigrationRun run, Queue<RedshiftTargetPlan> queue) {
        if (!run.stopRequested()) {
            return;
        }
        RedshiftTargetPlan remaining;
        while ((remaining = queue.poll()) != null) {
            run.tableCancelled(remaining.read().name());
        }
    }

    private void drainQueue(Load load, Queue<RedshiftTargetPlan> queue) {
        while (!load.run().stopRequested()) {
            RedshiftTargetPlan plan = queue.poll();
            if (plan == null) {
                return;
            }
            loadTable(load, plan);
        }
    }

    private void loadTable(Load load, RedshiftTargetPlan plan) {
        SourceTable table = plan.read();
        TargetTable targetTable = plan.target();
        DmsMigrationRun run = load.run();
        RedshiftEndpointOptions options = load.options();
        run.tableLoading(table.name());
        if (run.stopRequested()) {
            run.tableCancelled(table.name());
            return;
        }
        StagedTable staged = null;
        boolean committed = false;
        try (BackendConnection sourceConnection = endpointResolver.openSource(load.database());
             Connection targetConnection = tableLoader.openConnection(load.target())) {
            tableLoader.prepareTable(targetConnection, targetTable, run.settings(), options);
            staged = stager.stage(run.accountId(), run.region(), run.taskArn(), load.runId(), table, options,
                    load.source().rows(sourceConnection.connection(), table), run::stopRequested);
            if (run.stopRequested()) {
                run.tableCancelled(table.name());
                return;
            }
            tableLoader.copyFiles(targetConnection, run.accountId(), run.taskArn(), targetTable,
                    staged.keys(), options, run::stopRequested);
            committed = true;
        } catch (StageCancelledException cancelled) {
            run.tableCancelled(table.name());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (run.stopRequested()) {
                run.tableCancelled(table.name());
            } else {
                run.tableFailed(table.name(), errorMessage(interrupted));
            }
        } catch (Exception e) {
            if (committed) {
                LOG.warnv(e, "Closing connections failed after table {0}.{1} committed",
                        table.name().schema(), table.name().table());
            } else if (run.stopRequested()) {
                run.tableCancelled(table.name());
            } else {
                run.tableFailed(table.name(), errorMessage(e));
            }
        } finally {
            if (staged != null && !staged.keys().isEmpty()) {
                stager.deleteStagedKeys(run.accountId(), run.region(), run.taskArn(), options, staged.keys());
            }
        }
        if (committed) {
            run.tableCompleted(table.name(), staged.rows());
        }
    }

    private static String errorMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
    }
}
