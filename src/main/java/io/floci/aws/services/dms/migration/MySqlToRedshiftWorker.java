package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.MySqlBinlogPosition.StartPoint;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import io.floci.aws.services.dms.migration.TaskSettings.RecoverableErrors;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Migration worker from an RDS MySQL or MariaDB instance or an Aurora MySQL cluster to an Amazon Redshift cluster or
 * Serverless workgroup. DMS names an Aurora MySQL source's engine {@code aurora}. The full load reads rows with
 * Connector/J streaming; the changes that follow it are read from the source's row-based binary log.
 */
@ApplicationScoped
public class MySqlToRedshiftWorker implements DmsMigrationWorker {

    private static final Logger LOG = Logger.getLogger(MySqlToRedshiftWorker.class);
    private static final Set<String> SOURCE_ENGINES = Set.of("mysql", "mariadb", "aurora");

    @FunctionalInterface
    interface CatalogReader {
        List<SourceTable> read(Connection connection, TableMappings mappings) throws SQLException;
    }

    @FunctionalInterface
    interface RowStreamerFactory {
        RowStreamer forTable(Connection connection, SourceTable table, int lobMaxSizeKb);
    }

    @FunctionalInterface
    interface LayoutReader {
        Map<TableName, MySqlTableLayout> read(Connection connection, Set<TableName> tables) throws SQLException;
    }

