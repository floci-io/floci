package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceEndpoint;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Event;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Heartbeat;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Query;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Rotate;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Rows;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.TableMap;
import io.floci.aws.services.dms.migration.MySqlBinlogEvents.Xid;
import io.floci.aws.services.dms.migration.TaskSettings.RecoverableErrors;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Reads whole transactions from a MySQL or MariaDB binary log through {@link MySqlReplicationClient}.
 *
 * <p>Row events carry column values by position, so each is decoded with the layout of its table at that point of
 * the log. The layout read at task start is checked against every {@code TABLE_MAP} event: its column count and
 * types, and its column names when the source logs them ({@code binlog_row_metadata=FULL}). A DDL statement naming a
 * tracked table, or a table map that no longer matches, makes the reader read the layout from the source again; a
 * table map that still does not match fails the task rather than writing values into the wrong columns.
 *
 * <p>A dropped connection is opened again from the end of the last whole transaction read, as often and after the
 * pauses the task's {@link RecoverableErrors} set. The attempts count from 1 again once a connection read a whole
 * transaction or caught up with the log, not merely because it opened; an error the server reports, or a log the
 * reader cannot decode, fails the task at once.
 */
final class MySqlBinlogChangeSource implements MySqlChangeSource {

    static final int MAX_QUEUED_TRANSACTIONS = 256;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);

    private static final Logger LOG = Logger.getLogger(MySqlBinlogChangeSource.class);
    private static final Pattern TRUNCATE_PATTERN = Pattern.compile(
            "^TRUNCATE\\s+(?:TABLE\\s+)?(?:`((?:[^`]|``)+)`|([A-Za-z0-9_$-]+))"
                    + "(?:\\s*\\.\\s*(?:`((?:[^`]|``)+)`|([A-Za-z0-9_$-]+)))?\\s*;?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LEADING_COMMENTS = Pattern.compile("^(?:\\s*/\\*.*?\\*/)*\\s*", Pattern.DOTALL);
    private static final Pattern DDL_PATTERN = Pattern.compile("^(?:ALTER|RENAME|DROP|CREATE)\\s",
            Pattern.CASE_INSENSITIVE);

    /** One open dump stream. */
    interface BinlogConnection extends AutoCloseable {
        /** The next event, without the packet's status byte. */
        byte[] nextEvent() throws IOException;

        boolean checksumEnabled();

        @Override
        void close();
    }

    /** Opens a dump stream starting at a position. */
    @FunctionalInterface
    interface BinlogConnector {
        BinlogConnection open(MySqlBinlogPosition from) throws IOException;
    }

    /** Reads a table's current layout from the source, or {@code null} when the table is gone. */
    @FunctionalInterface
    interface LayoutRefresher {
        MySqlTableLayout refresh(TableName table) throws Exception;
    }

    private final BinlogConnector connector;
    private final AutoCloseable endpoint;
    private final LayoutRefresher refresher;
    private final RecoverableErrors recovery;
    private final Map<TableName, MySqlTableLayout> layouts;
    private final Set<TableName> stale = new HashSet<>();
    private final BlockingQueue<MySqlTransaction> queue = new ArrayBlockingQueue<>(MAX_QUEUED_TRANSACTIONS);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicReference<BinlogConnection> connection = new AtomicReference<>();
    private final Map<Long, TableMap> tableMaps = new HashMap<>();
    private final List<RowEvent> currentEvents = new ArrayList<>();
    private final CountDownLatch connected = new CountDownLatch(1);
    private final Thread reader;
    private MySqlBinlogPosition readThrough;
    private int reconnects;
    private String currentFile;
    private volatile boolean closed;

    MySqlBinlogChangeSource(SourceEndpoint endpoint, SourceDatabase database, String taskArn,
                            MySqlBinlogPosition startPosition, Map<TableName, MySqlTableLayout> layouts,
                            LayoutRefresher refresher, RecoverableErrors recovery) throws Exception {
        this(from -> {
            MySqlReplicationClient client = MySqlReplicationClient.connect(endpoint.endpoint().host(),
                    endpoint.endpoint().port(), database.username(), database.password(),
                    DmsEndpointResolver.requiresTls(database.engine()), CONNECT_TIMEOUT);
            try {
                client.dump(from, serverIdFor(taskArn));
            } catch (IOException | RuntimeException e) {
                client.close();
                throw e;
            }
            return client;
        }, endpoint, startPosition, layouts, refresher, recovery);
    }

    MySqlBinlogChangeSource(BinlogConnector connector, AutoCloseable endpoint, MySqlBinlogPosition startPosition,
                            Map<TableName, MySqlTableLayout> layouts, LayoutRefresher refresher,
                            RecoverableErrors recovery) throws Exception {
        this.connector = connector;
        this.endpoint = endpoint;
        this.refresher = refresher;
        this.recovery = recovery;
        this.layouts = new HashMap<>(layouts);
        this.readThrough = startPosition;
        this.currentFile = startPosition.file();
        this.reader = Thread.ofVirtual().name("dms-mysql-binlog").start(this::read);
        try {
            if (!connected.await(CONNECT_TIMEOUT.toMillis() * 2, TimeUnit.MILLISECONDS)) {
                close();
                throw new IllegalStateException("Timed out connecting to the MySQL binary log.");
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
        if (first == null) {
            throwIfFailed();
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
        reader.interrupt();
        BinlogConnection open = connection.getAndSet(null);
        if (open != null) {
            open.close();
        }
        queue.clear();
        try {
            endpoint.close();
        } catch (Exception e) {
            LOG.warnv(e, "Could not release the MySQL source endpoint cleanly");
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
        requireVariableOff(connection, "binlog_transaction_compression",
                "AWS DMS does not read compressed binary log transactions.");
        requireVariableOff(connection, "log_bin_compress", "change capture does not read compressed binary logs.");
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

    private static void requireVariableOff(Connection connection, String variable, String reason)
            throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW GLOBAL VARIABLES LIKE '" + variable + "'")) {
            if (result.next() && "ON".equalsIgnoreCase(result.getString(2))) {
                throw new IllegalStateException("The source cannot capture changes: " + variable + " is ON, and "
                        + reason + " Set " + variable + "=OFF on the source.");
            }
        }
    }

    private void read() {
        while (!closed) {
            try (BinlogConnection open = connector.open(readThrough)) {
                if (!connection.compareAndSet(null, open) || closed) {
                    return;
                }
                connected.countDown();
                currentFile = readThrough.file();
                currentEvents.clear();
                tableMaps.clear();
                while (!closed) {
                    accept(MySqlBinlogEvents.decode(open.nextEvent(), open.checksumEnabled()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException e) {
                if (closed) {
                    return;
                }
                Optional<Duration> pause = recovery.pauseBefore(reconnects + 1);
                if (e instanceof MySqlReplicationClient.ServerError || connected.getCount() > 0 || pause.isEmpty()) {
                    fail(e);
                    return;
                }
                reconnects++;
                LOG.warnv("Lost the MySQL binary log connection ({0}); reconnecting from {1} in {2} s, attempt {3}",
                        e.getMessage(), readThrough.format(), pause.get().toSeconds(), reconnects);
                if (!pause(pause.get())) {
                    return;
                }
            } catch (Exception e) {
                fail(e);
                return;
            } finally {
                connection.set(null);
            }
        }
    }

    private boolean pause(Duration duration) {
        try {
            Thread.sleep(duration);
            return !closed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void accept(Event event) throws Exception {
        switch (event) {
            case Rotate rotate -> currentFile = rotate.file();
            case Query query -> handleQuery(query);
            case Xid xid -> commit(xid.header());
            case Heartbeat ignored -> reconnects = 0;
            case TableMap map -> {
                tableMaps.put(map.tableId(), map);
                TableName name = new TableName(map.database(), map.table());
                if (layouts.containsKey(name)) {
                    checkLayout(name, map);
                }
            }
            case Rows rows -> handleRows(rows);
            default -> {
            }
        }
    }

    private void handleQuery(Query query) throws InterruptedException {
        String sql = LEADING_COMMENTS.matcher(query.sql()).replaceFirst("").trim();
        String upper = sql.toUpperCase(Locale.ROOT);
        if ("BEGIN".equals(upper)) {
            currentEvents.clear();
        } else if ("COMMIT".equals(upper)) {
            commit(query.header());
        } else if ("ROLLBACK".equals(upper)) {
            currentEvents.clear();
        } else if (upper.startsWith("TRUNCATE")) {
            TableName table = parseTruncate(sql, query.database());
            if (table != null && layouts.containsKey(table)) {
                enqueue(new MySqlTransaction(endOf(query.header()), Instant.ofEpochSecond(query.header().timestamp()),
                        List.of(new RowEvent.Truncate(table))));
            }
        } else if (DDL_PATTERN.matcher(sql).find()) {
            String lower = sql.toLowerCase(Locale.ROOT);
            for (TableName table : layouts.keySet()) {
                if (lower.contains(table.table().toLowerCase(Locale.ROOT))) {
                    stale.add(table);
                }
            }
        }
    }

    /**
     * Makes sure the layout {@code name}'s rows are decoded with matches {@code map}, reading it from the source again
     * after a DDL statement named the table or when the table map disagrees with it.
     */
    private void checkLayout(TableName name, TableMap map) throws Exception {
        MySqlTableLayout layout = layouts.get(name);
        boolean altered = stale.remove(name);
        if (!altered && layout.matches(map.realTypes(), map.columnNames())) {
            return;
        }
        MySqlTableLayout current = refresher.refresh(name);
        if (current == null || !current.matches(map.realTypes(), map.columnNames())) {
            throw new IllegalStateException("The structure of source table " + name.schema() + "." + name.table()
                    + " in the binary log at " + currentFile + ":" + map.header().nextPosition() + " ("
                    + map.types().length + " columns) does not match the table on the source now ("
                    + (current == null ? "no table" : current.columnNamesByIndex().size() + " columns")
                    + "), so its changes cannot be matched to columns. Start the task with reload-target.");
        }
        if (!current.equals(layout)) {
            LOG.infov("Source table {0}.{1} changed its columns; change capture now reads {2}",
                    name.schema(), name.table(), current.columnNamesByIndex().values());
        }
        layouts.put(name, current);
    }

    private void handleRows(Rows rows) {
        TableMap map = tableMaps.get(rows.tableId());
        if (map == null) {
            return;
        }
        TableName table = new TableName(map.database(), map.table());
        MySqlTableLayout layout = layouts.get(table);
        if (layout == null) {
            return;
        }
        List<Serializable[]> images = MySqlBinlogEvents.images(rows, map);
        switch (rows.kind()) {
            case WRITE -> {
                for (Serializable[] image : images) {
                    currentEvents.add(new RowEvent.Insert(table, mapRow(layout, rows.included(), image), layout));
                }
            }
            case DELETE -> {
                for (Serializable[] image : images) {
                    currentEvents.add(new RowEvent.Delete(table, mapRow(layout, rows.included(), image), layout));
                }
            }
            case UPDATE -> {
                for (int i = 0; i + 1 < images.size(); i += 2) {
                    currentEvents.add(new RowEvent.Update(table,
                            mapRow(layout, rows.included(), images.get(i)),
                            mapRow(layout, rows.includedAfter(), images.get(i + 1)), layout));
                }
            }
        }
    }

    private void commit(MySqlBinlogEvents.Header header) throws InterruptedException {
        enqueue(new MySqlTransaction(endOf(header), Instant.ofEpochSecond(header.timestamp()),
                List.copyOf(currentEvents)));
        currentEvents.clear();
    }

    private MySqlBinlogPosition endOf(MySqlBinlogEvents.Header header) {
        return new MySqlBinlogPosition(currentFile, header.nextPosition());
    }

    private void enqueue(MySqlTransaction transaction) throws InterruptedException {
        while (!closed) {
            if (queue.offer(transaction, 100, TimeUnit.MILLISECONDS)) {
                readThrough = transaction.endPosition();
                reconnects = 0;
                return;
            }
        }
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

    private void fail(Throwable error) {
        if (!closed) {
            failure.compareAndSet(null, error);
        }
        connected.countDown();
    }

    private void throwIfFailed() throws Exception {
        Throwable error = failure.get();
        if (error != null) {
            throw error instanceof Exception exception ? exception : new IllegalStateException(error);
        }
    }
}
