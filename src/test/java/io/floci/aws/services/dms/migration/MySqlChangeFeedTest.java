package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.MySqlChangeSource.MySqlTransaction;
import io.floci.aws.services.dms.migration.MySqlChangeSource.RowEvent;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.TableChange;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySqlChangeFeedTest {

    private static final TableName ORDERS = new TableName("shop", "orders");
    private static final RedshiftTarget TARGET = new RedshiftTarget(
            new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin", "secret");

    private static Map<TableName, ChangeTable> tables() {
        SourceTable source = new SourceTable(ORDERS, false, 0, List.of(
                new SourceColumn("id", "bigint", DmsDataType.of(Name.UINT8), false, 1),
                new SourceColumn("note", "varchar", DmsDataType.wstring(100), true, 0)));
        TableTransformations transformations = TableTransformations.from(TableMappings.parse(
                "{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"all\","
                        + "\"object-locator\":{\"schema-name\":\"%\",\"table-name\":\"%\"},\"rule-action\":\"include\"}]}"));
        RedshiftTargetPlan plan = RedshiftTargetPlan.of(List.of(source), transformations, null).getFirst();
        return Map.of(ORDERS, ChangeTable.of(source, plan));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void appliesNetChangesHandlesKeyChangeAndTruncate() throws Exception {
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        List<List<TableChange>> applied = new ArrayList<>();
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn(null);
        doAnswer(invocation -> {
            applied.add(invocation.getArgument(3));
            return Map.of();
        }).when(applier).apply(any(), any(), any(), anyList(), anyString());

        MySqlTransaction tx1 = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 200),
                Instant.parse("2026-01-01T10:00:00Z"),
                List.of(
                        new RowEvent.Insert(ORDERS, Map.of("id", 1L, "note", utf8("first"))),
                        new RowEvent.Update(ORDERS,
                                Map.of("id", 1L, "note", utf8("first")),
                                Map.of("id", 10L, "note", utf8("moved"))),
                        new RowEvent.Delete(ORDERS, Map.of("id", 2L, "note", utf8("gone")))));
        MySqlChangeSource source = new FakeMySqlChangeSource(List.of(List.of(tx1)));
        MySqlChangeFeed feed = new MySqlChangeFeed(run, tables(), Map.of(),
                pos -> source, applier, TARGET, RedshiftEndpointOptions.from(run.targetEndpoint()),
                null, new MySqlBinlogPosition("mysql-bin.000001", 4), null, 32);

        assertEquals(ChangeStep.APPLIED, feed.applyNext());
        assertEquals(1, applied.size());
        TableChange change = applied.getFirst().getFirst();
        assertEquals(1, change.rows().size());
        assertEquals(List.of("10", "moved"), change.rows().getFirst().values());
        assertTrue(change.deletedKeys().contains(List.of("1")));
        assertTrue(change.deletedKeys().contains(List.of("2")));
        assertEquals(List.of("mysql-bin.000001:200"), run.checkpoints);
    }

    @Test
    void failsWhenTheSourceNoLongerHasAReplicatedColumn() throws Exception {
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn(null);
        MySqlTableLayout renamed = new MySqlTableLayout(Map.of(0, "id", 1, "memo"), Map.of(), Map.of(), Map.of());
        MySqlTransaction transaction = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 200),
                Instant.parse("2026-01-01T10:00:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 1L, "memo", utf8("first")), renamed)));
        MySqlChangeSource source = new FakeMySqlChangeSource(List.of(List.of(transaction)));
        MySqlChangeFeed feed = new MySqlChangeFeed(run, tables(), Map.of(),
                pos -> source, applier, TARGET, RedshiftEndpointOptions.from(run.targetEndpoint()),
                null, new MySqlBinlogPosition("mysql-bin.000001", 4), null, 32);

        IllegalStateException failure = assertThrows(IllegalStateException.class, feed::applyNext);
        assertTrue(failure.getMessage().contains("Column note of source table shop.orders"),
                failure.getMessage());
        verify(applier, never()).apply(any(), any(), any(), anyList(), anyString());
    }

    @Test
    void skipsTransactionsAlreadyAppliedAndRespectsStartAndStopTimes() throws Exception {
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        List<List<TableChange>> applied = new ArrayList<>();
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn("mysql-bin.000001:200");
        doAnswer(invocation -> {
            applied.add(invocation.getArgument(3));
            return Map.of();
        }).when(applier).apply(any(), any(), any(), anyList(), anyString());

        MySqlTransaction tooEarly = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 100),
                Instant.parse("2026-01-01T09:00:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 1L, "note", utf8("early")))));
        MySqlTransaction already = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 200),
                Instant.parse("2026-01-01T10:00:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 2L, "note", utf8("dup")))));
        MySqlTransaction fresh = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 300),
                Instant.parse("2026-01-01T10:05:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 3L, "note", utf8("ok")))));
        MySqlTransaction afterStop = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 400),
                Instant.parse("2026-01-01T11:00:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 4L, "note", utf8("late")))));

        MySqlChangeSource source = new FakeMySqlChangeSource(List.of(
                List.of(tooEarly, already, fresh, afterStop),
                List.of()));
        CdcStopPosition stop = CdcStopPosition.parse("commit_time:2026-01-01T10:30:00");
        MySqlChangeFeed feed = new MySqlChangeFeed(run, tables(), Map.of(),
                pos -> source, applier, TARGET, RedshiftEndpointOptions.from(run.targetEndpoint()),
                stop, new MySqlBinlogPosition("mysql-bin.000001", 4),
                Instant.parse("2026-01-01T09:30:00Z"), 32);

        assertEquals(ChangeStep.APPLIED, feed.applyNext());
        assertEquals(1, applied.size());
        assertEquals(1, applied.getFirst().getFirst().rows().size());
        assertEquals(List.of("3", "ok"), applied.getFirst().getFirst().rows().getFirst().values());
        assertEquals(List.of("mysql-bin.000001:300"), run.checkpoints);

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed.applyNext());
        verify(applier).apply(any(), any(), any(), anyList(), anyString());
    }

    @Test
    void emptyTransactionAdvancesCheckpointAndStopsWithoutPollingAfterCommitStop() throws Exception {
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn(null);

        MySqlTransaction emptyBeforeStop = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 150),
                Instant.parse("2026-01-01T10:00:00Z"),
                List.of());
        MySqlTransaction emptyAfterStop = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 250),
                Instant.parse("2026-01-01T11:00:00Z"),
                List.of());
        MySqlTransaction clockSkewEarlier = new MySqlTransaction(
                new MySqlBinlogPosition("mysql-bin.000001", 350),
                Instant.parse("2026-01-01T10:05:00Z"),
                List.of(new RowEvent.Insert(ORDERS, Map.of("id", 99L, "note", utf8("must-not-apply")))));

        MySqlChangeSource source = new FakeMySqlChangeSource(List.of(
                List.of(emptyBeforeStop),
                List.of(emptyAfterStop),
                List.of(clockSkewEarlier)));
        CdcStopPosition stop = CdcStopPosition.parse("commit_time:2026-01-01T10:30:00");
        MySqlChangeFeed feed = new MySqlChangeFeed(run, tables(), Map.of(),
                pos -> source, applier, TARGET, RedshiftEndpointOptions.from(run.targetEndpoint()),
                stop, new MySqlBinlogPosition("mysql-bin.000001", 4), null, 32);

        assertEquals(ChangeStep.IDLE, feed.applyNext());
        assertEquals(List.of("mysql-bin.000001:150"), run.checkpoints);

        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed.applyNext());
        assertEquals(ChangeStep.STOPPED_AT_COMMIT_TIME, feed.applyNext());
        verify(applier, never()).apply(any(), any(), any(), anyList(), anyString());
    }

    private static final class FakeMySqlChangeSource implements MySqlChangeSource {
        private final List<List<MySqlTransaction>> batches;
        private int index;

        FakeMySqlChangeSource(List<List<MySqlTransaction>> batches) {
            this.batches = batches;
        }

        @Override
        public List<MySqlTransaction> pollTransactions(int maxChanges, Duration wait) {
            if (index >= batches.size()) {
                return List.of();
            }
            return batches.get(index++);
        }

        @Override
        public void close() {
        }
    }
}
