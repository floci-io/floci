package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import io.floci.aws.services.s3.S3Requests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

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

    public void prepareTable(Connection conn, TargetTable table, TaskSettings settings,
                             RedshiftEndpointOptions options) throws SQLException {
        String qualifiedSchema = PostgresWire.quoteIdentifier(table.schema());
        String qualifiedTable = qualifiedSchema + "." + PostgresWire.quoteIdentifier(table.table());
        execute(conn, "CREATE SCHEMA IF NOT EXISTS " + qualifiedSchema);
        switch (settings.targetTablePrepMode()) {
            case TaskSettings.DROP_AND_CREATE -> {
                execute(conn, "DROP TABLE IF EXISTS " + qualifiedTable);
                execute(conn, createTableSql(qualifiedTable, false, table, settings, options));
                recordDefinedKey(conn, qualifiedTable, table);
            }
            case TaskSettings.TRUNCATE_BEFORE_LOAD -> {
                if (createIfAbsent(conn, qualifiedTable, table, settings, options)) {
                    recordDefinedKey(conn, qualifiedTable, table);
                }
                execute(conn, "TRUNCATE TABLE " + qualifiedTable);
            }
            case TaskSettings.DO_NOTHING -> {
                if (createIfAbsent(conn, qualifiedTable, table, settings, options)) {
                    recordDefinedKey(conn, qualifiedTable, table);
                }
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported TargetTablePrepMode: " + settings.targetTablePrepMode());
        }
    }

    /**
     * Loads {@code keys}, whose rows have the columns of {@code table} that come from the source, in order. A column
     * a rule adds is left out of the {@code COPY} and so is {@code NULL}.
     */
    public void copyFiles(Connection conn, String accountId, String taskArn, TargetTable table,
                          List<String> keys, RedshiftEndpointOptions options, BooleanSupplier stopRequested)
            throws SQLException, StageCancelledException {
        if (keys.isEmpty()) {
            return;
        }
        String roleArn = options.serviceAccessRoleArn();
        RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                S3Requests.action(S3Requests.listing(options.bucketName(), null)), options.bucketName(), null,
                "list");
        for (String key : keys) {
            RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                    S3Requests.action(S3Requests.objectRead(options.bucketName(), key)), options.bucketName(), key,
                    "load");
        }
        List<String> columns = table.columns().stream()
                .filter(column -> column.sourceName() != null)
                .map(TargetColumn::name)
                .toList();
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            for (String key : keys) {
                if (stopRequested.getAsBoolean()) {
                    rollbackQuietly(conn, null);
                    throw new StageCancelledException();
                }
                RedshiftRoleAccess.RoleSession credentials = RedshiftRoleAccess.roleExists(roleArn, iamService)
                        ? RedshiftRoleAccess.resolveRoleSession(roleArn, iamService, RedshiftRoleCaller.NO_CLUSTER, LOAD_CREDENTIALS_TTL)
                        : null;
                try {
                    String sql = RedshiftCopySqlBuilder.build(table.schema(), table.table(), columns,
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

    static String createTableSql(String qualifiedTable, boolean ifNotExists, TargetTable table,
                                 TaskSettings settings, RedshiftEndpointOptions options) {
        StringBuilder sql = new StringBuilder("CREATE TABLE ");
        if (ifNotExists) {
            sql.append("IF NOT EXISTS ");
        }
        sql.append(qualifiedTable).append(" (");
        List<TargetColumn> columns = table.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            TargetColumn column = columns.get(i);
            String redshiftType = RedshiftTargetTypes.toRedshift(column.type(), options.typeOptions(),
                    settings.lobMaxSizeKb());
            sql.append(PostgresWire.quoteIdentifier(column.name()))
                    .append(' ')
                    .append(pgColumnType(redshiftType));
            if (!column.nullable()) {
                sql.append(" NOT NULL");
            }
        }
        List<TargetColumn> primaryKey = keyColumns(table);
        if (!primaryKey.isEmpty() && table.definedKeyName() == null) {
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

    private static List<TargetColumn> keyColumns(TargetTable table) {
        return table.columns().stream()
                .filter(column -> column.primaryKeyPosition() > 0)
                .sorted(Comparator.comparingInt(TargetColumn::primaryKeyPosition))
                .toList();
    }

    /**
     * Creates the table when it is missing and says whether this call did. DO_NOTHING and TRUNCATE_BEFORE_LOAD leave an
     * existing table's metadata alone, so only a table created here gets its key recorded.
     */
    private static boolean createIfAbsent(Connection conn, String qualifiedTable, TargetTable table,
                                          TaskSettings settings, RedshiftEndpointOptions options)
            throws SQLException {
        DatabaseMetaData metaData = conn.getMetaData();
        String escape = metaData.getSearchStringEscape();
        boolean exists;
        try (ResultSet tables = metaData.getTables(null, literalPattern(table.schema(), escape),
                literalPattern(table.table(), escape), new String[] {"TABLE"})) {
            exists = tables.next();
        }
        if (!exists) {
            execute(conn, createTableSql(qualifiedTable, true, table, settings, options));
        }
        return !exists;
    }

    /** {@code getTables} takes LIKE patterns, in which {@code _} and {@code %} stand for other characters. */
    private static String literalPattern(String name, String escape) {
        return name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    /**
     * Records a key a {@code define-primary-key} rule gave a table this run created. Redshift does not enforce a key,
     * which a PostgreSQL-backed table cannot say, so it is kept as the table's comment and rows that repeat a key still
     * load.
     */
    private static void recordDefinedKey(Connection conn, String qualifiedTable, TargetTable table)
            throws SQLException {
        if (table.definedKeyName() == null) {
            return;
        }
        String columns = keyColumns(table).stream().map(TargetColumn::name).collect(Collectors.joining(", "));
        execute(conn, "COMMENT ON TABLE " + qualifiedTable + " IS "
                + PostgresWire.quoteLiteral("primary key " + table.definedKeyName() + " (" + columns
                + "), informational as in Redshift"));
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
