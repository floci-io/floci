package io.floci.aws.services.rds.integration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.integration.PostgresRedshiftTypes.MappedColumn;
import io.floci.aws.services.rds.integration.PostgresRedshiftTypes.SourceColumn;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.Integration;
import io.floci.core.docker.ContainerExec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The PostgreSQL source of an RDS zero-ETL integration: its running database, its catalog, and the logical
 * replication that carries its changes to the target.
 *
 * <p>Each destination replicates through a publication of the tables it copied and a {@code pgoutput} replication
 * slot of the same name, both in the source database. The publication names its tables rather than all of them,
 * since a publication of a table without a primary key makes the source refuse to update or delete its rows.
 */
@ApplicationScoped
public class RdsIntegrationSource {

    // Ordinary and partitioned tables, but not a partition on its own, since reading the parent reads
    // its partitions. Temporary and unlogged tables are skipped, as for a snapshot export. "key" is the
    // column's position in the primary key, 0 when it is not part of one.
    static final String CATALOG_SQL = "SELECT json_build_object('schema', n.nspname, 'table', c.relname, "
            + "'column', a.attname, 'type', t.typname, 'typtype', t.typtype, 'category', t.typcategory, "
            + "'builtin', t.typnamespace = 'pg_catalog'::regnamespace, "
            + "'element', e.typname, 'elementtype', e.typtype, "
            + "'elementbuiltin', COALESCE(e.typnamespace = 'pg_catalog'::regnamespace, false), "
            + "'formatted', format_type(a.atttypid, a.atttypmod), "
            // indkey is an int2vector, whose subscripts start at 0, so the position is counted rather than read
            // off the subscript. Limit to indnkeyatts so INCLUDE columns are not treated as primary-key columns.
            + "'key', COALESCE((SELECT k.n FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS k(att, n) "
            + "WHERE k.att = a.attnum AND k.n <= i.indnkeyatts), 0)) "
            + "FROM pg_class c "
            + "JOIN pg_namespace n ON n.oid = c.relnamespace "
            + "JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped "
            + "JOIN pg_type t ON t.oid = a.atttypid "
            + "LEFT JOIN pg_type e ON e.oid = t.typelem AND t.typcategory = 'A' "
            + "LEFT JOIN pg_index i ON i.indrelid = c.oid AND i.indisprimary "
            + "WHERE c.relkind IN ('r', 'p') AND NOT c.relispartition AND c.relpersistence = 'p' "
            + "AND n.nspname <> 'information_schema' AND n.nspname NOT LIKE 'pg\\_%' "
            + "ORDER BY n.nspname, c.relname, a.attnum";

    private static final Logger LOG = Logger.getLogger(RdsIntegrationSource.class);

    /** How long reading one batch of changes may take. */
    static final int CHANGES_READ_TIMEOUT_SECONDS = 600;
    /**
     * Maximum characters read for one staged change line ({@code lsn|hex}), guarding heap against a single huge
     * source row (~16 MiB binary message) without capping the total size of a multi-row batch.
     */
    static final int MAX_CHANGE_LINE_CHARS = 32 * 1024 * 1024;
    /** How long reading one source row's values may take. */
    static final int ROW_READ_TIMEOUT_SECONDS = 120;

    /**
     * Thrown when the source's changes cannot be read whatever the attempt: one change, or a source row read for an
     * update's unchanged values, is larger than one change may be, or that row's table or one of the columns read
     * no longer exists on the source.
     */
    static final class RowUnreadableException extends IllegalStateException {
        RowUnreadableException(String message) {
            super(message);
        }
    }

    private final RdsService rdsService;
    private final RdsContainerManager containerManager;
    private final ObjectMapper objectMapper;

    @Inject
    public RdsIntegrationSource(RdsService rdsService, RdsContainerManager containerManager,
                                ObjectMapper objectMapper) {
        this.rdsService = rdsService;
        this.containerManager = containerManager;
        this.objectMapper = objectMapper;
    }

    record Source(String containerId, String masterUsername) {}

    record SourceTable(String schema, String table, List<SourceColumn> columns, List<String> primaryKey) {

        String qualifiedName() {
            return PostgresWire.quoteIdentifier(schema) + "." + PostgresWire.quoteIdentifier(table);
        }
    }

