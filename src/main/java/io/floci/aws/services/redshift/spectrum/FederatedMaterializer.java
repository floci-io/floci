package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.redshift.spectrum.ExternalMetadataWriter.FederatedColumnMetadata;
import io.floci.aws.services.redshift.spectrum.ExternalMetadataWriter.FederatedTableMetadata;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Materializes tables from a federated RDS or Aurora database into the Redshift cluster's PostgreSQL backend,
 * and refreshes {@code SVV_EXTERNAL_TABLES} and {@code SVV_EXTERNAL_COLUMNS}. A PostgreSQL source is read
 * inside a {@code READ ONLY REPEATABLE READ} transaction and a MySQL source inside a
 * {@code READ ONLY READ COMMITTED} one, the isolation levels Redshift uses.
 */
@ApplicationScoped
public class FederatedMaterializer {
    private static final Logger LOG = Logger.getLogger(FederatedMaterializer.class);
    private static final int FETCH_SIZE = 500;
    // Connector/J buffers a whole result set unless the fetch size is Integer.MIN_VALUE, which streams it row by row.
    private static final int MYSQL_STREAMING_FETCH_SIZE = Integer.MIN_VALUE;
    private static final int QUERY_TIMEOUT_SECONDS = 30;
    private static final long LOCK_TIMEOUT_SECONDS = 30;
    private static final long DEFAULT_MAX_ROWS = 1_000_000L;
    // The statement timeout covers only executeQuery: the rows that feed COPY are read afterwards, so the whole
    // load of one query's tables runs against this deadline too.
    private static final Duration DEFAULT_LOAD_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_IDENTIFIER_BYTES = 63;
    private static final String COPY_OPTIONS = "FROM STDIN (FORMAT csv, NULL '\\N')";
    private static final String POSTGRES_BEGIN_SQL = "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY";
    private static final String MYSQL_BEGIN_SQL = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY";
    private static final String MYSQL_CATALOG_SQL = """
            SELECT c.TABLE_NAME, t.TABLE_TYPE, c.COLUMN_NAME, c.DATA_TYPE, c.COLUMN_TYPE, c.IS_NULLABLE,
                   c.CHARACTER_MAXIMUM_LENGTH, c.NUMERIC_PRECISION, c.NUMERIC_SCALE, c.CHARACTER_OCTET_LENGTH
            FROM information_schema.COLUMNS c
            JOIN information_schema.TABLES t
              ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME
            WHERE c.TABLE_SCHEMA = ?
            ORDER BY c.TABLE_NAME, c.ORDINAL_POSITION
            """;
    private static final String POSTGRES_CATALOG_SQL = """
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
    private final long maxRows;
    private final Duration loadTimeout;
    private final ConcurrentHashMap<String, String> schemaSignatures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Map<String, String>> pendingSignatures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Set<String>> transactionLoadedTables = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    private record TableSpec(String tableName, String tableType, List<FederatedColumn> columns) { }

    record StagedTable(String key, String definitions, String stagingTable, String targetTable,
                               boolean refillInPlace) { }

    @Inject
    public FederatedMaterializer(FederatedTargetResolver targetResolver,
                                 ExternalMetadataWriter metadataWriter,
                                 EmulatorConfig config) {
        this(targetResolver, metadataWriter, config.services().redshift().spectrumMaxRows());
    }

    FederatedMaterializer(FederatedTargetResolver targetResolver,
                          ExternalMetadataWriter metadataWriter) {
        this(targetResolver, metadataWriter, DEFAULT_MAX_ROWS);
    }

    FederatedMaterializer(FederatedTargetResolver targetResolver,
                          ExternalMetadataWriter metadataWriter,
                          long maxRows) {
        this(targetResolver, metadataWriter, maxRows, DEFAULT_LOAD_TIMEOUT);
    }

    FederatedMaterializer(FederatedTargetResolver targetResolver,
                          ExternalMetadataWriter metadataWriter,
                          long maxRows,
                          Duration loadTimeout) {
        this.targetResolver = Objects.requireNonNull(targetResolver, "targetResolver must not be null");
        this.metadataWriter = Objects.requireNonNull(metadataWriter, "metadataWriter must not be null");
        this.maxRows = maxRows;
        this.loadTimeout = Objects.requireNonNull(loadTimeout, "loadTimeout must not be null");
    }

    private FederatedMaterializer() {
        this.targetResolver = null;
        this.metadataWriter = null;
        this.maxRows = DEFAULT_MAX_ROWS;
        this.loadTimeout = DEFAULT_LOAD_TIMEOUT;
    }

    static FederatedMaterializer unconfigured() {
        return new FederatedMaterializer() {
            @Override
            public void materialize(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                                    Set<String> tableNames, String clusterRegion) {
                throw new SpectrumSqlException("XX000", "Federated query materializer is not configured");
            }
        };
    }

    public void materialize(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                            Set<String> tableNames, String clusterRegion) {
        if (tableNames == null || tableNames.isEmpty()) {
            return;
        }
        if (binding.iamRoleArn() != null && !session.iamRoleArns().contains(binding.iamRoleArn())) {
            throw new SpectrumSqlException("42501",
                    "IAM Role '" + binding.iamRoleArn() + "' is not associated with the Redshift cluster");
        }
        List<String> orderedTables = new ArrayList<>(tableNames);
        Collections.sort(orderedTables);
        Object txKey = transactionKey(backend);
        if (session.inTransaction()) {
            Set<String> alreadyLoaded = transactionLoadedTables.getOrDefault(txKey, Set.of());
            orderedTables.removeIf(table -> alreadyLoaded.contains(
                    tableKey(session.clusterKey(), session.databaseName(), binding.schemaName(), table)));
            if (orderedTables.isEmpty()) {
                return;
            }
        }

        ResolvedBackend target = targetResolver.resolve(binding, session.roleCaller(), clusterRegion);
        try (BackendConnection handle = targetResolver.openConnection(target)) {
            Connection connection = handle.connection();
            connection.setAutoCommit(false);
            try {
                try (Statement tx = connection.createStatement()) {
                    tx.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                    tx.execute(isMysql(binding) ? MYSQL_BEGIN_SQL : POSTGRES_BEGIN_SQL);
                }
                Map<String, TableSpec> catalog = isMysql(binding)
                        ? readMysqlCatalog(connection, binding.federatedDatabase())
                        : readCatalog(connection, binding.federatedSchema());
                for (String tableName : orderedTables) {
                    if (!catalog.containsKey(tableName)) {
                        throw new SpectrumSqlException("42P01",
                                "relation \"" + binding.schemaName() + "." + tableName + "\" does not exist");
                    }
                    requireIdentifiersFit(binding, catalog.get(tableName));
                }
                long deadline = System.nanoTime() + loadTimeout.toNanos();
                materializeTables(backend, session, binding, connection, orderedTables, catalog, txKey, deadline);
            } finally {
                rollbackQuietly(connection);
            }
        } catch (SQLException exception) {
            throw new SpectrumReadException("58030",
                    "Federated " + binding.engine().displayName() + " query failed for schema \""
                            + binding.schemaName() + "\": "
                            + exception.getMessage(), exception);
        }
    }

    private void materializeTables(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                                   Connection connection, List<String> orderedTables, Map<String, TableSpec> catalog,
                                   Object txKey, long deadline) throws SQLException {
        List<ReentrantLock> acquired = new ArrayList<>(orderedTables.size());
        List<String> createdStagings = new ArrayList<>(orderedTables.size());
        try {
            for (String tableName : orderedTables) {
                String key = tableKey(session.clusterKey(), session.databaseName(), binding.schemaName(), tableName);
                ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
                acquireLock(lock, binding.schemaName() + "." + tableName);
                acquired.add(lock);
            }
            List<StagedTable> staged = new ArrayList<>(orderedTables.size());
            for (String tableName : orderedTables) {
                TableSpec spec = catalog.get(tableName);
                StagedTable stagedTable = stageTable(backend, session, binding, connection, spec, createdStagings,
                        deadline);
                staged.add(stagedTable);
            }
            // Swap all tables of the query in one backend command so multi-table joins observe one snapshot.
            backend.execute(swapSql(staged));
            createdStagings.clear();
            metadataWriter.refreshFederated(backend, binding, toMetadata(catalog));

            boolean publishImmediately = !session.inTransaction() && backend.permitsCachePublication();
            for (StagedTable entry : staged) {
                if (publishImmediately) {
                    schemaSignatures.put(entry.key(), entry.definitions());
                } else {
                    pendingSignatures.computeIfAbsent(txKey, ignored -> new ConcurrentHashMap<>())
                            .put(entry.key(), entry.definitions());
                }
                if (session.inTransaction()) {
                    transactionLoadedTables.computeIfAbsent(txKey, ignored -> ConcurrentHashMap.newKeySet())
                            .add(entry.key());
                }
            }
        } catch (RuntimeException | SQLException exception) {
            for (String staging : createdStagings) {
                try {
                    backend.execute("DROP TABLE IF EXISTS " + staging);
                } catch (RuntimeException cleanupFailure) {
                    LOG.warnv(cleanupFailure, "Could not drop federated staging table {0}", staging);
                }
            }
            throw exception;
        } finally {
            for (int i = acquired.size() - 1; i >= 0; i--) {
                acquired.get(i).unlock();
            }
        }
    }

    static String swapSql(List<StagedTable> staged) {
        List<String> statements = new ArrayList<>(staged.size() * 4);
        for (StagedTable entry : staged) {
            if (entry.refillInPlace()) {
                statements.add("CREATE TABLE IF NOT EXISTS " + entry.targetTable() + " (" + entry.definitions() + ")");
                statements.add("TRUNCATE " + entry.targetTable());
            } else {
                statements.add("DROP TABLE IF EXISTS " + entry.targetTable());
                statements.add("CREATE TABLE " + entry.targetTable() + " (" + entry.definitions() + ")");
            }
            statements.add("INSERT INTO " + entry.targetTable() + " SELECT * FROM " + entry.stagingTable());
            statements.add("DROP TABLE " + entry.stagingTable());
        }
        return String.join("; ", statements);
    }

    private StagedTable stageTable(BackendSql backend, SpectrumSession session, FederatedSchemaBinding binding,
                                   Connection connection, TableSpec spec, List<String> createdStagings,
                                   long deadline)
            throws SQLException {
        String key = tableKey(session.clusterKey(), session.databaseName(), binding.schemaName(), spec.tableName());
        List<FederatedColumn> columns = spec.columns();
        String definitions = columns.stream().map(FederatedColumn::columnDefinition)
                .reduce((left, right) -> left + ", " + right).orElse("");
        String qualifiedTarget = PostgresWire.quoteIdentifier(binding.schemaName())
                + "." + PostgresWire.quoteIdentifier(spec.tableName());
        String selectColumns = columns.stream().map(FederatedColumn::selectExpression)
                .reduce((left, right) -> left + ", " + right).orElse("*");
        String source = isMysql(binding)
                ? FederatedMysqlTypes.quote(binding.federatedDatabase()) + "."
                        + FederatedMysqlTypes.quote(spec.tableName())
                : PostgresWire.quoteIdentifier(binding.federatedSchema()) + "."
                        + PostgresWire.quoteIdentifier(spec.tableName());
        String selectSql = "SELECT " + selectColumns + " FROM " + source;

        String stagingName = "floci_fed_stg_" + UUID.randomUUID().toString().replace("-", "");
        String staging = "pg_temp." + PostgresWire.quoteIdentifier(stagingName);
        backend.execute("CREATE TEMP TABLE " + PostgresWire.quoteIdentifier(stagingName) + " (" + definitions + ")");
        createdStagings.add(staging);

        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setFetchSize(isMysql(binding) ? MYSQL_STREAMING_FETCH_SIZE : FETCH_SIZE);
            try (ResultSet resultSet = statement.executeQuery(selectSql);
                 ResultSetCsvInputStream csv = new ResultSetCsvInputStream(resultSet, columns, maxRows,
                         binding.schemaName() + "." + spec.tableName(), deadline, loadTimeout)) {
                try {
                    backend.copyIn("COPY " + staging + " " + COPY_OPTIONS, csv);
                } catch (RuntimeException exception) {
                    if (isMysql(binding)) {
                        // Closing a streaming Connector/J result set reads every remaining row first; dropping
                        // the connection discards them, so a load that failed part way stops at once.
                        abortQuietly(connection);
                    }
                    throw exception;
                }
            }
        }
        boolean refillInPlace = definitions.equals(currentSignature(backend, key));
        return new StagedTable(key, definitions, staging, qualifiedTarget, refillInPlace);
    }

    private String currentSignature(BackendSql backend, String key) {
        Map<String, String> pending = pendingSignatures.get(transactionKey(backend));
        if (pending != null) {
            String staged = pending.get(key);
            if (staged != null) {
                return staged;
            }
        }
        return schemaSignatures.get(key);
    }

    public List<String> dropTableStatements(String clusterKey, String databaseName, String schemaName) {
        String prefix = schemaPrefix(clusterKey, databaseName, schemaName);
        String quotedSchema = PostgresWire.quoteIdentifier(schemaName);
        Set<String> keys = new LinkedHashSet<>();
        for (String key : schemaSignatures.keySet()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        for (Map<String, String> pending : pendingSignatures.values()) {
            for (String key : pending.keySet()) {
                if (key.startsWith(prefix)) {
                    keys.add(key);
                }
            }
        }
        List<String> statements = new ArrayList<>(keys.size());
        for (String key : keys) {
            String tableName = URLDecoder.decode(key.substring(prefix.length()), StandardCharsets.UTF_8);
            statements.add("DROP TABLE IF EXISTS " + quotedSchema + "."
                    + PostgresWire.quoteIdentifier(tableName) + " RESTRICT");
        }
        return statements;
    }

    public void finishCycle(BackendSql backend) {
        Object txKey = transactionKey(backend);
        pendingSignatures.remove(txKey);
        transactionLoadedTables.remove(txKey);
    }

    public void finishCycle(BackendSql backend, boolean committed) {
        Object txKey = transactionKey(backend);
        transactionLoadedTables.remove(txKey);
        Map<String, String> completed = pendingSignatures.remove(txKey);
        if (!committed || completed == null) {
            return;
        }
        completed.forEach((key, definitions) -> {
            ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
            lock.lock();
            try {
                schemaSignatures.put(key, definitions);
            } finally {
                lock.unlock();
            }
        });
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
                    pendingSignatures.values().forEach(pending -> {
                        String staged = pending.remove(oldKey);
                        if (staged != null) {
                            pending.put(newKey, staged);
                        } else {
                            pending.remove(newKey);
                        }
                    });
                    transactionLoadedTables.values().forEach(loaded -> {
                        if (loaded.remove(oldKey)) {
                            loaded.add(newKey);
                        }
                    });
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
                    pendingSignatures.values().forEach(pending -> pending.remove(key));
                    transactionLoadedTables.values().forEach(loaded -> loaded.remove(key));
                } finally {
                    lock.unlock();
                }
            }
        });
    }

    private Map<String, TableSpec> readCatalog(Connection connection, String sourceSchema) throws SQLException {
        Map<String, List<FederatedColumn>> columnsByTable = new LinkedHashMap<>();
        Map<String, String> typesByTable = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(POSTGRES_CATALOG_SQL)) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setString(1, sourceSchema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String tableName = rows.getString(1);
                    String relkind = rows.getString(2);
                    String tableType = "v".equals(relkind) || "m".equals(relkind) ? "VIEW" : "TABLE";
                    typesByTable.putIfAbsent(tableName, tableType);
                    FederatedPostgresTypes.SourceColumn source = new FederatedPostgresTypes.SourceColumn(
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
        return toSpecs(columnsByTable, typesByTable);
    }

    private Map<String, TableSpec> readMysqlCatalog(Connection connection, String database) throws SQLException {
        Map<String, List<FederatedColumn>> columnsByTable = new LinkedHashMap<>();
        Map<String, String> typesByTable = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(MYSQL_CATALOG_SQL)) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setString(1, database);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String tableName = rows.getString(1);
                    String tableType = rows.getString(2);
                    typesByTable.putIfAbsent(tableName,
                            tableType != null && tableType.toUpperCase(Locale.ROOT).contains("VIEW") ? "VIEW" : "TABLE");
                    FederatedMysqlTypes.SourceColumn source = new FederatedMysqlTypes.SourceColumn(
                            rows.getString(3),
                            rows.getString(4),
                            rows.getString(5),
                            longOrNull(rows.getObject(7)),
                            longOrNull(rows.getObject(10)),
                            longOrNull(rows.getObject(8)),
                            longOrNull(rows.getObject(9)),
                            "YES".equalsIgnoreCase(rows.getString(6)));
                    columnsByTable.computeIfAbsent(tableName, ignored -> new ArrayList<>())
                            .add(FederatedMysqlTypes.map(source));
                }
            }
        }
        return toSpecs(columnsByTable, typesByTable);
    }

    private static Long longOrNull(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static boolean isMysql(FederatedSchemaBinding binding) {
        return binding.engine() == FederatedEngine.MYSQL;
    }

    private static Map<String, TableSpec> toSpecs(Map<String, List<FederatedColumn>> columnsByTable,
                                                  Map<String, String> typesByTable) {
        Map<String, TableSpec> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<FederatedColumn>> entry : columnsByTable.entrySet()) {
            String tableName = entry.getKey();
            result.put(tableName, new TableSpec(tableName, typesByTable.get(tableName), entry.getValue()));
        }
        return result;
    }

    private static void acquireLock(ReentrantLock lock, String label) {
        try {
            if (!lock.tryLock(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new SpectrumReadException("58030",
                        "Timed out waiting to load federated table \"" + label + "\"");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpectrumReadException("58030",
                    "Interrupted while waiting to load federated table \"" + label + "\"", exception);
        }
    }

    private static Object transactionKey(BackendSql backend) {
        Object connection = backend.connectionKey();
        return connection != null ? connection : backend;
    }

    private static List<FederatedTableMetadata> toMetadata(Map<String, TableSpec> catalog) {
        List<FederatedTableMetadata> tables = new ArrayList<>(catalog.size());
        for (TableSpec spec : catalog.values()) {
            List<FederatedColumnMetadata> columns = new ArrayList<>(spec.columns().size());
            for (FederatedColumn column : spec.columns()) {
                columns.add(new FederatedColumnMetadata(column.name(), column.redshiftType(), column.nullable()));
            }
            tables.add(new FederatedTableMetadata(spec.tableName(), spec.tableType(), columns));
        }
        return tables;
    }

    /**
     * PostgreSQL truncates an identifier longer than 63 bytes, so two source tables or columns that differ only
     * past that point would land in the same local relation or column. MySQL allows 64 characters.
     */
    private static void requireIdentifiersFit(FederatedSchemaBinding binding, TableSpec spec) {
        String label = binding.schemaName() + "." + spec.tableName();
        requireIdentifierFits(spec.tableName(), "table \"" + label + "\"");
        for (FederatedColumn column : spec.columns()) {
            requireIdentifierFits(column.name(), "column \"" + column.name() + "\" of federated table \""
                    + label + "\"");
        }
    }

    private static void requireIdentifierFits(String identifier, String description) {
        if (identifier.getBytes(StandardCharsets.UTF_8).length > MAX_IDENTIFIER_BYTES) {
            throw new SpectrumSqlException("42622", "The name of " + description + " is longer than "
                    + MAX_IDENTIFIER_BYTES + " bytes, which the cluster cannot hold without truncating it");
        }
    }

    private static void abortQuietly(Connection connection) {
        try {
            connection.abort(Runnable::run);
        } catch (SQLException | RuntimeException exception) {
            LOG.debugv(exception, "Could not abort federated source connection");
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            LOG.debug("Ignoring rollback failure on read-only federated source connection");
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

    /** Streams a JDBC {@link ResultSet} as UTF-8 PostgreSQL CSV one row at a time without buffering the table. */
    private static final class ResultSetCsvInputStream extends InputStream {
        private final ResultSet resultSet;
        private final List<FederatedColumn> columns;
        private final long maxRows;
        private final String tableLabel;
        private final long deadline;
        private final Duration loadTimeout;
        private final StringBuilder rowBuffer = new StringBuilder(256);
        private byte[] currentBytes = new byte[0];
        private int offset;
        private long rowCount;
        private boolean eof;

        ResultSetCsvInputStream(ResultSet resultSet, List<FederatedColumn> columns, long maxRows, String tableLabel,
                                long deadline, Duration loadTimeout) {
            this.resultSet = resultSet;
            this.columns = columns;
            this.maxRows = maxRows;
            this.tableLabel = tableLabel;
            this.deadline = deadline;
            this.loadTimeout = loadTimeout;
        }

        @Override
        public void close() {
            // ResultSet is closed by the caller's try-with-resources.
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int count = read(single, 0, 1);
            return count == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!ensureBytes()) {
                return -1;
            }
            int available = currentBytes.length - offset;
            int toCopy = Math.min(len, available);
            System.arraycopy(currentBytes, offset, target, off, toCopy);
            offset += toCopy;
            return toCopy;
        }

        private boolean ensureBytes() throws IOException {
            if (offset < currentBytes.length) {
                return true;
            }
            if (eof) {
                return false;
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new SpectrumReadException("57014", "Loading federated table \"" + tableLabel
                        + "\" exceeded the " + loadTimeout.toSeconds() + " second federated load timeout");
            }
            try {
                if (!resultSet.next()) {
                    eof = true;
                    return false;
                }
                rowCount++;
                if (rowCount > maxRows) {
                    throw new SpectrumReadException("58030",
                            "Federated table \"" + tableLabel + "\" exceeds configured row limit");
                }
                rowBuffer.setLength(0);
                for (int i = 0; i < columns.size(); i++) {
                    if (i > 0) {
                        rowBuffer.append(',');
                    }
                    appendCsvField(rowBuffer, resultSet.getObject(i + 1), columns.get(i));
                }
                rowBuffer.append('\n');
                currentBytes = rowBuffer.toString().getBytes(StandardCharsets.UTF_8);
                offset = 0;
                return true;
            } catch (SQLException exception) {
                throw new IOException("Failed reading federated source row", exception);
            }
        }

        private static void appendCsvField(StringBuilder out, Object value, FederatedColumn column) {
            if (value == null) {
                out.append("\\N");
                return;
            }
            if (value instanceof Boolean bool) {
                out.append(bool ? 't' : 'f');
                return;
            }
            if (value instanceof Number) {
                out.append(value);
                return;
            }
            String text = value.toString();
            if (column.redshiftType().startsWith("VARCHAR")
                    && text.getBytes(StandardCharsets.UTF_8).length > FederatedPostgresTypes.MAX_VARCHAR_BYTES) {
                throw new SpectrumSqlException("22001", "value too long for type character varying("
                        + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")");
            }
            if ("TIME".equals(column.redshiftType()) && !FederatedMysqlTypes.timeInRange(text)) {
                throw new SpectrumSqlException("22008", "time value \"" + text + "\" of column \"" + column.name()
                        + "\" is out of range (00:00:00 - 24:00:00)");
            }
            if (needsQuotes(text)) {
                out.append('"');
                for (int i = 0; i < text.length(); i++) {
                    char ch = text.charAt(i);
                    if (ch == '"') {
                        out.append("\"\"");
                    } else {
                        out.append(ch);
                    }
                }
                out.append('"');
            } else {
                out.append(text);
            }
        }

        private static boolean needsQuotes(String text) {
            if ("\\N".equals(text) || "\\.".equals(text)) {
                return true;
            }
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == ',' || ch == '"' || ch == '\n' || ch == '\r') {
                    return true;
                }
            }
            return false;
        }
    }
}
