package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceColumn;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceTable;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.function.BooleanSupplier;

/**
 * Prepares target tables on a Redshift cluster or Serverless workgroup and loads staged S3 CSV objects through
 * {@code COPY} in simple query mode.
 */
@ApplicationScoped
public class RedshiftTableLoader {

    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int SOCKET_TIMEOUT_SECONDS = 150;
    private static final Duration LOAD_CREDENTIALS_TTL = Duration.ofMinutes(15);

    /** Seam for tests; production opens a real JDBC connection. */
    @FunctionalInterface
    interface ConnectionOpener {
        Connection open(String jdbcUrl, Properties properties) throws SQLException;
    }

    private final ServiceRoleAuthorizer roleAuthorizer;
    private final IamService iamService;
    private final ConnectionOpener opener;

    @Inject
    public RedshiftTableLoader(ServiceRoleAuthorizer roleAuthorizer, IamService iamService) {
        this(roleAuthorizer, iamService, JdbcConnections::open);
    }

    RedshiftTableLoader(ServiceRoleAuthorizer roleAuthorizer, IamService iamService, ConnectionOpener opener) {
        this.roleAuthorizer = roleAuthorizer;
        this.iamService = iamService;
        this.opener = opener;
    }

    public Connection openConnection(RedshiftTarget target) throws SQLException {
        String jdbcUrl = JdbcConnections.postgresUrl(target.backend().host(), target.backend().port(),
                target.backend().database(), "preferQueryMode=simple");
        Properties properties = new Properties();
        properties.setProperty("user", target.username());
        properties.setProperty("password", target.password());
        properties.setProperty("connectTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));
        properties.setProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        return opener.open(jdbcUrl, properties);
    }

    public void prepareTable(Connection conn, String targetSchema, SourceTable table, TaskSettings settings,
                             RedshiftEndpointOptions options) throws SQLException {
        String qualifiedSchema = PostgresWire.quoteIdentifier(targetSchema);
        String qualifiedTable = qualifiedSchema + "." + PostgresWire.quoteIdentifier(table.name().table());
        execute(conn, "CREATE SCHEMA IF NOT EXISTS " + qualifiedSchema);
        switch (settings.targetTablePrepMode()) {
            case TaskSettings.DROP_AND_CREATE -> {
                execute(conn, "DROP TABLE IF EXISTS " + qualifiedTable);
                execute(conn, createTableSql(qualifiedTable, false, table, settings, options));
            }
            case TaskSettings.TRUNCATE_BEFORE_LOAD -> {
                execute(conn, createTableSql(qualifiedTable, true, table, settings, options));
                execute(conn, "TRUNCATE TABLE " + qualifiedTable);
            }
            case TaskSettings.DO_NOTHING ->
                    execute(conn, createTableSql(qualifiedTable, true, table, settings, options));
            default -> throw new IllegalArgumentException(
                    "Unsupported TargetTablePrepMode: " + settings.targetTablePrepMode());
        }
    }

    public void copyFiles(Connection conn, String accountId, String taskArn, String targetSchema, SourceTable table,
                          List<String> keys, RedshiftEndpointOptions options, BooleanSupplier stopRequested)
            throws SQLException, StageCancelledException {
        if (keys.isEmpty()) {
            return;
        }
        String roleArn = options.serviceAccessRoleArn();
        RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                "s3:ListBucket", options.bucketName(), null, "list");
        for (String key : keys) {
            RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                    "s3:GetObject", options.bucketName(), key, "load");
        }
        List<String> columns = table.columns().stream().map(SourceColumn::name).toList();
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            for (String key : keys) {
                if (stopRequested.getAsBoolean()) {
                    rollbackQuietly(conn, null);
                    throw new StageCancelledException();
                }
                RedshiftRoleAccess.RoleSession credentials = RedshiftRoleAccess.roleExists(roleArn, iamService)
                        ? RedshiftRoleAccess.resolveRoleSession(roleArn, iamService, null, null, LOAD_CREDENTIALS_TTL)
                        : null;
                try {
                    String sql = RedshiftCopySqlBuilder.build(targetSchema, table.name().table(), columns,
                            options.bucketName(), key, options, credentials);
                    execute(conn, sql);
                } catch (SQLException e) {
                    SQLException redacted = new SQLException(
                            RedshiftCopySqlBuilder.redact(e.getMessage(), credentials),
                            e.getSQLState(), e.getErrorCode());
                    rollbackQuietly(conn, redacted);
                    throw redacted;
                } finally {
                    RedshiftRoleAccess.releaseRoleSession(credentials, roleArn, iamService);
                }
            }
            if (stopRequested.getAsBoolean()) {
                rollbackQuietly(conn, null);
                throw new StageCancelledException();
            }
            conn.commit();
        } catch (RuntimeException | Error e) {
            rollbackQuietly(conn, null);
            throw e;
        } finally {
            try {
                conn.setAutoCommit(previousAutoCommit);
            } catch (SQLException ignored) {
                // Best-effort restore of autoCommit when the connection may already be broken.
            }
        }
    }

    private static void rollbackQuietly(Connection conn, SQLException primary) {
        try {
            conn.rollback();
        } catch (SQLException rollbackError) {
            if (primary != null) {
                primary.addSuppressed(rollbackError);
            }
        }
    }

    static String createTableSql(String qualifiedTable, boolean ifNotExists, SourceTable table,
                                 TaskSettings settings, RedshiftEndpointOptions options) {
        StringBuilder sql = new StringBuilder("CREATE TABLE ");
        if (ifNotExists) {
            sql.append("IF NOT EXISTS ");
        }
        sql.append(qualifiedTable).append(" (");
        List<SourceColumn> columns = table.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            SourceColumn column = columns.get(i);
            String redshiftType = RedshiftTargetTypes.toRedshift(column.type(), options.typeOptions(),
                    settings.lobMaxSizeKb());
            sql.append(PostgresWire.quoteIdentifier(column.name()))
                    .append(' ')
                    .append(pgColumnType(redshiftType));
            if (!column.nullable()) {
                sql.append(" NOT NULL");
            }
        }
        List<SourceColumn> primaryKey = table.primaryKey();
        if (!primaryKey.isEmpty()) {
            sql.append(", PRIMARY KEY (");
            for (int i = 0; i < primaryKey.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(PostgresWire.quoteIdentifier(primaryKey.get(i).name()));
            }
            sql.append(')');
        }
        sql.append(')');
        return sql.toString();
    }

    /** PostgreSQL-backed Redshift containers do not define the {@code NVARCHAR} alias for {@code VARCHAR}. */
    private static String pgColumnType(String redshiftType) {
        if (redshiftType.startsWith("NVARCHAR(")) {
            return "VARCHAR(" + redshiftType.substring("NVARCHAR(".length());
        }
        return redshiftType;
    }

    private static void execute(Connection conn, String sql) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.execute(sql);
        }
    }
}
