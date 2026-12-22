package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.TableChange;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.dms.migration.PgOutputFixtures.UNCHANGED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class PostgresChangeFeedTest {

    private static final TableName ORDERS = new TableName("public", "orders");
    private static final int ORDERS_ID = 16384;
    private static final Instant NOON = Instant.parse("2026-12-22T12:00:00Z");

    /** A slot that returns {@code batches} one peek at a time, and records what happens to it. */
    private static final class FakeSource implements ChangeSource {
        final List<List<byte[]>> batches = new ArrayList<>();
        final List<String> advanced = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        Optional<List<String>> current = Optional.empty();
        int opened;
        int closed;

        @Override
        public List<byte[]> peek(int limit) {
            events.add("peek");
            return batches.isEmpty() ? List.of() : batches.removeFirst();
        }

        @Override
        public void advance(String lsn) {
            events.add("advance");
            advanced.add(lsn);
        }

        @Override
        public Optional<List<String>> currentRow(ChangeTable table, List<String> key) throws SQLException {
            events.add("currentRow " + key);
            return current;
        }

        @Override
        public void close() {
            closed++;
        }
    }

    private FakeSource source;
    private RedshiftChangeApplier applier;
    private FakeMigrationRun run;
    private RedshiftTarget target;

    @BeforeEach
    void setUp() {
        source = new FakeSource();
        applier = mock(RedshiftChangeApplier.class);
        run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        target = new RedshiftTarget(new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin",
                "secret");
    }

    private PostgresChangeFeed feed(CdcStopPosition stop) {
        return new PostgresChangeFeed(run, Map.of(ORDERS, NetChangesTest.ordersTable()), () -> {
            source.opened++;
            return source;
        }, applier, target, RedshiftEndpointOptions.from(run.targetEndpoint()), stop);
    }

    private static List<byte[]> transaction(long endLsn, Instant at, byte[]... changes) {
        List<byte[]> messages = new ArrayList<>();
        messages.add(PgOutputFixtures.begin());
        messages.add(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"));
        messages.addAll(List.of(changes));
        messages.add(PgOutputFixtures.commit(endLsn, at));
        return messages;
    }

    @SuppressWarnings("unchecked")
    private List<TableChange> applied() throws Exception {
        ArgumentCaptor<List<TableChange>> captor = ArgumentCaptor.forClass(List.class);
        verify(applier).apply(any(), any(), any(), captor.capture());
        return captor.getValue();
    }

    @Test
    void anEmptySlotIsIdleAndAppliesNothing() throws Exception {
        assertEquals(ChangeStep.IDLE, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList());
        assertEquals(1, source.closed);
        assertTrue(source.advanced.isEmpty());
    }

    @Test
    void appliesTheNetChangesThenAdvancesTheSlotThenReportsThem() throws Exception {
        List<byte[]> batch = new ArrayList<>(transaction(0x1000, NOON,
                PgOutputFixtures.insert(ORDERS_ID, "1", "first"),
                PgOutputFixtures.insert(ORDERS_ID, "2", "second")));
        batch.addAll(transaction(0x2000, NOON,
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", "changed"),
                PgOutputFixtures.delete(ORDERS_ID, 'K', "2", null)));
        source.batches.add(batch);

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        TableChange change = applied().getFirst();
        assertEquals(List.of(List.of("1", "changed")), change.rows());
        assertEquals(List.of(List.of("2")), change.deletedKeys());
        assertEquals(List.of("0/2000"), source.advanced);
        assertEquals(List.of("public.orders +2 ~1 -1"), run.changes);
        assertEquals(List.of("0/2000"), run.checkpoints);
        assertEquals(1, source.closed);
    }

    @Test
    void aFailureOfTheTargetLeavesTheSlotWhereItWasSoTheBatchIsAppliedAgain() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "first")));
        doThrow(new SQLException("target down")).when(applier).apply(any(), any(), any(), anyList());

        assertThrows(SQLException.class, () -> feed(null).applyNext());

        assertTrue(source.advanced.isEmpty());
        assertTrue(run.changes.isEmpty());
        assertTrue(run.checkpoints.isEmpty());
        assertEquals(1, source.closed);
    }

    @Test
    void anUnchangedValueIsReadBackFromTheSourceRow() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", UNCHANGED)));
        source.current = Optional.of(List.of("1", "toasted"));

        feed(null).applyNext();

        assertEquals(List.of(List.of("1", "toasted")), applied().getFirst().rows());
        assertEquals(List.of("peek", "currentRow [1]", "advance"), source.events);
    }

    @Test
    void anUnchangedValueOfARowTheSourceNoLongerHasIsLeftToItsDelete() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", UNCHANGED)));

        feed(null).applyNext();

        assertTrue(applied().getFirst().rows().isEmpty());
    }

    @Test
    void valuesAreStagedAsTheFullLoadStagesThem() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", null),
                PgOutputFixtures.insert(ORDERS_ID, "2", "")));

        feed(null).applyNext();

        List<List<String>> rows = applied().getFirst().rows();
        assertEquals(Arrays.asList("1", null), rows.get(0));
        assertEquals(List.of("2", ""), rows.get(1));
    }

    @Test
    void aTransactionOfATableThatIsNotReplicatedStillAdvancesTheSlot() throws Exception {
        source.batches.add(List.of(PgOutputFixtures.begin(),
                PgOutputFixtures.relation(7, "public", "audit", "id"), PgOutputFixtures.insert(7, "1"),
                PgOutputFixtures.commit(0x3000, NOON)));

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList());
        assertEquals(List.of("0/3000"), source.advanced);
    }

    @Test
    void stopsBeforeTheFirstTransactionCommittedAfterTheCommitTime() throws Exception {
        List<byte[]> batch = new ArrayList<>(transaction(0x1000, NOON.minusSeconds(60),
                PgOutputFixtures.insert(ORDERS_ID, "1", "before")));
        batch.addAll(transaction(0x2000, NOON.plusSeconds(60), PgOutputFixtures.insert(ORDERS_ID, "2", "after")));
        source.batches.add(batch);
        PostgresChangeFeed feed = feed(new CdcStopPosition(true, NOON));

        assertEquals(ChangeStep.APPLIED, feed.applyNext());
        assertEquals(List.of(List.of("1", "before")), applied().getFirst().rows());
        assertEquals(List.of("0/1000"), source.advanced);

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed.applyNext());
        assertEquals(1, source.advanced.size());
    }

    @Test
    void stopsAtOnceWhenTheFirstTransactionIsAfterTheCommitTime() throws Exception {
        source.batches.add(transaction(0x2000, NOON.plusSeconds(60), PgOutputFixtures.insert(ORDERS_ID, "2", "after")));

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed(new CdcStopPosition(true, NOON)).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList());
        assertTrue(source.advanced.isEmpty());
    }

    @Test
    void stopsOnceTheServerTimeHasPassedWithoutOpeningTheSource() throws Exception {
        assertEquals(ChangeStep.STOPPED_AT_SERVER_TIME,
                feed(new CdcStopPosition(false, Instant.now().minusSeconds(1))).applyNext());

        assertEquals(0, source.opened);
    }

    @Test
    void goesOnBeforeTheServerTime() throws Exception {
        assertEquals(ChangeStep.IDLE, feed(new CdcStopPosition(false, Instant.now().plusSeconds(3600))).applyNext());
    }
}
