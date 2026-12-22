package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.PostgresChangeSource.SlotState;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * Migration worker from an RDS or Aurora PostgreSQL source to an Amazon Redshift cluster or Serverless workgroup. The
 * full load reads each table with {@code COPY ... TO STDOUT}; the changes that follow it are read from a
 * {@code pgoutput} replication slot of the source.
 */
@ApplicationScoped
public class PostgresToRedshiftWorker implements DmsMigrationWorker {

    private static final Logger LOG = Logger.getLogger(PostgresToRedshiftWorker.class);

    @FunctionalInterface
    interface CatalogReader {
        List<SourceTable> read(Connection connection, TableMappings mappings, PostgresSourceTypes.Options options)
                throws SQLException;
    }

    @FunctionalInterface
    interface RowStreamerFactory {
        RowStreamer forTable(Connection connection, SourceTable table);
    }

    /** Opens the source's replication slot, read through {@code publication}, over {@code connection}. */
    @FunctionalInterface
    interface ChangeSourceFactory {
        ChangeSource open(BackendConnection connection, String slot, String publication) throws SQLException;
    }

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftFullLoad fullLoad;
    private final RedshiftChangeApplier changeApplier;
    private final CatalogReader catalogReader;
    private final RowStreamerFactory rowStreamerFactory;
    private final ChangeSourceFactory changeSourceFactory;

