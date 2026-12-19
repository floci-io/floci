package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/**
 * Full-load migration worker from an RDS MySQL or MariaDB instance or an Aurora MySQL cluster to an Amazon Redshift
 * cluster or Serverless workgroup. DMS names an Aurora MySQL source's engine {@code aurora}.
 */
@ApplicationScoped
public class MySqlToRedshiftWorker implements DmsMigrationWorker {

    private static final Set<String> SOURCE_ENGINES = Set.of("mysql", "mariadb", "aurora");

    @FunctionalInterface
    interface CatalogReader {
        List<SourceTable> read(Connection connection, TableMappings mappings) throws SQLException;
    }

    @FunctionalInterface
    interface RowStreamerFactory {
        RowStreamer forTable(Connection connection, SourceTable table, int lobMaxSizeKb);
    }

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftFullLoad fullLoad;
    private final CatalogReader catalogReader;
    private final RowStreamerFactory rowStreamerFactory;

    @Inject
    public MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                                 RedshiftTableLoader tableLoader) {
        this(endpointResolver, stager, tableLoader, MySqlSourceCatalog::readTables,
                (conn, table, lobMaxSizeKb) -> out -> MySqlSourceCatalog.copyRows(conn, table, lobMaxSizeKb, out));
    }

    MySqlToRedshiftWorker(DmsEndpointResolver endpointResolver, RedshiftCsvStager stager,
                          RedshiftTableLoader tableLoader, CatalogReader catalogReader,
                          RowStreamerFactory rowStreamerFactory) {
        this.endpointResolver = endpointResolver;
        this.fullLoad = new RedshiftFullLoad(endpointResolver, stager, tableLoader);
        this.catalogReader = catalogReader;
        this.rowStreamerFactory = rowStreamerFactory;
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
}
