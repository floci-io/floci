package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Full-load migration worker from an RDS or Aurora PostgreSQL source to an Amazon Redshift cluster or Serverless
 * workgroup, reading each table with {@code COPY ... TO STDOUT}.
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

    private final DmsEndpointResolver endpointResolver;
    private final RedshiftFullLoad fullLoad;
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
        this.fullLoad = new RedshiftFullLoad(endpointResolver, stager, tableLoader);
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
}
