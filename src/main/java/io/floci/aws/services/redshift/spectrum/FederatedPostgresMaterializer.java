package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.redshift.spectrum.ExternalMetadataWriter.FederatedColumnMetadata;
import io.floci.aws.services.redshift.spectrum.ExternalMetadataWriter.FederatedTableMetadata;
import io.floci.aws.services.redshift.spectrum.FederatedPostgresTypes.MappedColumn;
import io.floci.aws.services.redshift.spectrum.FederatedPostgresTypes.SourceColumn;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.JdbcHandle;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Materializes tables from a federated RDS/Aurora PostgreSQL database into the Redshift cluster's
 * PostgreSQL backend inside a {@code READ ONLY REPEATABLE READ} transaction, and refreshes
 * {@code SVV_EXTERNAL_TABLES} and {@code SVV_EXTERNAL_COLUMNS}.
 */
@ApplicationScoped
public class FederatedPostgresMaterializer {
    private static final Logger LOG = Logger.getLogger(FederatedPostgresMaterializer.class);
    private static final int INSERT_BATCH_SIZE = 500;
    private static final long LOCK_TIMEOUT_SECONDS = 30;
    private static final String CATALOG_SQL = """
            SELECT c.relname, c.relkind, a.attname, t.typname, t.typtype, t.typcategory,
                   pg_catalog.format_type(a.atttypid, a.atttypmod) AS formatted_type,
                   NOT a.attnotnull AS is_nullable
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            WHERE n.nspname = ?
              AND c.relkind IN ('r', 'p', 'v', 'm')
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY c.relname, a.attnum
            """;

    private final FederatedTargetResolver targetResolver;
    private final ExternalMetadataWriter metadataWriter;
    private final ConcurrentHashMap<String, String> schemaSignatures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    private record TableSpec(String tableName, String tableType, List<MappedColumn> columns) { }

    @Inject
    public FederatedPostgresMaterializer(FederatedTargetResolver targetResolver,
                                       ExternalMetadataWriter metadataWriter) {
        this.targetResolver = targetResolver;
        this.metadataWriter = metadataWriter;
    }

    public void materialize(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                            Set<String> tableNames, String clusterRegion) {
        if (tableNames == null || tableNames.isEmpty()) {
            return;
        }
        ResolvedBackend target = targetResolver.resolve(binding, session.accountId(), clusterRegion);
        try (JdbcHandle handle = targetResolver.openConnection(target)) {
            Connection connection = handle.connection();
            connection.setAutoCommit(false);
            try {
                try (Statement tx = connection.createStatement()) {
                    tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                }
                Map<String, TableSpec> catalog = readCatalog(connection, binding.federatedSchema());
                List<String> orderedTables = new ArrayList<>(tableNames);
                Collections.sort(orderedTables);
                for (String tableName : orderedTables) {
                    if (!catalog.containsKey(tableName)) {
                        throw new SpectrumSqlException("42P01",
                                "relation \"" + binding.schemaName() + "." + tableName + "\" does not exist");
                    }
                }
                for (String tableName : orderedTables) {
                    TableSpec spec = catalog.get(tableName);
                    materializeTable(backend, session, binding, connection, spec);
                }
                metadataWriter.refreshFederated(backend, binding, toMetadata(catalog));
            } finally {
                rollbackQuietly(connection);
            }
        } catch (SQLException exception) {
            throw new SpectrumReadException("58030",
                    "Federated PostgreSQL query failed for schema \"" + binding.schemaName() + "\": "
                            + exception.getMessage(), exception);
        }
    }

    public List<String> dropTableStatements(String clusterKey, String databaseName, String schemaName) {
        String prefix = schemaPrefix(clusterKey, databaseName, schemaName);
        String quotedSchema = PostgresWire.quoteIdentifier(schemaName);
        List<String> statements = new ArrayList<>();
        for (String key : schemaSignatures.keySet()) {
            if (key.startsWith(prefix)) {
                String tableName = URLDecoder.decode(key.substring(prefix.length()), StandardCharsets.UTF_8);
                statements.add("DROP TABLE IF EXISTS " + quotedSchema + "." + PostgresWire.quoteIdentifier(tableName));
            }
        }
        return statements;
    }

    public void forgetSchema(String clusterKey, String databaseName, String schemaName) {
        String prefix = schemaPrefix(clusterKey, databaseName, schemaName);
        forgetMatching(key -> key.startsWith(prefix));
    }