    @Inject
    public PostgresToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                                    RedshiftTableLoader tableLoader, RedshiftChangeApplier changeApplier) {
        this(endpointResolver, stager, tableLoader, changeApplier, PostgresSourceCatalog::readTables,
                (conn, table) -> out -> PostgresSourceCatalog.copyRows(conn, table, out),
                PostgresChangeSource::new);
    }

    PostgresToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                             RedshiftTableLoader tableLoader, CatalogReader catalogReader,
                             RowStreamerFactory rowStreamerFactory) {
        this(endpointResolver, stager, tableLoader, new RedshiftChangeApplier(stager, tableLoader), catalogReader,
                rowStreamerFactory, PostgresChangeSource::new);
    }

    PostgresToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                             RedshiftTableLoader tableLoader, RedshiftChangeApplier changeApplier,
                             CatalogReader catalogReader, RowStreamerFactory rowStreamerFactory,
                             ChangeSourceFactory changeSourceFactory) {
        this.endpointResolver = endpointResolver;
        this.fullLoad = new RedshiftFullLoad(endpointResolver, stager, tableLoader);
        this.changeApplier = changeApplier;
        this.catalogReader = catalogReader;
        this.rowStreamerFactory = rowStreamerFactory;
        this.changeSourceFactory = changeSourceFactory;
    }

    @Override
    public boolean supports(String sourceEngine, String targetEngine) {
        return ("postgres".equals(sourceEngine) || "aurora-postgresql".equals(sourceEngine))
                && "redshift".equals(targetEngine);
    }

    @Override
    public void fullLoad(DmsMigrationRun run) throws Exception {
        PostgresSourceTypes.Options options = PostgresSourceTypes.Options.from(
                run.sourceEndpoint().path("PostgreSQLSettings"));
        fullLoad.run(run, new RedshiftFullLoad.Source() {
            @Override
            public SourceDatabase resolve(DmsMigrationRun migrationRun) {
                return endpointResolver.resolvePostgresSource(migrationRun);
            }

            @Override
            public List<SourceTable> readTables(Connection connection, DmsMigrationRun migrationRun)
                    throws SQLException {
                return catalogReader.read(connection, migrationRun.tableMappings(), options);
            }

            @Override
            public RowStreamer rows(Connection connection, SourceTable table) {
                return rowStreamerFactory.forTable(connection, table);
            }
        });
    }

    @Override
    public boolean replicatesChanges() {
        return true;
    }

    /**
     * Starts the source's replication slot and publication, or finds them again when the run resumes. A task that
     * names a slot with {@code SlotName} reads that one, which a {@code CdcStartPosition} requires to exist; the
     * slot of any other task is the one Floci names after the task, created here and dropped with the task.
     */
    @Override
    public ChangeFeed openChanges(DmsMigrationRun run) throws Exception {
        if (run.cdcStartTime() != null) {
            throw new IllegalStateException("A PostgreSQL source does not support CdcStartTime, as PostgreSQL cannot"
                    + " map a time to a log position. Start the task with a CdcStartPosition.");
        }
        CdcStopPosition stop = CdcStopPosition.parse(run.cdcStopPosition());
        SourceDatabase database = endpointResolver.resolvePostgresSource(run);
        RedshiftTarget target = endpointResolver.resolveRedshiftTarget(run);
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(run.targetEndpoint());
        String slot = slotName(run);
        String publication = publicationName(run);
        Map<TableName, ChangeTable> tables = new LinkedHashMap<>();
        try (BackendConnection source = endpointResolver.openSource(database)) {
            Connection connection = source.connection();
            PostgresChangeSource.requireLogicalReplication(connection);
            List<SourceTable> selected = catalogReader.read(connection, run.tableMappings(),
                    PostgresSourceTypes.Options.from(run.sourceEndpoint().path("PostgreSQLSettings")));
            List<RedshiftTargetPlan> plans = RedshiftTargetPlan.of(selected,
                    TableTransformations.from(run.tableMappings()), run.settings().targetSchema());
            for (int i = 0; i < plans.size(); i++) {
                ChangeTable table = ChangeTable.of(selected.get(i), plans.get(i));
                if (table != null) {
                    tables.put(table.name(), table);
                } else if (!selected.get(i).view()) {
                    LOG.warnv("Replication task {0} does not replicate the changes of {1}.{2}: it has no primary key"
                                    + " on the source and in the target, so a change cannot be matched to a row.",
                            run.taskArn(), selected.get(i).name().schema(), selected.get(i).name().table());
                }
            }
            // The publication goes first: a change decoded before it exists would not be published.
            PostgresChangeSource.replacePublication(connection, publication, List.copyOf(tables.values()));
            prepareSlot(run, connection, slot);
        }
        return new PostgresChangeFeed(run, tables,
                () -> changeSourceFactory.open(endpointResolver.openSource(database), slot, publication),
                changeApplier, target, options, stop);
    }

    @Override
    public void releaseChanges(DmsMigrationRun run) throws Exception {
        SourceDatabase database = endpointResolver.resolvePostgresSource(run);
        try (BackendConnection source = endpointResolver.openSource(database)) {
            PostgresChangeSource.dropPublication(source.connection(), publicationName(run));
            if (customSlot(run) == null) {
                PostgresChangeSource.dropSlot(source.connection(), slotName(run));
            }
        }
    }

    /** A cdc task has no full load to show its slot was ever created, so only its checkpoint does. */
    private static boolean capturedBeforeTheFullLoad(DmsMigrationRun run) {
        return run.fullLoadDone() && !"cdc".equals(run.migrationType());
    }

    private void prepareSlot(DmsMigrationRun run, Connection connection, String slot) throws SQLException {
        Optional<SlotState> existing = PostgresChangeSource.slot(connection, slot);
        String start = run.cdcStartPosition();
        boolean custom = customSlot(run) != null;
        if (start != null && !run.resumed()) {
            SlotState state = existing.orElseThrow(() -> new IllegalStateException("CdcStartPosition needs the"
                    + " replication slot " + slot + " to exist on the source. Create it with the pgoutput plugin"
                    + " and name it in the source endpoint's SlotName."));
            requirePgOutput(slot, state);
            if (PostgresChangeSource.isBefore(start, state.confirmedLsn())) {
                throw new IllegalStateException("CdcStartPosition " + start + " is before " + state.confirmedLsn()
                        + ", where the changes of replication slot " + slot + " begin.");
            }
            if (PostgresChangeSource.isBefore(state.confirmedLsn(), start)) {
                PostgresChangeSource.advanceSlot(connection, slot, start);
            }
        } else if (run.resumed() && (existing.isPresent() || run.recoveryCheckpoint() != null || capturedBeforeTheFullLoad(run))) {
            SlotState state = existing.orElseThrow(() -> new IllegalStateException("The replication slot " + slot
                    + " is gone from the source, so the task cannot resume from its checkpoint. Start it with"
                    + " reload-target."));
            requirePgOutput(slot, state);
        } else {
            if (existing.isPresent() && custom) {
                requirePgOutput(slot, existing.get());
            } else {
                if (existing.isPresent()) {
                    PostgresChangeSource.dropSlot(connection, slot);
                }
                PostgresChangeSource.createSlot(connection, slot);
            }
        }
    }

    private static void requirePgOutput(String slot, SlotState state) {
        if (!"pgoutput".equals(state.plugin())) {
            throw new IllegalStateException("The replication slot " + slot + " decodes with " + state.plugin()
                    + ", but Floci reads changes with pgoutput.");
        }
    }

    private static String customSlot(DmsMigrationRun run) {
        JsonNode name = run.sourceEndpoint().path("PostgreSQLSettings").path("SlotName");
        String text = JsonNodes.asText(name, null);
        return text == null || text.isBlank() ? null : text;
    }

    /** The slot the task reads: its endpoint's {@code SlotName}, else one named after the task. */
    static String slotName(DmsMigrationRun run) {
        String custom = customSlot(run);
        return custom != null ? custom : taskName(run);
    }

    private static String taskName(DmsMigrationRun run) {
        String resource = AwsArnUtils.parse(run.taskArn()).resource();
        String id = resource.substring(resource.indexOf(':') + 1).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]", "_");
        CRC32 checksum = new CRC32();
        checksum.update(run.taskArn().getBytes(StandardCharsets.UTF_8));
        return "dms_" + id.substring(0, Math.min(id.length(), 36)) + "_" + Long.toHexString(checksum.getValue());
    }

    /** The publication of the task, named after the task alone, so tasks that share a slot do not share it. */
    static String publicationName(DmsMigrationRun run) {
        return taskName(run) + "_pub";
    }
}
