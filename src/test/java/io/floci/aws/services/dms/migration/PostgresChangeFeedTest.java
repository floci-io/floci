package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.ChangedRow;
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
import java.util.Set;

import static io.floci.aws.services.dms.migration.PgOutputFixtures.UNCHANGED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PostgresChangeFeedTest {

    private static final TableName ORDERS = new TableName("public", "orders");
    private static final int ORDERS_ID = 16384;
    private static final Instant NOON = Instant.parse("2026-12-22T12:00:00Z");

    /** A slot that returns {@code batches} one peek at a time, and records what happens to it. */
    private static final class FakeSource implements ChangeSource {
        final List<List<byte[]>> batches = new ArrayList<>();
        final List<String> advanced = new ArrayList<>();
        final List<String> idleAdvances = new ArrayList<>();
        boolean failAdvance;
        final List<Integer> limits = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        int opened;
        int closed;

        @Override
        public List<byte[]> peek(int limit) {
            events.add("peek");
            limits.add(limit);
            return batches.isEmpty() ? List.of() : batches.removeFirst();
        }

        @Override
        public String currentLsn() {
            events.add("currentLsn");
            return "0/9000";
        }

        @Override
        public void advanceToAtLeast(String lsn) {
            events.add("advanceToAtLeast " + lsn);
            idleAdvances.add(lsn);
        }

        @Override
        public void advance(String lsn) throws SQLException {
            if (failAdvance) {
                throw new SQLException("the source is gone");
            }
            events.add("advance");
            advanced.add(lsn);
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

    private static List<List<String>> rows(TableChange change) {
        return change.rows().stream().map(ChangedRow::values).toList();
    }

    @SuppressWarnings("unchecked")
    private List<TableChange> applied() throws Exception {
        ArgumentCaptor<List<TableChange>> captor = ArgumentCaptor.forClass(List.class);
        verify(applier).apply(any(), any(), any(), captor.capture(), any());
        return captor.getValue();
    }

    @Test
    void anEmptySlotIsIdleAndAppliesNothing() throws Exception {
        assertEquals(ChangeStep.IDLE, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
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
        assertEquals(List.of(List.of("1", "changed")), rows(change));
        assertEquals(List.of(List.of("2")), change.deletedKeys());
        assertEquals(List.of("0/2000"), source.advanced);
        assertEquals(List.of("public.orders +2 ~1 -1"), run.changes);
        assertEquals(List.of("0/2000"), run.checkpoints);
    }

    @Test
    void aFailureOfTheTargetLeavesTheSlotWhereItWasSoTheBatchIsAppliedAgain() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "first")));
        doThrow(new SQLException("target down")).when(applier).apply(any(), any(), any(), anyList(), any());

        assertThrows(SQLException.class, () -> feed(null).applyNext());

        assertTrue(source.advanced.isEmpty());
        assertTrue(run.changes.isEmpty());
        assertTrue(run.checkpoints.isEmpty());
        assertEquals(1, source.closed);
        assertEquals(1, source.opened);
    }

    @Test
    void anUnchangedValueIsLeftForTheTargetRowAndNeverReadFromTheSource() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", UNCHANGED)));

        feed(null).applyNext();

        ChangedRow row = applied().getFirst().rows().getFirst();
        assertEquals(Arrays.asList("1", null), row.values());
        assertEquals(Set.of(1), row.unchanged());
        assertEquals(List.of("1"), row.priorKey());
        assertEquals(List.of("currentLsn", "peek", "advance"), source.events);
    }

    @Test
    void anUnchangedValueOfARowWhoseKeyChangedIsLookedUpByTheOldKey() throws Exception {
        source.batches.add(transaction(0x1000, NOON,
                PgOutputFixtures.update(ORDERS_ID, 'K', List.of("1"), "2", UNCHANGED)));

        feed(null).applyNext();

        TableChange change = applied().getFirst();
        assertEquals(List.of("1"), change.rows().getFirst().priorKey());
        assertEquals(List.of(List.of("1")), change.deletedKeys());
    }

    @Test
    void valuesAreStagedAsTheFullLoadStagesThem() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", null),
                PgOutputFixtures.insert(ORDERS_ID, "2", "")));

        feed(null).applyNext();

        List<List<String>> rows = rows(applied().getFirst());
        assertEquals(Arrays.asList("1", null), rows.get(0));
        assertEquals(List.of("2", ""), rows.get(1));
    }

    @Test
    void aTransactionOfATableThatIsNotReplicatedStillAdvancesTheSlot() throws Exception {
        source.batches.add(List.of(PgOutputFixtures.begin(),
                PgOutputFixtures.relation(7, "public", "audit", "id"), PgOutputFixtures.insert(7, "1"),
                PgOutputFixtures.commit(0x3000, NOON)));

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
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
        assertEquals(List.of(List.of("1", "before")), rows(applied().getFirst()));
        assertEquals(List.of("0/1000"), source.advanced);

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed.applyNext());
        assertEquals(1, source.advanced.size());
    }

    @Test
    void stopsAtOnceWhenTheFirstTransactionIsAfterTheCommitTime() throws Exception {
        source.batches.add(transaction(0x2000, NOON.plusSeconds(60), PgOutputFixtures.insert(ORDERS_ID, "2", "after")));

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed(new CdcStopPosition(true, NOON)).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
        assertTrue(source.advanced.isEmpty());
    }

    @Test
    void stopsOnceTheServerTimeHasPassedAndNothingIsLeftToDrain() throws Exception {
        assertEquals(ChangeStep.STOPPED_AT_SERVER_TIME,
                feed(new CdcStopPosition(false, Instant.now().minusSeconds(1))).applyNext());

    }

    @Test
    void goesOnBeforeTheServerTime() throws Exception {
        assertEquals(ChangeStep.IDLE, feed(new CdcStopPosition(false, Instant.now().plusSeconds(3600))).applyNext());
    }

    @Test
    void oneConnectionServesEveryCallUntilTheFeedIsClosed() throws Exception {
        PostgresChangeFeed feed = feed(null);

        feed.applyNext();
        feed.applyNext();
        assertEquals(1, source.opened);
        assertEquals(0, source.closed);

        feed.close();
        assertEquals(1, source.closed);
    }

    @Test
    void aQuietSlotFollowsTheLogSoTheSourceKeepsNoOldWal() throws Exception {
        assertEquals(ChangeStep.IDLE, feed(null).applyNext());

        assertEquals(List.of("0/9000"), source.idleAdvances);
    }

    @Test
    void aTransactionLargerThanABatchIsReadByAskingForMore() throws Exception {
        List<byte[]> open = new ArrayList<>();
        open.add(PgOutputFixtures.begin());
        open.add(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"));
        for (int i = 0; i < PostgresChangeFeed.BATCH_CHANGES - 2; i++) {
            open.add(PgOutputFixtures.insert(ORDERS_ID, Integer.toString(i), "row"));
        }
        List<byte[]> whole = new ArrayList<>(open);
        whole.add(PgOutputFixtures.commit(0x5000, NOON));
        source.batches.add(open);
        source.batches.add(whole);

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        assertEquals(List.of(PostgresChangeFeed.BATCH_CHANGES, PostgresChangeFeed.BATCH_CHANGES * 8), source.limits);
        assertEquals(List.of("0/5000"), source.advanced);
        assertEquals(PostgresChangeFeed.BATCH_CHANGES - 2, rows(applied().getFirst()).size());
    }

    @Test
    void aServerTimeStopAppliesWhatIsCommittedBeforeItThenStops() throws Exception {
        Instant stopAt = Instant.now().minusSeconds(60);
        source.batches.add(transaction(0x1000, stopAt.minusSeconds(10), PgOutputFixtures.insert(ORDERS_ID, "1", "a")));
        PostgresChangeFeed feed = feed(new CdcStopPosition(false, stopAt));

        assertEquals(ChangeStep.APPLIED, feed.applyNext());
        assertEquals(List.of("0/1000"), source.advanced);
        assertEquals(ChangeStep.STOPPED_AT_SERVER_TIME, feed.applyNext());
    }

    @Test
    void aServerTimeStopLeavesOutWhatIsCommittedAfterIt() throws Exception {
        Instant stopAt = Instant.now().minusSeconds(60);
        List<byte[]> batch = new ArrayList<>(transaction(0x1000, stopAt.minusSeconds(10),
                PgOutputFixtures.insert(ORDERS_ID, "1", "before")));
        batch.addAll(transaction(0x2000, stopAt.plusSeconds(10), PgOutputFixtures.insert(ORDERS_ID, "2", "after")));
        source.batches.add(batch);
        PostgresChangeFeed feed = feed(new CdcStopPosition(false, stopAt));

        feed.applyNext();

        assertEquals(List.of(List.of("1", "before")), rows(applied().getFirst()));
        assertEquals(ChangeStep.STOPPED_AT_SERVER_TIME, feed.applyNext());
    }

    @Test
    void aRowTheTargetNoLongerHoldsIsNotCountedAsWritten() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", UNCHANGED)));
        when(applier.apply(any(), any(), any(), anyList(), any())).thenAnswer(invocation -> {
            List<TableChange> changes = invocation.getArgument(3);
            return Map.of(changes.getFirst().table(), 1L);
        });

        feed(null).applyNext();

        assertEquals(List.of("public.orders +0 ~0 -0"), run.changes);
    }

    @Test
    void aTransactionTheTargetCommittedBeforeARestartIsNotAppliedAgain() throws Exception {
        when(applier.appliedThrough(any(), any())).thenReturn("0/1000");
        List<byte[]> batch = new ArrayList<>(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "done")));
        batch.add(PgOutputFixtures.begin());
        batch.add(PgOutputFixtures.insert(ORDERS_ID, "2", "new"));
        batch.add(PgOutputFixtures.commit(0x2000, NOON));
        source.batches.add(batch);

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        assertEquals(List.of(List.of("2", "new")), rows(applied().getFirst()));
        assertEquals(List.of("0/2000"), source.advanced);
        verify(applier).apply(any(), any(), any(), anyList(), eq("0/2000"));
    }

    @Test
    void aTransactionAppliedButNotYetCountedIsCountedOnceAfterARestart() throws Exception {
        when(applier.appliedThrough(any(), any())).thenReturn("0/2000");
        run.countedThrough.put(ORDERS, "0/1000");
        List<byte[]> batch = new ArrayList<>(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "counted")));
        batch.addAll(transaction(0x2000, NOON, PgOutputFixtures.insert(ORDERS_ID, "2", "applied")));
        source.batches.add(batch);

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
        assertEquals(List.of("public.orders +1 ~0 -0"), run.changes);
        assertEquals("0/2000", run.countedThrough.get(ORDERS));
        assertEquals(List.of("0/2000"), source.advanced);
    }

    @Test
    void aTransactionAlreadyCountedAndAppliedIsNeitherCountedNorApplied() throws Exception {
        when(applier.appliedThrough(any(), any())).thenReturn("0/1000");
        run.countedThrough.put(ORDERS, "0/1000");
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "done")));

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
        assertTrue(run.changes.isEmpty());
        assertEquals(List.of("0/1000"), source.advanced);
    }

    @Test
    void theCheckpointIsRecordedBeforeTheSlotMoves() throws Exception {
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "a")));
        source.failAdvance = true;

        assertThrows(SQLException.class, () -> feed(null).applyNext());

        assertEquals(List.of("0/1000"), run.checkpoints);
    }

    @Test
    void aTableThatFailedItsLoadGetsNoChanges() throws Exception {
        run.errored = Set.of(ORDERS);
        source.batches.add(transaction(0x1000, NOON, PgOutputFixtures.insert(ORDERS_ID, "1", "a")));

        assertEquals(ChangeStep.APPLIED, feed(null).applyNext());

        verify(applier, never()).apply(any(), any(), any(), anyList(), any());
        assertTrue(run.changes.isEmpty());
        assertEquals(List.of("0/1000"), source.advanced);
    }
}
