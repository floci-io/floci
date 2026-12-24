package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeFeed;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.migration.MySqlChangeSource.MySqlTransaction;
import io.floci.aws.services.dms.migration.MySqlChangeSource.RowEvent;
import io.floci.aws.services.dms.migration.TaskSettings.RecoverableErrors;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MySqlToRedshiftChangesTest {

    private static final TableName ORDERS = new TableName("shop", "orders");

    private FakeMigrationRun run;
    private List<String> availableBinlogs;
    private MySqlBinlogPosition currentPosition;
    private SQLException checkerError;
    private AtomicReference<MySqlBinlogPosition> openedAt;
    private AtomicReference<RecoverableErrors> openedWith;
    private MySqlToRedshiftWorker worker;

    @BeforeEach
    void setUp() throws Exception {
        run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        run.migrationType = "cdc";
        availableBinlogs = List.of("mysql-bin.000001", "mysql-bin.000002");
        currentPosition = new MySqlBinlogPosition("mysql-bin.000002", 412);
        checkerError = null;
        openedAt = new AtomicReference<>();
        openedWith = new AtomicReference<>();

        DmsEndpointResolver resolver = mock(DmsEndpointResolver.class);
        when(resolver.resolveMySqlSource(any())).thenReturn(
                new SourceDatabase("rds-src", DatabaseEngine.MYSQL, "", "admin", "secret"));
        when(resolver.resolveRedshiftTarget(any())).thenReturn(new RedshiftTarget(
                new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin", "secret"));
        when(resolver.openSource(any())).thenAnswer(invocation -> new BackendConnection(mock(Connection.class), null));

        List<SourceTable> catalog = List.of(new SourceTable(ORDERS, false, 0, List.of(
                new SourceColumn("id", "bigint", DmsDataType.of(Name.UINT8), false, 1),
                new SourceColumn("note", "varchar", DmsDataType.wstring(100), true, 0))));
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn(null);

        worker = new MySqlToRedshiftWorker(resolver, mock(RedshiftCsvStager.class), mock(RedshiftTableLoader.class),
                applier, (conn, mappings) -> catalog, (conn, table, lob) -> out -> 0L,
                (conn, tables) -> Map.of(),
                conn -> {
                    if (checkerError != null) {
                        throw checkerError;
                    }
                },
                conn -> currentPosition,
                conn -> availableBinlogs,
                (db, taskArn, pos, layouts, recovery) -> {
                    openedAt.set(pos);
                    openedWith.set(recovery);
                    return mock(MySqlChangeSource.class);
                });
    }

    @Test
    void freshStartRecordsCurrentBinlogPosition() throws Exception {
        assertTrue(worker.replicatesChanges());
        try (ChangeFeed feed = worker.openChanges(run)) {
            assertNotNull(feed);
            assertEquals(List.of("mysql-bin.000002:412"), run.checkpoints);
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000002", 412), openedAt.get());
    }

    @Test
    void opensTheBinlogWithTheTasksRecoverableErrorSettings() throws Exception {
        run = new FakeMigrationRun(TaskSettings.parse(
                "{\"ErrorBehavior\":{\"RecoverableErrorCount\":2,\"RecoverableErrorInterval\":1}}"), Set.of());
        run.migrationType = "cdc";
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new RecoverableErrors(2, 1, true, 1800, true), openedWith.get());
    }

    @Test
    void resumesFromCheckpointAndFailsWhenPurged() throws Exception {
        run.resumed = true;
        run.recoveryCheckpoint = "mysql-bin.000001:154";
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000001", 154), openedAt.get());

        run.recoveryCheckpoint = "mysql-bin.000000:154";
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> worker.openChanges(run));
        assertTrue(error.getMessage().contains("reload-target"));
    }

    @Test
    void supportsCdcStartPositionFormatsAndCdcStartTime() throws Exception {
        run.cdcStartPosition = "checkpoint:V1#27#mysql-bin.000001:1975:-1:2002:1:mysql-bin.000001:1876#0#0#*#0#93";
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000001", 1975), openedAt.get());

        run.cdcStartPosition = "2026-01-01T10:00:00";
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000001", 4), openedAt.get());

        run.cdcStartPosition = null;
        run.cdcStartTime = 1767261600.0;
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000001", 4), openedAt.get());
    }

    @Test
    void resumingIdleTaskWithoutCheckpointHonorsCdcStartPosition() throws Exception {
        run.resumed = true;
        run.recoveryCheckpoint = null;
        run.cdcStartPosition = "mysql-bin.000001:120";
        try (ChangeFeed feed = worker.openChanges(run)) {
            feed.applyNext();
        }
        assertEquals(new MySqlBinlogPosition("mysql-bin.000001", 120), openedAt.get());
        assertEquals(List.of("mysql-bin.000001:120"), run.checkpoints);
    }

    @Test
    void resumingFromCheckpointPreservesTimestampStartFilter() throws Exception {
        run.resumed = true;
        run.recoveryCheckpoint = "mysql-bin.000001:100";
        run.cdcStartPosition = "2026-01-01T10:00:00";

        MySqlChangeSource fakeSource = mock(MySqlChangeSource.class);
        when(fakeSource.pollTransactions(any(Integer.class), any(Duration.class))).thenReturn(List.of(
                new MySqlTransaction(new MySqlBinlogPosition("mysql-bin.000001", 150),
                        Instant.parse("2026-01-01T09:59:59Z"),
                        List.of(new RowEvent.Insert(ORDERS,
                                Map.of("id", 1L, "note", "too-early".getBytes(StandardCharsets.UTF_8)))))));

        DmsEndpointResolver resolver = mock(DmsEndpointResolver.class);
        when(resolver.resolveMySqlSource(any())).thenReturn(
                new SourceDatabase("rds-src", DatabaseEngine.MYSQL, "", "admin", "secret"));
        when(resolver.resolveRedshiftTarget(any())).thenReturn(new RedshiftTarget(
                new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin", "secret"));
        when(resolver.openSource(any())).thenAnswer(invocation -> new BackendConnection(mock(Connection.class), null));
        List<SourceTable> catalog = List.of(new SourceTable(ORDERS, false, 0, List.of(
                new SourceColumn("id", "bigint", DmsDataType.of(Name.UINT8), false, 1),
                new SourceColumn("note", "varchar", DmsDataType.wstring(100), true, 0))));
        RedshiftChangeApplier applier = mock(RedshiftChangeApplier.class);
        when(applier.appliedThrough(any(), any(), any())).thenReturn(null);

        MySqlToRedshiftWorker testWorker = new MySqlToRedshiftWorker(resolver, mock(RedshiftCsvStager.class),
                mock(RedshiftTableLoader.class), applier, (conn, mappings) -> catalog,
                (conn, table, lob) -> out -> 0L, (conn, tables) -> Map.of(), conn -> { },
                conn -> currentPosition, conn -> availableBinlogs, (db, taskArn, pos, layouts, recovery) -> fakeSource);

        try (ChangeFeed feed = testWorker.openChanges(run)) {
            assertEquals(ChangeStep.IDLE, feed.applyNext());
            assertEquals(List.of("mysql-bin.000001:150"), run.checkpoints);
        }
    }

    @Test
    void failsWhenBinlogCheckFails() {
        checkerError = new SQLException("binlog disabled");
        assertThrows(SQLException.class, () -> worker.openChanges(run));
    }
}
