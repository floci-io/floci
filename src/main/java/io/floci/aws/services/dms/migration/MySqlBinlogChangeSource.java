package io.floci.aws.services.dms.migration;

import com.github.shyiko.mysql.binlog.BinaryLogClient;
import com.github.shyiko.mysql.binlog.event.DeleteRowsEventData;
import com.github.shyiko.mysql.binlog.event.Event;
import com.github.shyiko.mysql.binlog.event.EventData;
import com.github.shyiko.mysql.binlog.event.EventHeaderV4;
import com.github.shyiko.mysql.binlog.event.EventType;
import com.github.shyiko.mysql.binlog.event.QueryEventData;
import com.github.shyiko.mysql.binlog.event.RotateEventData;
import com.github.shyiko.mysql.binlog.event.TableMapEventData;
import com.github.shyiko.mysql.binlog.event.UpdateRowsEventData;
import com.github.shyiko.mysql.binlog.event.WriteRowsEventData;
import com.github.shyiko.mysql.binlog.event.deserialization.EventDeserializer;
import com.github.shyiko.mysql.binlog.event.deserialization.EventDeserializer.CompatibilityMode;
import com.github.shyiko.mysql.binlog.network.SSLMode;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceEndpoint;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Reads whole transactions from a MySQL or MariaDB binary log using {@code mysql-binlog-connector-java}.
 *
 * <p>TLS matches {@link DmsEndpointResolver#open}: required for MySQL (so {@code caching_sha2_password} never falls
 * back to an unauthenticated RSA key exchange) and disabled for MariaDB (which uses {@code mysql_native_password}).
 */
final class MySqlBinlogChangeSource implements MySqlChangeSource {