    @FunctionalInterface
    interface BinlogChecker {
        void require(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface CurrentPositionReader {
        MySqlBinlogPosition read(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface AvailableBinlogsReader {
        List<String> read(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface ChangeSourceFactory {
        MySqlChangeSource open(SourceDatabase database, String taskArn, MySqlBinlogPosition startPosition,
                               Map<TableName, MySqlTableLayout> layouts, RecoverableErrors recovery)
                throws Exception;
    }

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftFullLoad fullLoad;
    private final RedshiftChangeApplier changeApplier;
    private final CatalogReader catalogReader;
    private final RowStreamerFactory rowStreamerFactory;
    private final LayoutReader layoutReader;
    private final BinlogChecker binlogChecker;
    private final CurrentPositionReader currentPositionReader;
    private final AvailableBinlogsReader availableBinlogsReader;
    private final ChangeSourceFactory changeSourceFactory;

    @Inject
    public MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                                 RedshiftTableLoader tableLoader, RedshiftChangeApplier changeApplier) {
        this(endpointResolver, stager, tableLoader, changeApplier, MySqlSourceCatalog::readTables,
                (conn, table, lobMaxSizeKb) -> out -> MySqlSourceCatalog.copyRows(conn, table, lobMaxSizeKb, out));
    }

    MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                          RedshiftTableLoader tableLoader, CatalogReader catalogReader,
                          RowStreamerFactory rowStreamerFactory) {
        this(endpointResolver, stager, tableLoader, new RedshiftChangeApplier(stager, tableLoader), catalogReader,
                rowStreamerFactory);
    }

    private MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                                  RedshiftTableLoader tableLoader, RedshiftChangeApplier changeApplier,
                                  CatalogReader catalogReader, RowStreamerFactory rowStreamerFactory) {
        this(endpointResolver, stager, tableLoader, changeApplier, catalogReader, rowStreamerFactory,
                MySqlTableLayout::readTableLayouts,
                MySqlBinlogChangeSource::requireRowBinlog,
                MySqlBinlogChangeSource::currentPosition,
                MySqlBinlogChangeSource::availableBinlogs,
                (database, taskArn, startPosition, layouts, recovery) -> new MySqlBinlogChangeSource(
                        endpointResolver.openSourceEndpoint(database), database, taskArn, startPosition, layouts,
                        table -> readLayout(endpointResolver, database, table), recovery));
    }

    /** The layout {@code table} has on the source now, or {@code null} when it no longer exists. */
    private static MySqlTableLayout readLayout(DmsEndpointResolver endpointResolver, SourceDatabase database,
                                               TableName table) throws SQLException, InterruptedException {
        try (BackendConnection source = endpointResolver.openSource(database)) {
            return MySqlTableLayout.readTableLayouts(source.connection(), Set.of(table)).get(table);
        }
    }

    MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                          RedshiftTableLoader tableLoader, RedshiftChangeApplier changeApplier,
                          CatalogReader catalogReader, RowStreamerFactory rowStreamerFactory,
                          LayoutReader layoutReader, BinlogChecker binlogChecker,
                          CurrentPositionReader currentPositionReader,
                          AvailableBinlogsReader availableBinlogsReader,
                          ChangeSourceFactory changeSourceFactory) {
        this.endpointResolver = endpointResolver;
        this.fullLoad = new RedshiftFullLoad(endpointResolver, stager, tableLoader);
        this.changeApplier = changeApplier;
        this.catalogReader = catalogReader;
        this.rowStreamerFactory = rowStreamerFactory;
        this.layoutReader = layoutReader;
        this.binlogChecker = binlogChecker;
        this.currentPositionReader = currentPositionReader;
        this.availableBinlogsReader = availableBinlogsReader;
        this.changeSourceFactory = changeSourceFactory;
    }

    @Override
    public boolean supports(String sourceEngine, String targetEngine) {
        return SOURCE_ENGINES.contains(sourceEngine) && "redshift".equals(targetEngine);
    }

    @Override
    public void fullLoad(DmsMigrationRun run) throws Exception {
        fullLoad.run(run, new RedshiftFullLoad.Source() {
            @Override
            public SourceDatabase resolve(DmsMigrationRun migrationRun) {
                return endpointResolver.resolveMySqlSource(migrationRun);
            }

            @Override
            public List<SourceTable> readTables(Connection connection, DmsMigrationRun migrationRun)
                    throws SQLException {
                return catalogReader.read(connection, migrationRun.tableMappings());
            }

            @Override
            public RowStreamer rows(Connection connection, SourceTable table) {
                return rowStreamerFactory.forTable(connection, table, run.settings().lobMaxSizeKb());
            }
        });
    }

    @Override
    public boolean replicatesChanges() {
        return true;
    }

    @Override
    public ChangeFeed openChanges(DmsMigrationRun run) throws Exception {
        CdcStopPosition stop = CdcStopPosition.parse(run.cdcStopPosition());
        SourceDatabase database = endpointResolver.resolveMySqlSource(run);
        RedshiftTarget target = endpointResolver.resolveRedshiftTarget(run);
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(run.targetEndpoint());
        Map<TableName, ChangeTable> tables = new LinkedHashMap<>();
        Map<TableName, MySqlTableLayout> layouts;
        MySqlBinlogPosition startPosition;
        Instant startTime = null;
        try (BackendConnection source = endpointResolver.openSource(database)) {
            Connection connection = source.connection();
            binlogChecker.require(connection);
            List<SourceTable> selected = catalogReader.read(connection, run.tableMappings());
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
            layouts = layoutReader.read(connection, tables.keySet());
            List<String> available = availableBinlogsReader.read(connection);
            if (run.resumed() && run.recoveryCheckpoint() != null) {
                startPosition = MySqlBinlogPosition.parse(run.recoveryCheckpoint());
                requireBinlogPresent(available, startPosition.file(), true);
                startTime = configuredStartTime(run);
            } else if (run.cdcStartPosition() != null) {
                StartPoint startPoint = MySqlBinlogPosition.parseStartPosition(run.cdcStartPosition());
                if (startPoint.position() != null) {
                    startPosition = startPoint.position();
                    requireBinlogPresent(available, startPosition.file(), false);
                    run.checkpoint(startPosition.format());
                } else {
                    startTime = startPoint.startTime();
                    startPosition = firstBinlogStart(available);
                }
            } else if (run.cdcStartTime() != null) {
                startTime = Instant.ofEpochMilli(EpochSeconds.toMillis(run.cdcStartTime()));
                startPosition = firstBinlogStart(available);
            } else {
                startPosition = currentPositionReader.read(connection);
                run.checkpoint(startPosition.format());
            }
        }
        MySqlBinlogPosition initial = startPosition;
        Instant effectiveStartTime = startTime;
        return new MySqlChangeFeed(run, tables, layouts,
                position -> changeSourceFactory.open(database, run.taskArn(), position, layouts,
                        run.settings().recoverableErrors()),
                changeApplier, target, options, stop, initial, effectiveStartTime, run.settings().lobMaxSizeKb());
    }

    private static Instant configuredStartTime(DmsMigrationRun run) {
        if (run.cdcStartPosition() != null) {
            return MySqlBinlogPosition.parseStartPosition(run.cdcStartPosition()).startTime();
        }
        if (run.cdcStartTime() != null) {
            return Instant.ofEpochMilli(EpochSeconds.toMillis(run.cdcStartTime()));
        }
        return null;
    }

    private static void requireBinlogPresent(List<String> available, String file, boolean resuming) {
        if (!available.contains(file)) {
            if (resuming) {
                throw new IllegalStateException("The binary log " + file + " is no longer on the source, so the task"
                        + " cannot resume from its checkpoint. Start it with reload-target.");
            }
            throw new IllegalStateException("CdcStartPosition names binary log " + file
                    + ", which is not on the source.");
        }
    }

    private static MySqlBinlogPosition firstBinlogStart(List<String> available) {
        if (available.isEmpty()) {
            throw new IllegalStateException("The source has no binary log files available.");
        }
        return new MySqlBinlogPosition(available.getFirst(), 4L);
    }
}
