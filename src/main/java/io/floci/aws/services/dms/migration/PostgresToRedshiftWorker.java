package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceTable;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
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
 * Full-load migration worker from an RDS or Aurora PostgreSQL source to an Amazon Redshift cluster or Serverless
 * workgroup, staging each table as CSV in S3 and loading it with {@code COPY}.
 */
@ApplicationScoped
public class PostgresToRedshiftWorker implements DmsMigrationWorker {

    @FunctionalInterface
    interface CatalogReader {
        List<SourceTable> read(Connection connection, TableMappings mappings, PostgresSourceTypes.Options options)
                throws SQLException;
    }

    @FunctionalInterface
    interface RowStreamerFactory {
        RowStreamer forTable(Connection connection, SourceTable table);
    }

    private static final Logger LOG = Logger.getLogger(PostgresToRedshiftWorker.class);

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftCsvStager stager;
    private final RedshiftTableLoader tableLoader;
    private final CatalogReader catalogReader;
    private final RowStreamerFactory rowStreamerFactory;

    @Inject
    public PostgresToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                                    RedshiftTableLoader tableLoader) {
        this(endpointResolver, stager, tableLoader, PostgresSourceCatalog::readTables,
                (conn, table) -> out -> PostgresSourceCatalog.copyRows(conn, table, out));
    }

    PostgresToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                             RedshiftTableLoader tableLoader, CatalogReader catalogReader,
                             RowStreamerFactory rowStreamerFactory) {
        this.endpointResolver = endpointResolver;
        this.stager = stager;
        this.tableLoader = tableLoader;
        this.catalogReader = catalogReader;
        this.rowStreamerFactory = rowStreamerFactory;
    }

    @Override
    public boolean supports(String sourceEngine, String targetEngine) {
        return ("postgres".equals(sourceEngine) || "aurora-postgresql".equals(sourceEngine))
                && "redshift".equals(targetEngine);
    }

    @Override
    public void fullLoad(DmsMigrationRun run) throws Exception {
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(run.targetEndpoint());
        SourceDatabase source = endpointResolver.resolvePostgresSource(run);
        RedshiftTarget target = endpointResolver.resolveRedshiftTarget(run);
        PostgresSourceTypes.Options sourceOptions = PostgresSourceTypes.Options.from(
                run.sourceEndpoint().path("PostgreSQLSettings"));

        List<SourceTable> selected;
        try (BackendConnection sourceConnection = endpointResolver.openSource(source)) {
            selected = catalogReader.read(sourceConnection.connection(), run.tableMappings(), sourceOptions);
        }

        Set<TableName> completed = run.completedTables();
        List<SourceTable> remaining = selected.stream()
                .filter(table -> !completed.contains(table.name()))
                .toList();
        rejectDuplicateTargets(run, selected);
        for (SourceTable table : remaining) {
            run.tableQueued(table.name());
        }
        if (remaining.isEmpty()) {
            return;
        }
        if (run.stopRequested()) {
            for (SourceTable table : remaining) {
                run.tableCancelled(table.name());
            }
            return;
        }

        String runId = UUID.randomUUID().toString();
        int concurrency = Math.min(Math.max(1, run.settings().maxFullLoadSubTasks()), remaining.size());
        Queue<SourceTable> queue = new ConcurrentLinkedQueue<>(remaining);
        if (concurrency == 1) {
            drainQueue(run, runId, source, target, options, queue);
            cancelRemaining(run, queue);
            return;
        }

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<?>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> RequestScopes.callAs(run.accountId(), run.region(), () -> {
                    drainQueue(run, runId, source, target, options, queue);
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

    private static void cancelRemaining(DmsMigrationRun run, Queue<SourceTable> queue) {
        if (!run.stopRequested()) {
            return;
        }
        SourceTable remaining;
        while ((remaining = queue.poll()) != null) {
            run.tableCancelled(remaining.name());
        }
    }

    private void drainQueue(DmsMigrationRun run, String runId, SourceDatabase source, RedshiftTarget target,
                            RedshiftEndpointOptions options, Queue<SourceTable> queue) {
        while (!run.stopRequested()) {
            SourceTable table = queue.poll();
            if (table == null) {
                return;
            }
            loadTable(run, runId, source, target, options, table);
        }
    }

    private void loadTable(DmsMigrationRun run, String runId, SourceDatabase source, RedshiftTarget target,
                           RedshiftEndpointOptions options, SourceTable table) {
        run.tableLoading(table.name());
        if (run.stopRequested()) {
            run.tableCancelled(table.name());
            return;
        }
        String targetSchema = run.settings().targetSchema() != null
                ? run.settings().targetSchema()
                : table.name().schema();
        StagedTable staged = null;
        boolean committed = false;
        try (BackendConnection sourceConnection = endpointResolver.openSource(source);
             Connection targetConnection = tableLoader.openConnection(target)) {
            tableLoader.prepareTable(targetConnection, targetSchema, table, run.settings(), options);
            staged = stager.stage(run.accountId(), run.region(), run.taskArn(), runId, table, options,
                    rowStreamerFactory.forTable(sourceConnection.connection(), table), run::stopRequested);
            if (run.stopRequested()) {
                run.tableCancelled(table.name());
                return;
            }
            tableLoader.copyFiles(targetConnection, run.accountId(), run.taskArn(), targetSchema, table,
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

    private static void rejectDuplicateTargets(DmsMigrationRun run, List<SourceTable> selected) {
        Set<TableName> targets = new HashSet<>();
        for (SourceTable table : selected) {
            String targetSchema = run.settings().targetSchema() != null
                    ? run.settings().targetSchema()
                    : table.name().schema();
            TableName target = new TableName(targetSchema, table.name().table());
            if (!targets.add(target)) {
                throw new IllegalArgumentException("Duplicate target table " + target.schema() + "." + target.table()
                        + " in table mappings.");
            }
        }
    }

    private static String errorMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
    }
}
