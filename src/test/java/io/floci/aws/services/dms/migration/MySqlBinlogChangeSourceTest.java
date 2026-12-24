package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.MySqlBinlogChangeSource.BinlogConnection;
import io.floci.aws.services.dms.migration.MySqlBinlogChangeSource.BinlogConnector;
import io.floci.aws.services.dms.migration.MySqlBinlogChangeSource.LayoutRefresher;
import io.floci.aws.services.dms.migration.MySqlChangeSource.MySqlTransaction;
import io.floci.aws.services.dms.migration.MySqlChangeSource.RowEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.concat;
import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.longValue;
import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.varchar;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlBinlogChangeSourceTest {

    private static final TableName ORDERS = new TableName("shop", "orders");
    private static final String FILE = "mysql-bin.000003";
    private static final MySqlTableLayout TWO_COLUMNS = new MySqlTableLayout(Map.of(0, "id", 1, "note"),
            Map.of(), Map.of(), Map.of(), Map.of(0, "bigint", 1, "varchar"));
    private static final MySqlTableLayout THREE_COLUMNS = new MySqlTableLayout(
            Map.of(0, "id", 1, "extra", 2, "note"), Map.of(), Map.of(), Map.of(),
            Map.of(0, "bigint", 1, "int", 2, "varchar"));
    private static final int[] TWO_TYPES = {MySqlBinlogValues.TYPE_LONGLONG, MySqlBinlogValues.TYPE_VARCHAR};
    private static final int[] THREE_TYPES = {MySqlBinlogValues.TYPE_LONGLONG, MySqlBinlogValues.TYPE_LONG,
            MySqlBinlogValues.TYPE_VARCHAR};

    private final List<MySqlBinlogPosition> opened = new CopyOnWriteArrayList<>();
    private final Deque<FakeConnection> scripts = new ConcurrentLinkedDeque<>();
    private MySqlBinlogChangeSource source;

    @AfterEach
    void tearDown() {
        if (source != null) {
            source.close();
        }
    }

    @Test
    void assemblesTransactionsAndTruncates() throws Exception {
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                MySqlBinlogTestEvents.query(100, 300, "shop", "BEGIN"),
                twoColumnMap(List.of()),
                twoColumnInsert(1, "a"),
                MySqlBinlogTestEvents.xid(100, 500),
                MySqlBinlogTestEvents.query(101, 650, "shop", "TRUNCATE TABLE orders"));
        open(table -> TWO_COLUMNS);

        List<MySqlTransaction> transactions = poll(2);
        assertEquals(new MySqlBinlogPosition(FILE, 500), transactions.get(0).endPosition());
        assertEquals(100, transactions.get(0).commitTime().getEpochSecond());
        RowEvent.Insert insert = assertInstanceOf(RowEvent.Insert.class, transactions.get(0).events().getFirst());
        assertEquals(1L, insert.row().get("id"));
        assertArrayEquals(utf8("a"), (byte[]) insert.row().get("note"));
        assertSame(TWO_COLUMNS, insert.layout());
        assertEquals(List.of(new RowEvent.Truncate(ORDERS)), transactions.get(1).events());
        assertEquals(new MySqlBinlogPosition(FILE, 650), transactions.get(1).endPosition());
    }

    @Test
    void readsTheLayoutAgainAfterAlterTable() throws Exception {
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                MySqlBinlogTestEvents.query(100, 300, "shop", "ALTER TABLE `orders` ADD COLUMN extra INT AFTER id"),
                MySqlBinlogTestEvents.query(101, 400, "shop", "BEGIN"),
                threeColumnMap(List.of()),
                MySqlBinlogTestEvents.rows(MySqlBinlogEvents.WRITE_ROWS_V2, 9, 3,
                        concat(new byte[]{0}, longValue(1), new byte[]{7, 0, 0, 0}, varchar("a"))),
                MySqlBinlogTestEvents.xid(101, 700));
        List<TableName> refreshed = new CopyOnWriteArrayList<>();
        open(table -> {
            refreshed.add(table);
            return THREE_COLUMNS;
        });

        RowEvent.Insert insert = assertInstanceOf(RowEvent.Insert.class, poll(1).getFirst().events().getFirst());
        assertEquals(List.of(ORDERS), refreshed);
        assertEquals(1L, insert.row().get("id"));
        assertEquals(7, insert.row().get("extra"));
        assertArrayEquals(utf8("a"), (byte[]) insert.row().get("note"));
        assertSame(THREE_COLUMNS, insert.layout());
    }

    @Test
    void failsWhenTheTableMapStillDoesNotMatchTheSource() throws Exception {
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                MySqlBinlogTestEvents.query(101, 400, "shop", "BEGIN"),
                threeColumnMap(List.of()));
        open(table -> TWO_COLUMNS);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> poll(1));
        assertTrue(failure.getMessage().contains("shop.orders"), failure.getMessage());
        assertTrue(failure.getMessage().contains("reload-target"), failure.getMessage());
    }

    @Test
    void columnNamesInTheTableMapDetectARename() throws Exception {
        MySqlTableLayout renamed = new MySqlTableLayout(Map.of(0, "id", 1, "memo"), Map.of(), Map.of(), Map.of(),
                Map.of(0, "bigint", 1, "varchar"));
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                MySqlBinlogTestEvents.query(101, 400, "shop", "BEGIN"),
                twoColumnMap(List.of("id", "memo")),
                twoColumnInsert(2, "b"),
                MySqlBinlogTestEvents.xid(101, 700));
        open(table -> renamed);

        RowEvent.Insert insert = assertInstanceOf(RowEvent.Insert.class, poll(1).getFirst().events().getFirst());
        assertArrayEquals(utf8("b"), (byte[]) insert.row().get("memo"));
        assertFalse(insert.layout().hasColumn("note"));
    }

    @Test
    void reconnectsFromTheEndOfTheLastWholeTransaction() throws Exception {
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                MySqlBinlogTestEvents.query(100, 300, "shop", "BEGIN"),
                twoColumnMap(List.of()),
                twoColumnInsert(1, "a"),
                MySqlBinlogTestEvents.xid(100, 500),
                MySqlBinlogTestEvents.query(101, 600, "shop", "BEGIN"),
                twoColumnMap(List.of()),
                twoColumnInsert(2, "lost"),
                new IOException("connection reset"));
        script(MySqlBinlogTestEvents.rotate(FILE, 500),
                MySqlBinlogTestEvents.query(101, 600, "shop", "BEGIN"),
                twoColumnMap(List.of()),
                twoColumnInsert(2, "b"),
                MySqlBinlogTestEvents.xid(101, 800));
        open(table -> TWO_COLUMNS);

        List<MySqlTransaction> transactions = poll(2);
        assertEquals(List.of(new MySqlBinlogPosition(FILE, 4), new MySqlBinlogPosition(FILE, 500)), opened);
        assertEquals(1, transactions.get(1).events().size());
        RowEvent.Insert insert = assertInstanceOf(RowEvent.Insert.class, transactions.get(1).events().getFirst());
        assertArrayEquals(utf8("b"), (byte[]) insert.row().get("note"));
        assertEquals(new MySqlBinlogPosition(FILE, 800), transactions.get(1).endPosition());
    }

    @Test
    void anErrorFromTheServerFailsWithoutReconnecting() throws Exception {
        script(MySqlBinlogTestEvents.rotate(FILE, 4),
                new MySqlReplicationClient.ServerError(1236, "MySQL error 1236: could not find first log file"));
        script(MySqlBinlogTestEvents.rotate(FILE, 4));
        open(table -> TWO_COLUMNS);

        assertThrows(MySqlReplicationClient.ServerError.class, () -> poll(1));
        assertEquals(1, opened.size());
    }

    private void open(LayoutRefresher refresher) throws Exception {
        BinlogConnector connector = from -> {
            opened.add(from);
            FakeConnection next = scripts.poll();
            if (next == null) {
                throw new IOException("refused");
            }
            return next;
        };
        source = new MySqlBinlogChangeSource(connector, () -> { }, new MySqlBinlogPosition(FILE, 4),
                Map.of(ORDERS, TWO_COLUMNS), refresher, Duration.ofMillis(1));
    }

    private List<MySqlTransaction> poll(int count) throws Exception {
        List<MySqlTransaction> all = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (all.size() < count && System.nanoTime() < deadline) {
            all.addAll(source.pollTransactions(1000, Duration.ofMillis(100)));
        }
        assertEquals(count, all.size(), "transactions read");
        return all;
    }

    private void script(Object... steps) {
        FakeConnection connection = new FakeConnection();
        for (Object step : steps) {
            connection.steps.add(step);
        }
        scripts.add(connection);
    }

    private static byte[] twoColumnMap(List<String> names) {
        return MySqlBinlogTestEvents.tableMap(9, "shop", "orders", TWO_TYPES, new byte[]{100, 0}, names);
    }

    private static byte[] threeColumnMap(List<String> names) {
        return MySqlBinlogTestEvents.tableMap(9, "shop", "orders", THREE_TYPES, new byte[]{100, 0}, names);
    }

    private static byte[] twoColumnInsert(long id, String note) {
        return MySqlBinlogTestEvents.rows(MySqlBinlogEvents.WRITE_ROWS_V2, 9, 2,
                concat(new byte[]{0}, longValue(id), varchar(note)));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Plays its steps, an event or an exception each, then blocks until closed as an idle dump does. */
    private static final class FakeConnection implements BinlogConnection {
        final LinkedBlockingQueue<Object> steps = new LinkedBlockingQueue<>();
        private volatile boolean closed;

        @Override
        public byte[] nextEvent() throws IOException {
            while (!closed) {
                Object step;
                try {
                    step = steps.poll(20, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
                if (step instanceof IOException failure) {
                    throw failure;
                }
                if (step instanceof byte[] event) {
                    return event;
                }
            }
            throw new IOException("closed");
        }

        @Override
        public boolean checksumEnabled() {
            return false;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