    public void forgetCluster(String clusterKey) {
        String prefix = clusterPrefix(clusterKey);
        forgetMatching(key -> key.startsWith(prefix));
    }

    public void renameDatabase(String clusterKey, String from, String to) {
        if (from.equals(to)) {
            return;
        }
        String oldPrefix = databasePrefix(clusterKey, from);
        String newPrefix = databasePrefix(clusterKey, to);
        List<String> keys = locks.keySet().stream().filter(key -> key.startsWith(oldPrefix)).toList();
        for (String oldKey : keys) {
            String newKey = newPrefix + oldKey.substring(oldPrefix.length());
            ReentrantLock oldLock = locks.computeIfAbsent(oldKey, ignored -> new ReentrantLock());
            ReentrantLock newLock = locks.computeIfAbsent(newKey, ignored -> new ReentrantLock());
            ReentrantLock first = oldKey.compareTo(newKey) < 0 ? oldLock : newLock;
            ReentrantLock second = first == oldLock ? newLock : oldLock;
            first.lock();
            try {
                second.lock();
                try {
                    String signature = schemaSignatures.remove(oldKey);
                    if (signature != null) {
                        schemaSignatures.put(newKey, signature);
                    } else {
                        schemaSignatures.remove(newKey);
                    }
                } finally {
                    second.unlock();
                }
            } finally {
                first.unlock();
            }
        }
    }

    private void forgetMatching(Predicate<String> matches) {
        locks.forEach((key, lock) -> {
            if (matches.test(key)) {
                lock.lock();
                try {
                    schemaSignatures.remove(key);
                } finally {
                    lock.unlock();
                }
            }
        });
    }