    /** One row of a slot's changes: where the message is in the WAL, and the {@code pgoutput} message. */
    record Change(String lsn, byte[] data) {}

    /** The source's running database, started first when it was recorded without one. */
    Source source(Integration integration) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(integration.getSourceArn());
        String resource = arn.resource();
        String identifier = resource.substring(resource.indexOf(':') + 1);
        if (resource.startsWith("cluster:")) {
            DbCluster cluster = rdsService.ensureClusterBackend(identifier, arn.region());
            return requireRunning(cluster.getContainerId(), cluster.getMasterUsername(), integration);
        }
        DbInstance instance = rdsService.ensureInstanceBackend(identifier, arn.region());
        return requireRunning(instance.getContainerId(), instance.getMasterUsername(), integration);
    }

    private static Source requireRunning(String containerId, String masterUsername, Integration integration) {
        if (containerId == null || containerId.isBlank()) {
            throw new IllegalStateException("The source " + integration.getSourceArn()
                    + " has no running database to copy from.");
        }
        return new Source(containerId, masterUsername);
    }

    /** The source's tables, in schema and table order, each with its columns and its primary key in key order. */
    List<SourceTable> catalog(Source source, String sourceDatabase) {
        String output = query(source, sourceDatabase, CATALOG_SQL);
        Map<String, SourceTable> tables = new LinkedHashMap<>();
        Map<String, TreeMap<Integer, String>> keys = new LinkedHashMap<>();
        for (String line : output.split("\r?\n")) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode row = parse(line);
            String schema = JsonNodes.asText(row.path("schema"));
            String name = JsonNodes.asText(row.path("table"));
            String tableKey = schema + "\u0000" + name;
            SourceTable table = tables.computeIfAbsent(tableKey,
                    ignored -> new SourceTable(schema, name, new ArrayList<>(), new ArrayList<>()));
            String column = JsonNodes.asText(row.path("column"));
            table.columns().add(new SourceColumn(column, JsonNodes.asText(row.path("type")), JsonNodes.asText(row.path("typtype")),
                    JsonNodes.asText(row.path("category")), JsonNodes.asBoolean(row.path("builtin"), false),
                    row.path("element").isNull() ? null : JsonNodes.asText(row.path("element"), null),
                    JsonNodes.asText(row.path("elementtype"), null), JsonNodes.asBoolean(row.path("elementbuiltin"), false),
                    JsonNodes.asText(row.path("formatted"))));
            int keyPosition = JsonNodes.asInt(row.path("key"), 0);
            if (keyPosition > 0) {
                keys.computeIfAbsent(tableKey, ignored -> new TreeMap<>()).put(keyPosition, column);
            }
        }
        keys.forEach((tableKey, positions) -> tables.get(tableKey).primaryKey().addAll(positions.values()));
        return new ArrayList<>(tables.values());
    }

    /** The table's columns as Redshift takes them, or nothing when a column has a type zero-ETL does not replicate. */
    static Optional<List<MappedColumn>> mappedColumns(SourceTable table) {
        List<MappedColumn> mapped = new ArrayList<>();
        for (SourceColumn column : table.columns()) {
            Optional<MappedColumn> one = PostgresRedshiftTypes.map(column);
            if (one.isEmpty()) {
                return Optional.empty();
            }
            mapped.add(one.get());
        }
        return Optional.of(mapped);
    }

    /** Runs a query on the source database, writing its rows to {@code rows} as psql prints them. */
    void query(Source source, String sourceDatabase, String sql, OutputStream rows, int timeoutSeconds) {
        containerManager.queryPostgres(source.containerId(), source.masterUsername(), sourceDatabase, sql, rows,
                timeoutSeconds);
    }

    private String query(Source source, String sourceDatabase, String sql) {
        return containerManager.queryPostgres(source.containerId(), source.masterUsername(), sourceDatabase, sql);
    }

    /**
     * The name of the publication and the replication slot a destination replicates through: {@code zetl_}, the
     * integration id and a digest of the source database, within the 63 characters PostgreSQL allows a name.
     */
    static String replicationName(Integration integration, String sourceDatabase) {
        String id = integration.integrationId().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "_");
        if (id.length() > 40) {
            id = id.substring(0, 40);
        }
        return "zetl_" + id + "_" + Digests.sha256Hex(sourceDatabase).substring(0, 8);
    }

    /** Whether the source runs with {@code wal_level=logical}, which {@code rds.logical_replication=1} turns on. */
    boolean logicalReplicationEnabled(Source source, String sourceDatabase) {
        return "logical".equals(query(source, sourceDatabase, "SHOW wal_level").trim());
    }

    /**
     * Sets up replication of {@code tables} afresh, before they are copied: any slot and publication left by an
     * earlier load are dropped, and the publication is created before the slot, so that the slot decodes every
     * change it holds against it. Each statement runs on its own, since PostgreSQL creates a logical slot only
     * outside a transaction that has written.
     */
    void startReplication(Source source, String sourceDatabase, String name, List<SourceTable> tables) {
        dropReplication(source, sourceDatabase, name);
        StringBuilder publication = new StringBuilder("CREATE PUBLICATION ").append(name);
        for (int i = 0; i < tables.size(); i++) {
            publication.append(i == 0 ? " FOR TABLE " : ", ").append(tables.get(i).qualifiedName());
        }
        // A partitioned table's changes are published under its own name rather than its partitions'.
        publication.append(" WITH (publish_via_partition_root = true)");
        query(source, sourceDatabase, publication.toString());
        query(source, sourceDatabase, "SELECT pg_create_logical_replication_slot('" + name + "', 'pgoutput')");
    }

    /**
     * The current text of {@code columns} in the source row under the primary key {@code keys}, by column name, or
     * nothing when no row has that key. Each value is the column type's output text, as {@code pgoutput} sends it,
     * or null for SQL NULL. The row is read into memory no further than {@link #MAX_CHANGE_LINE_CHARS} bytes, the
     * most one staged change may hold. It throws {@link RowUnreadableException} for a larger row, or when the read
     * fails and the source's catalog no longer has the table or one of the columns read, as after a schema change.
     */
    Optional<Map<String, String>> currentValues(Source source, String sourceDatabase, String schema, String table,
                                                Map<String, String> keys, List<String> columns) {
        StringBuilder sql = new StringBuilder("SELECT json_build_array(");
        for (int i = 0; i < columns.size(); i++) {
            String column = PostgresWire.quoteIdentifier(columns.get(i));
            // format('%s', ...) applies the type's output function, where a cast to text may not (bpchar, bool).
            sql.append(i == 0 ? "" : ", ").append("CASE WHEN ").append(column).append(" IS NULL THEN NULL ELSE ")
                    .append("format('%s', ").append(column).append(") END");
        }
        sql.append(") FROM ").append(PostgresWire.quoteIdentifier(schema)).append('.')
                .append(PostgresWire.quoteIdentifier(table));
        String separator = " WHERE ";
        for (Map.Entry<String, String> key : keys.entrySet()) {
            sql.append(separator).append(PostgresWire.quoteIdentifier(key.getKey())).append(" = ")
                    .append(PostgresWire.quoteLiteral(key.getValue()));
            separator = " AND ";
        }
        BoundedOutputStream rows = new BoundedOutputStream(MAX_CHANGE_LINE_CHARS);
        try {
            query(source, sourceDatabase, sql.toString(), rows, ROW_READ_TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            if (!rows.isExceeded()) {
                List<String> named = new ArrayList<>(keys.keySet());
                named.addAll(columns);
                throwIfMissing(source, sourceDatabase, schema, table, named, e);
                throw e;
            }
        }
        if (rows.isExceeded()) {
            throw new RowUnreadableException("A row of " + schema + "." + table + " exceeded the "
                    + MAX_CHANGE_LINE_CHARS + "-byte limit of one change");
        }
        String output = rows.toString(StandardCharsets.UTF_8).strip();
        if (output.isEmpty()) {
            return Optional.empty();
        }
        JsonNode row = parse(output);
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            JsonNode value = row.path(i);
            values.put(columns.get(i), value.isNull() ? null : JsonNodes.asText(value));
        }
        return Optional.of(values);
    }

    boolean slotExists(Source source, String sourceDatabase, String name) {
        return !query(source, sourceDatabase,
                "SELECT 1 FROM pg_replication_slots WHERE slot_name = '" + name + "'").isBlank();
    }

    /**
     * Up to about {@code limit} of the slot's changes, in whole transactions, without consuming them: the slot
     * gives them again until {@link #advance} moves past them. Output is staged in a temporary file so a large
     * source transaction does not sit in heap; closing the returned {@link StagedChanges} removes the file.
     */
    StagedChanges peekChanges(Source source, String sourceDatabase, String name, int limit) {
        Path staged = null;
        try {
            staged = Files.createTempFile("floci-rds-integration-changes-", ".wal");
            RecordingOutputStream recorded = new RecordingOutputStream(Files.newOutputStream(staged),
                    MAX_CHANGE_LINE_CHARS);
            try (RecordingOutputStream out = recorded) {
                query(source, sourceDatabase,
                        "SELECT lsn, encode(data, 'hex') "
                                + "FROM pg_logical_slot_peek_binary_changes('" + name + "', NULL, " + limit
                                + ", 'proto_version', '1', 'publication_names', '" + name + "')",
                        out, CHANGES_READ_TIMEOUT_SECONDS);
            } catch (RuntimeException e) {
                recorded.throwIfLineTooLong(name);
                throw e;
            }
            recorded.throwIfLineTooLong(name);
            recorded.throwIfFailed();
            return StagedChanges.fromFile(staged);
        } catch (IOException e) {
            deleteStaged(staged);
            throw new UncheckedIOException("Could not stage the changes of slot " + name, e);
        } catch (RuntimeException e) {
            deleteStaged(staged);
            throw e;
        }
    }

    /**
     * Throws {@link RowUnreadableException} when the source's catalog no longer has the table or one of
     * {@code columns}. When the catalog cannot be read either, {@code failure} stands, so an unreachable source is
     * tried again.
     */
    private void throwIfMissing(Source source, String sourceDatabase, String schema, String table,
                                List<String> columns, RuntimeException failure) {
        String relation = PostgresWire.quoteLiteral(
                PostgresWire.quoteIdentifier(schema) + "." + PostgresWire.quoteIdentifier(table));
        StringBuilder names = new StringBuilder();
        for (String column : columns) {
            names.append(names.isEmpty() ? "" : ", ").append(PostgresWire.quoteLiteral(column));
        }
        String present;
        try {
            present = query(source, sourceDatabase, "SELECT count(DISTINCT attname) FROM pg_attribute "
                    + "WHERE attrelid = to_regclass(" + relation + ") AND attnum > 0 AND NOT attisdropped "
                    + "AND attname IN (" + names + ")").strip();
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
            return;
        }
        if (!present.equals(String.valueOf(columns.stream().distinct().count()))) {
            throw new RowUnreadableException("Table " + schema + "." + table + " or one of its columns "
                    + String.join(", ", columns) + " no longer exists on the source");
        }
    }

    /** Keeps up to {@code maxBytes} in memory and drops the rest, recording that it did. */
    private static final class BoundedOutputStream extends ByteArrayOutputStream {
        private final long maxBytes;
        private boolean exceeded;

        private BoundedOutputStream(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public synchronized void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            if (exceeded || len <= 0) {
                return;
            }
            if (len > maxBytes - count) {
                exceeded = true;
                return;
            }
            super.write(b, off, len);
        }

        private synchronized boolean isExceeded() {
            return exceeded;
        }
    }

    /**
     * Wraps a staging stream so any {@link IOException} swallowed by {@code ContainerExec} is preserved and raised
     * before a truncated file can be read, and stops writing once one line, one change, passes
     * {@code maxLineBytes}, so a change too large to apply is refused before it reaches the disk.
     */
    private static final class RecordingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final long maxLineBytes;
        private long lineBytes;
        private boolean lineTooLong;
        private IOException failure;

        private RecordingOutputStream(OutputStream delegate, long maxLineBytes) {
            this.delegate = delegate;
            this.maxLineBytes = maxLineBytes;
        }

        /** Counts the line lengths in {@code b}, as {@code StagedChanges} reads them; false once one is too long. */
        private boolean withinLineLimit(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') {
                    lineBytes = 0;
                } else if (b[i] != '\r' && ++lineBytes > maxLineBytes) {
                    lineTooLong = true;
                    return false;
                }
            }
            return true;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (failure != null || lineTooLong || len <= 0 || !withinLineLimit(b, off, len)) {
                return;
            }
            try {
                delegate.write(b, off, len);
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            if (failure != null) {
                return;
            }
            try {
                delegate.flush();
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                delegate.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
                throw e;
            }
        }

        private void throwIfLineTooLong(String name) {
            if (lineTooLong) {
                throw new RowUnreadableException("A change in replication slot " + name + " exceeded the "
                        + maxLineBytes + "-character limit of one change");
            }
        }

        private void throwIfFailed() throws IOException {
            if (failure != null) {
                throw failure;
            }
        }
    }

    /**
     * One peek of a slot's changes, streamed one line at a time from its staged file so heap stays bounded
     * regardless of transaction size. Closing releases the reader and deletes the file.
     */
    static final class StagedChanges implements AutoCloseable {
        private final Path staged;
        private final BufferedReader reader;
        private final int maxLineChars;
        private final Iterator<Change> inMemory;
        private Change buffered;
        private boolean hasBuffered;

        private StagedChanges(Path staged, BufferedReader reader, int maxLineChars, Iterator<Change> inMemory) {
            this.staged = staged;
            this.reader = reader;
            this.maxLineChars = maxLineChars;
            this.inMemory = inMemory;
        }

        static StagedChanges fromFile(Path staged) throws IOException {
            return fromFile(staged, MAX_CHANGE_LINE_CHARS);
        }

        static StagedChanges fromFile(Path staged, int maxLineChars) throws IOException {
            return new StagedChanges(staged, Files.newBufferedReader(staged, StandardCharsets.UTF_8), maxLineChars,
                    null);
        }

        static StagedChanges of(List<Change> changes) {
            return new StagedChanges(null, null, MAX_CHANGE_LINE_CHARS, changes.iterator());
        }

        Path stagedFile() {
            return staged;
        }

        boolean isEmpty() {
            if (!hasBuffered) {
                buffered = readNext();
                hasBuffered = true;
            }
            return buffered == null;
        }

        Change next() {
            if (hasBuffered) {
                Change value = buffered;
                buffered = null;
                hasBuffered = false;
                return value;
            }
            return readNext();
        }

        private Change readNext() {
            if (inMemory != null) {
                return inMemory.hasNext() ? inMemory.next() : null;
            }
            try {
                String line;
                while ((line = readBoundedLine(reader, maxLineChars)) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    int separator = line.indexOf('|');
                    return new Change(line.substring(0, separator),
                            HexFormat.of().parseHex(line, separator + 1, line.length()));
                }
                return null;
            } catch (IOException e) {
                throw new UncheckedIOException("Could not read staged replication changes", e);
            }
        }

        private static String readBoundedLine(BufferedReader reader, int maxChars) throws IOException {
            StringBuilder line = new StringBuilder();
            int ch;
            while ((ch = reader.read()) != -1) {
                if (ch == '\n') {
                    return line.toString();
                }
                if (ch == '\r') {
                    continue;
                }
                if (line.length() >= maxChars) {
                    throw new IllegalStateException("A staged replication change exceeded the "
                            + maxChars + "-character limit");
                }
                line.append((char) ch);
            }
            return line.isEmpty() ? null : line.toString();
        }

        @Override
        public void close() {
            try {
                if (reader != null) {
                    reader.close();
                }
            } catch (IOException e) {
                LOG.warnv(e, "Could not close staged replication changes {0}", staged);
            } finally {
                deleteStaged(staged);
            }
        }
    }

    static void deleteStaged(Path staged) {
        if (staged == null) {
            return;
        }
        try {
            Files.deleteIfExists(staged);
        } catch (IOException e) {
            LOG.warnv(e, "Could not delete staged file {0}", staged);
        }
    }

    /** Marks the slot's changes up to {@code lsn} as applied, so that they are neither given again nor kept. */
    void advance(Source source, String sourceDatabase, String name, String lsn) {
        query(source, sourceDatabase, "SELECT pg_replication_slot_advance('" + name + "', '" + lsn + "'::pg_lsn)");
    }

    /** Drops the slot and the publication, when they exist, so that the source no longer keeps WAL for them. */
    void dropReplication(Source source, String sourceDatabase, String name) {
        query(source, sourceDatabase, "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots "
                + "WHERE slot_name = '" + name + "'");
        query(source, sourceDatabase, "DROP PUBLICATION IF EXISTS " + name);
    }

    private JsonNode parse(String line) {
        try {
            return objectMapper.readTree(line);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the source: " + e.getOriginalMessage(), e);
        }
    }
}