    static final int MAX_QUEUED_TRANSACTIONS = 256;
    private static final Logger LOG = Logger.getLogger(MySqlBinlogChangeSource.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern TRUNCATE_PATTERN = Pattern.compile(
            "^TRUNCATE\\s+(?:TABLE\\s+)?(?:`((?:[^`]|``)+)`|([A-Za-z0-9_$-]+))"
                    + "(?:\\s*\\.\\s*(?:`((?:[^`]|``)+)`|([A-Za-z0-9_$-]+)))?\\s*;?$",
            Pattern.CASE_INSENSITIVE);

    private final SourceEndpoint endpoint;
    private final BinaryLogClient client;
    private final Map<TableName, MySqlTableLayout> layouts;
    private final BlockingQueue<MySqlTransaction> queue = new ArrayBlockingQueue<>(MAX_QUEUED_TRANSACTIONS);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Map<Long, TableMapEventData> tableMaps = new HashMap<>();
    private final List<RowEvent> currentEvents = new ArrayList<>();
    private volatile String currentFile;
    private volatile boolean closed;

    MySqlBinlogChangeSource(SourceEndpoint endpoint, SourceDatabase database, String taskArn,
                            MySqlBinlogPosition startPosition, Map<TableName, MySqlTableLayout> layouts)
            throws Exception {
        this.endpoint = endpoint;
        this.layouts = layouts;
        this.currentFile = startPosition.file();
        this.client = new BinaryLogClient(
                endpoint.endpoint().host(),
                endpoint.endpoint().port(),
                database.username(),
                database.password());
        this.client.setSSLMode(DmsEndpointResolver.requiresTls(database.engine())
                ? SSLMode.REQUIRED : SSLMode.DISABLED);
        this.client.setServerId(serverIdFor(taskArn));
        this.client.setBinlogFilename(startPosition.file());
        this.client.setBinlogPosition(startPosition.position());
        this.client.setKeepAlive(true);
        EventDeserializer deserializer = new EventDeserializer();
        deserializer.setCompatibilityMode(
                CompatibilityMode.CHAR_AND_BINARY_AS_BYTE_ARRAY,
                CompatibilityMode.DATE_AND_TIME_AS_LONG_MICRO,
                CompatibilityMode.INVALID_DATE_AND_TIME_AS_MIN_VALUE);
        this.client.setEventDeserializer(deserializer);
        this.client.registerEventListener(this::onEvent);

        CountDownLatch connected = new CountDownLatch(1);
        this.client.registerLifecycleListener(new BinaryLogClient.LifecycleListener() {
            @Override
            public void onConnect(BinaryLogClient ignored) {
                if (connected.getCount() == 0) {
                    // Clear a transient communication failure once keep-alive reconnect succeeds.
                    failure.set(null);
                }
                connected.countDown();
            }

            @Override
            public void onCommunicationFailure(BinaryLogClient ignored, Exception ex) {
                recordFailure(ex);
                connected.countDown();
            }

            @Override
            public void onEventDeserializationFailure(BinaryLogClient ignored, Exception ex) {
                recordFailure(ex);
                connected.countDown();
            }

            @Override
            public void onDisconnect(BinaryLogClient ignored) {
                connected.countDown();
            }
        });

        Thread.ofVirtual().name("dms-mysql-binlog").start(() -> {
            try {
                client.connect();
                if (!closed) {
                    recordFailure(new IOException("MySQL binary log connection closed unexpectedly."));
                }
            } catch (Exception e) {
                recordFailure(e);
            } finally {
                connected.countDown();
            }
        });

        try {
            if (!connected.await(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                close();
                throw new IllegalStateException("Timed out connecting to MySQL binary log at "
                        + endpoint.endpoint().host() + ":" + endpoint.endpoint().port() + ".");
            }
        } catch (InterruptedException e) {
            close();
            Thread.currentThread().interrupt();
            throw e;
        }
        Throwable error = failure.get();
        if (error != null) {
            close();
            throw error instanceof Exception exception ? exception : new IllegalStateException(error);
        }
    }

    @Override
    public List<MySqlTransaction> pollTransactions(int maxChanges, Duration wait) throws Exception {
        throwIfFailed();
        MySqlTransaction first = queue.poll(wait.toMillis(), TimeUnit.MILLISECONDS);
        throwIfFailed();
        if (first == null) {
            return List.of();
        }
        List<MySqlTransaction> batch = new ArrayList<>();
        batch.add(first);
        int changes = first.events().size();
        while (changes < maxChanges) {
            MySqlTransaction next = queue.poll();
            if (next == null) {
                break;
            }
            batch.add(next);
            changes += next.events().size();
        }
        return batch;
    }

    @Override
    public void close() {
        closed = true;
        queue.clear();
        try {
            client.disconnect();
        } catch (IOException e) {
            LOG.warnv(e, "Could not disconnect MySQL binary log client cleanly");
        } finally {
            endpoint.close();
        }
    }

    /** Fails unless the source has row-based binary logging with full row images enabled. */
    static void requireRowBinlog(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT @@log_bin, @@binlog_format, @@binlog_row_image, @@server_id")) {
            if (!result.next()) {
                throw new IllegalStateException("Could not read MySQL binary log settings.");
            }
            String logBin = result.getString(1);
            boolean binlogOn = "1".equals(logBin) || "ON".equalsIgnoreCase(logBin);
            if (!binlogOn) {
                throw new IllegalStateException("The source cannot capture changes: binary logging is disabled"
                        + " (log_bin is OFF). Enable automated backups or set log-bin on the source.");
            }
            String format = result.getString(2);
            if (!"ROW".equalsIgnoreCase(format)) {
                throw new IllegalStateException("The source cannot capture changes: binlog_format is " + format
                        + ", not ROW. Set binlog_format=ROW in its parameter group and reboot it.");
            }
            String rowImage = result.getString(3);
            if (!"FULL".equalsIgnoreCase(rowImage)) {
                throw new IllegalStateException("The source cannot capture changes: binlog_row_image is " + rowImage
                        + ", not FULL. Set binlog_row_image=FULL on the source.");
            }
            long serverId = result.getLong(4);
            if (serverId < 1) {
                throw new IllegalStateException("The source cannot capture changes: server_id must be at least 1.");
            }
        }
    }

    /**
     * Reads the current binary log file and offset. Tries {@code SHOW BINARY LOG STATUS} (MySQL 8.4+) first and falls
     * back to {@code SHOW MASTER STATUS} (MySQL 8.0 and MariaDB).
     */
    static MySqlBinlogPosition currentPosition(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW BINARY LOG STATUS")) {
            if (result.next()) {
                return new MySqlBinlogPosition(result.getString(1), result.getLong(2));
            }
            throw new IllegalStateException("SHOW BINARY LOG STATUS returned no binary log position.");
        } catch (SQLException e) {
            LOG.debugv(e, "SHOW BINARY LOG STATUS failed; falling back to SHOW MASTER STATUS");
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW MASTER STATUS")) {
            if (result.next()) {
                return new MySqlBinlogPosition(result.getString(1), result.getLong(2));
            }
            throw new IllegalStateException("SHOW MASTER STATUS returned no binary log position.");
        }
    }