    private Map<String, TableSpec> readCatalog(Connection connection, String sourceSchema) throws SQLException {
        Map<String, List<MappedColumn>> columnsByTable = new LinkedHashMap<>();
        Map<String, String> typesByTable = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(CATALOG_SQL)) {
            statement.setString(1, sourceSchema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String tableName = rows.getString(1);
                    String relkind = rows.getString(2);
                    String tableType = "v".equals(relkind) || "m".equals(relkind) ? "VIEW" : "TABLE";
                    typesByTable.putIfAbsent(tableName, tableType);
                    SourceColumn source = new SourceColumn(
                            rows.getString(3),
                            rows.getString(4),
                            rows.getString(5),
                            rows.getString(6),
                            rows.getString(7),
                            rows.getBoolean(8));
                    columnsByTable.computeIfAbsent(tableName, ignored -> new ArrayList<>())
                            .add(FederatedPostgresTypes.map(source));
                }
            }
        }
        Map<String, TableSpec> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<MappedColumn>> entry : columnsByTable.entrySet()) {
            String tableName = entry.getKey();
            result.put(tableName, new TableSpec(tableName, typesByTable.get(tableName), entry.getValue()));
        }
        return result;
    }

    private void materializeTable(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                                  Connection connection, TableSpec spec) throws SQLException {
        String key = tableKey(session.clusterKey(), session.databaseName(), binding.schemaName(), spec.tableName());
        ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
        acquireLock(lock, session.inTransaction(), binding.schemaName() + "." + spec.tableName());
        try {
            List<MappedColumn> columns = spec.columns();
            String definitions = columns.stream().map(MappedColumn::columnDefinition)
                    .reduce((left, right) -> left + ", " + right).orElse("");
            String qualifiedTarget = PostgresWire.quoteIdentifier(binding.schemaName())
                    + "." + PostgresWire.quoteIdentifier(spec.tableName());
            String selectColumns = columns.stream().map(MappedColumn::selectExpression)
                    .reduce((left, right) -> left + ", " + right).orElse("*");
            String selectSql = "SELECT " + selectColumns + " FROM "
                    + PostgresWire.quoteIdentifier(binding.federatedSchema())
                    + "." + PostgresWire.quoteIdentifier(spec.tableName());

            List<List<String>> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(selectSql)) {
                while (resultSet.next()) {
                    List<String> row = new ArrayList<>(columns.size());
                    for (int index = 0; index < columns.size(); index++) {
                        row.add(formatLiteral(resultSet.getObject(index + 1), columns.get(index)));
                    }
                    rows.add(row);
                }
            }

            boolean refillInPlace = definitions.equals(schemaSignatures.get(key));
            StringBuilder sql = new StringBuilder();
            if (refillInPlace) {
                sql.append("CREATE TABLE IF NOT EXISTS ").append(qualifiedTarget)
                        .append(" (").append(definitions).append("); ")
                        .append("TRUNCATE ").append(qualifiedTarget).append(';');
            } else {
                sql.append("DROP TABLE IF EXISTS ").append(qualifiedTarget).append("; ")
                        .append("CREATE TABLE ").append(qualifiedTarget)
                        .append(" (").append(definitions).append(");");
            }
            if (!rows.isEmpty()) {
                String insertPrefix = " INSERT INTO " + qualifiedTarget + " VALUES ";
                for (int start = 0; start < rows.size(); start += INSERT_BATCH_SIZE) {
                    int end = Math.min(start + INSERT_BATCH_SIZE, rows.size());
                    sql.append(insertPrefix);
                    for (int rowIndex = start; rowIndex < end; rowIndex++) {
                        if (rowIndex > start) {
                            sql.append(", ");
                        }
                        sql.append('(').append(String.join(", ", rows.get(rowIndex))).append(')');
                    }
                    sql.append(';');
                }
            }
            // Execute DDL + all INSERT batches in a single implicit transaction so concurrent readers
            // never see a truncated/empty table and a failed insert rolls back the truncate/drop.
            backend.execute(sql.toString());

            if (!session.inTransaction() && backend.permitsCachePublication()) {
                schemaSignatures.put(key, definitions);
            }
        } finally {
            lock.unlock();
        }
    }

    private static void acquireLock(ReentrantLock lock, boolean inTransaction, String label) {
        try {
            if (inTransaction) {
                if (!lock.tryLock(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new SpectrumReadException("58030",
                            "Timed out waiting to load federated table \"" + label + "\"");
                }
            } else {
                lock.lockInterruptibly();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpectrumReadException("58030",
                    "Interrupted while waiting to load federated table \"" + label + "\"", exception);
        }
    }

    private static String formatLiteral(Object value, MappedColumn column) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof byte[] bytes) {
            return "decode('" + HexFormat.of().formatHex(bytes) + "', 'hex')::pg_catalog.varbyte";
        }
        if (value instanceof Boolean bool) {
            return bool ? "TRUE" : "FALSE";
        }
        if (value instanceof Float f) {
            return Float.isFinite(f) ? Float.toString(f) : PostgresWire.quoteLiteral(Float.toString(f));
        }
        if (value instanceof Double d) {
            return Double.isFinite(d) ? Double.toString(d) : PostgresWire.quoteLiteral(Double.toString(d));
        }
        if (value instanceof Number) {
            return value.toString();
        }
        String text = value.toString();
        if (column.redshiftType().startsWith("VARCHAR")
                && text.getBytes(StandardCharsets.UTF_8).length > FederatedPostgresTypes.MAX_VARCHAR_BYTES) {
            throw new SpectrumSqlException("22001", "value too long for type character varying("
                    + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")");
        }
        return PostgresWire.quoteLiteral(text);
    }

    private static List<FederatedTableMetadata> toMetadata(Map<String, TableSpec> catalog) {
        List<FederatedTableMetadata> tables = new ArrayList<>(catalog.size());
        for (TableSpec spec : catalog.values()) {
            List<FederatedColumnMetadata> columns = new ArrayList<>(spec.columns().size());
            for (MappedColumn column : spec.columns()) {
                columns.add(new FederatedColumnMetadata(column.name(), column.redshiftType(), column.nullable()));
            }
            tables.add(new FederatedTableMetadata(spec.tableName(), spec.tableType(), columns));
        }
        return tables;
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            LOG.debug("Ignoring rollback failure on read-only federated PostgreSQL connection");
        }
    }

    private static String encodeKeyPart(String component) {
        return URLEncoder.encode(component, StandardCharsets.UTF_8);
    }

    private static String clusterPrefix(String clusterKey) {
        return encodeKeyPart(clusterKey) + "|";
    }

    private static String databasePrefix(String clusterKey, String databaseName) {
        return clusterPrefix(clusterKey) + encodeKeyPart(databaseName) + "|";
    }

    private static String schemaPrefix(String clusterKey, String databaseName, String schemaName) {
        return databasePrefix(clusterKey, databaseName) + encodeKeyPart(schemaName) + "|";
    }

    private static String tableKey(String clusterKey, String databaseName, String schemaName, String tableName) {
        return schemaPrefix(clusterKey, databaseName, schemaName) + encodeKeyPart(tableName);
    }
}