    /** Lists the binary log files currently retained on the source, in server order. */
    static List<String> availableBinlogs(Connection connection) throws SQLException {
        List<String> files = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW BINARY LOGS")) {
            while (result.next()) {
                files.add(result.getString(1));
            }
        }
        return files;
    }

    /** Deterministic positive server id for the replication client derived from {@code taskArn}. */
    static long serverIdFor(String taskArn) {
        CRC32 checksum = new CRC32();
        checksum.update(taskArn.getBytes(StandardCharsets.UTF_8));
        long id = checksum.getValue() & 0x7FFF_FFFFL;
        return id < 2 ? id + 2 : id;
    }

    /** Parses the target table of a {@code TRUNCATE [TABLE] [schema.]table} statement, or {@code null}. */
    static TableName parseTruncate(String sql, String defaultSchema) {
        if (sql == null) {
            return null;
        }
        Matcher matcher = TRUNCATE_PATTERN.matcher(sql.trim());
        if (!matcher.matches()) {
            return null;
        }
        String first = matcher.group(1) != null ? matcher.group(1).replace("``", "`") : matcher.group(2);
        String second = matcher.group(3) != null ? matcher.group(3).replace("``", "`") : matcher.group(4);
        if (second != null) {
            return new TableName(first, second);
        }
        if (defaultSchema == null || defaultSchema.isBlank()) {
            return null;
        }
        return new TableName(defaultSchema, first);
    }

    private void onEvent(Event event) {
        EventHeaderV4 header = event.getHeader();
        EventType type = header.getEventType();
        EventData data = event.getData();
        switch (type) {
            case ROTATE -> {
                RotateEventData rotate = (RotateEventData) data;
                currentFile = rotate.getBinlogFilename();
            }
            case TABLE_MAP -> {
                TableMapEventData tableMap = (TableMapEventData) data;
                TableName name = new TableName(tableMap.getDatabase(), tableMap.getTable());
                MySqlTableLayout layout = layouts.get(name);
                if (layout != null && tableMap.getColumnTypes().length != layout.columnNamesByIndex().size()) {
                    recordFailure(new IllegalStateException("The structure of source table " + name.schema() + "."
                            + name.table() + " changed (" + tableMap.getColumnTypes().length
                            + " columns in binary log, expected " + layout.columnNamesByIndex().size()
                            + "). Start the task with reload-target."));
                }
                tableMaps.put(tableMap.getTableId(), tableMap);
            }
            case QUERY -> handleQuery((QueryEventData) data, header);
            case WRITE_ROWS, EXT_WRITE_ROWS, PRE_GA_WRITE_ROWS -> handleWrite((WriteRowsEventData) data);
            case UPDATE_ROWS, EXT_UPDATE_ROWS, PRE_GA_UPDATE_ROWS -> handleUpdate((UpdateRowsEventData) data);
            case DELETE_ROWS, EXT_DELETE_ROWS, PRE_GA_DELETE_ROWS -> handleDelete((DeleteRowsEventData) data);
            case XID -> commitTransaction(header);
            default -> {
            }
        }
    }

    private void handleQuery(QueryEventData query, EventHeaderV4 header) {
        String sql = query.getSql() == null ? "" : query.getSql().trim();
        String upper = sql.toUpperCase(Locale.ROOT);
        if ("BEGIN".equals(upper)) {
            currentEvents.clear();
        } else if ("COMMIT".equals(upper)) {
            commitTransaction(header);
        } else if ("ROLLBACK".equals(upper)) {
            currentEvents.clear();
        } else if (upper.startsWith("TRUNCATE")) {
            TableName table = parseTruncate(sql, query.getDatabase());
            if (table != null && layouts.containsKey(table)) {
                MySqlBinlogPosition end = new MySqlBinlogPosition(currentFile, header.getNextPosition());
                Instant commitTime = Instant.ofEpochMilli(header.getTimestamp());
                enqueue(new MySqlTransaction(end, commitTime, List.of(new RowEvent.Truncate(table))));
            }
        }
    }

    private void handleWrite(WriteRowsEventData data) {
        TableName table = trackedTable(data.getTableId());
        if (table == null) {
            return;
        }
        MySqlTableLayout layout = layouts.get(table);
        for (Serializable[] row : data.getRows()) {
            currentEvents.add(new RowEvent.Insert(table, mapRow(layout, data.getIncludedColumns(), row)));
        }
    }

    private void handleUpdate(UpdateRowsEventData data) {
        TableName table = trackedTable(data.getTableId());
        if (table == null) {
            return;
        }
        MySqlTableLayout layout = layouts.get(table);
        for (Map.Entry<Serializable[], Serializable[]> entry : data.getRows()) {
            Map<String, Serializable> before = mapRow(layout, data.getIncludedColumnsBeforeUpdate(), entry.getKey());
            Map<String, Serializable> after = mapRow(layout, data.getIncludedColumns(), entry.getValue());
            currentEvents.add(new RowEvent.Update(table, before, after));
        }
    }

    private void handleDelete(DeleteRowsEventData data) {
        TableName table = trackedTable(data.getTableId());
        if (table == null) {
            return;
        }
        MySqlTableLayout layout = layouts.get(table);
        for (Serializable[] row : data.getRows()) {
            currentEvents.add(new RowEvent.Delete(table, mapRow(layout, data.getIncludedColumns(), row)));
        }
    }

    private void commitTransaction(EventHeaderV4 header) {
        MySqlBinlogPosition end = new MySqlBinlogPosition(currentFile, header.getNextPosition());
        Instant commitTime = Instant.ofEpochMilli(header.getTimestamp());
        enqueue(new MySqlTransaction(end, commitTime, List.copyOf(currentEvents)));
        currentEvents.clear();
    }

    private void enqueue(MySqlTransaction transaction) {
        while (!closed) {
            try {
                if (queue.offer(transaction, 100, TimeUnit.MILLISECONDS)) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private TableName trackedTable(long tableId) {
        TableMapEventData tableMap = tableMaps.get(tableId);
        if (tableMap == null) {
            return null;
        }
        TableName name = new TableName(tableMap.getDatabase(), tableMap.getTable());
        return layouts.containsKey(name) ? name : null;
    }

    private static Map<String, Serializable> mapRow(MySqlTableLayout layout, BitSet included, Serializable[] values) {
        Map<String, Serializable> row = new LinkedHashMap<>();
        int valueIndex = 0;
        for (int colIndex = included.nextSetBit(0); colIndex >= 0; colIndex = included.nextSetBit(colIndex + 1)) {
            if (valueIndex >= values.length) {
                break;
            }
            String name = layout.columnNamesByIndex().get(colIndex);
            if (name != null) {
                row.put(name, values[valueIndex]);
            }
            valueIndex++;
        }
        return row;
    }

    private void recordFailure(Throwable error) {
        if (!closed) {
            failure.compareAndSet(null, error);
        }
    }

    private void throwIfFailed() throws Exception {
        Throwable error = failure.get();
        if (error != null) {
            throw error instanceof Exception exception ? exception : new IllegalStateException(error);
        }
    }
}
