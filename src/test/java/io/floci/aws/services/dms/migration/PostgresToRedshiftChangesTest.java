package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeFeed;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Starts, resumes and releases the changes of a PostgreSQL source against a connection that records its SQL. */
class PostgresToRedshiftChangesTest {

    private static final TableName ORDERS = new TableName("public", "orders");
    private static final TableName AUDIT = new TableName("public", "audit");
    private static final String SLOT_SQL = "pg_replication_slots";

    private List<String> sql;
    private String walLevel;
    /** The plugin and confirmed LSN of the slot the source has, or null for none. */
    private String[] slot;
    private FakeMigrationRun run;
    private PostgresToRedshiftWorker worker;

    @BeforeEach
    void setUp() throws Exception {
        sql = Collections.synchronizedList(new ArrayList<>());
        walLevel = "logical";
        slot = null;
        run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        run.migrationType = "cdc";

        DmsEndpointResolver resolver = mock(DmsEndpointResolver.class);
        when(resolver.resolvePostgresSource(any())).thenReturn(
                new SourceDatabase("rds-src", DatabaseEngine.POSTGRES, "appdb", "pg", "secret"));
        when(resolver.resolveRedshiftTarget(any())).thenReturn(new RedshiftTarget(
                new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin", "secret"));
        when(resolver.openSource(any())).thenAnswer(invocation -> new BackendConnection(connection(), null));

        List<SourceTable> catalog = List.of(
                new SourceTable(ORDERS, false, 0, List.of(
                        new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1),
                        new SourceColumn("note", "text", DmsDataType.of(Name.NCLOB), true, 0))),
                new SourceTable(AUDIT, false, 0, List.of(
                        new SourceColumn("entry", "text", DmsDataType.of(Name.NCLOB), true, 0))));
        worker = new PostgresToRedshiftWorker(resolver, mock(RedshiftCsvStager.class), mock(RedshiftTableLoader.class),
                new RedshiftChangeApplier(mock(RedshiftCsvStager.class), mock(RedshiftTableLoader.class)),
                (conn, mappings, options) -> catalog, (conn, table) -> out -> 0L,
                (backend, slotName, publication) -> mock(ChangeSource.class));
    }

    private Connection connection() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            sql.add(invocation.getArgument(0));
            return false;
        });
        ResultSet wal = mock(ResultSet.class);
        when(wal.next()).thenReturn(true, false);
        when(wal.getString(1)).thenReturn(walLevel);
        when(statement.executeQuery("SHOW wal_level")).thenReturn(wal);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String query = invocation.getArgument(0);
            PreparedStatement prepared = mock(PreparedStatement.class);
            List<String> parameters = new ArrayList<>();
            doAnswer(bind -> {
                parameters.add(bind.getArgument(1));
                return null;
            }).when(prepared).setString(anyInt(), anyString());
            when(prepared.execute()).thenAnswer(execute -> {
                sql.add(query + " " + parameters);
                return true;
            });
            ResultSet result = mock(ResultSet.class);
            if (query.contains(SLOT_SQL) && slot != null) {
                when(result.next()).thenReturn(true, false);
                when(result.getString(1)).thenReturn(slot[0]);
                when(result.getString(2)).thenReturn(slot[1]);
            } else {
                when(result.next()).thenReturn(false);
            }
            when(prepared.executeQuery()).thenReturn(result);
            return prepared;
        });
        return connection;
    }

    private boolean ran(String fragment) {
        return sql.stream().anyMatch(statement -> statement.contains(fragment));
    }

    private ChangeFeed open() throws Exception {
        return worker.openChanges(run);
    }

    @Test
    void replicatesChangesAndSaysSo() {
        assertTrue(worker.replicatesChanges());
    }

    @Test
    void aFreshRunCreatesTheSlotAndPublishesOnlyTablesWithAKey() throws Exception {
        assertNotNull(open());

        assertTrue(ran("pg_create_logical_replication_slot"));
        assertTrue(ran(PostgresToRedshiftWorker.slotName(run)));
        assertTrue(ran("CREATE PUBLICATION \"" + PostgresToRedshiftWorker.publicationName(run)
                + "\" FOR TABLE \"public\".\"orders\" WITH (publish_via_partition_root = true)"), sql.toString());
        assertFalse(ran("DROP PUBLICATION"));
    }

    @Test
    void aFreshRunReplacesTheSlotAnEarlierRunLeft() throws Exception {
        slot = new String[] {"pgoutput", "0/1000"};

        open();

        assertTrue(ran("pg_drop_replication_slot"));
        assertTrue(ran("pg_create_logical_replication_slot"));
    }

    @Test
    void aResumedRunKeepsTheSlotWhereItWas() throws Exception {
        slot = new String[] {"pgoutput", "0/1000"};
        run.resumed = true;

        open();

        assertFalse(ran("pg_create_logical_replication_slot"));
        assertFalse(ran("pg_drop_replication_slot"));
        assertTrue(ran("CREATE PUBLICATION"));
    }

    @Test
    void aResumedRunWhoseSlotIsGoneFails() {
        run.resumed = true;
        run.recoveryCheckpoint = "0/1000";

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("reload-target"), failure.getMessage());
    }

    @Test
    void aResumedRunThatNeverCapturedAnythingCreatesTheSlot() throws Exception {
        run.resumed = true;

        open();

        assertTrue(ran("pg_create_logical_replication_slot"));
    }

    @Test
    void aResumedRunWhoseFullLoadFinishedFailsWithoutItsSlotEvenBeforeAnyCheckpoint() {
        run.resumed = true;
        run.fullLoadDone = true;
        run.migrationType = "full-load-and-cdc";

        assertThrows(IllegalStateException.class, this::open);
        assertFalse(ran("pg_create_logical_replication_slot"));
    }

    @Test
    void aResumedCdcTaskWithoutACheckpointCreatesItsFirstSlot() throws Exception {
        run.resumed = true;
        run.fullLoadDone = true;
        run.migrationType = "cdc";

        open();

        assertTrue(ran("pg_create_logical_replication_slot"));
    }

    @Test
    void aSourceThatDoesNotDecodeLogicallyFails() {
        walLevel = "replica";

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("rds.logical_replication"), failure.getMessage());
        assertFalse(ran("pg_create_logical_replication_slot"));
    }

    @Test
    void aStartTimeIsRefusedAsPostgreSqlCannotMapATimeToAPosition() {
        run.cdcStartTime = 1_700_000_000.0;

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("CdcStartTime"), failure.getMessage());
    }

    @Test
    void aStartPositionNeedsTheSlotToExist() {
        run.cdcStartPosition = "0/2000";

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("to exist"), failure.getMessage());
    }

    @Test
    void aStartPositionAheadOfTheSlotMovesTheSlotThere() throws Exception {
        slot = new String[] {"pgoutput", "0/1000"};
        run.cdcStartPosition = "0/2000";

        open();

        assertTrue(sql.stream().anyMatch(statement ->
                statement.contains("pg_replication_slot_advance") && statement.contains("0/2000")), sql.toString());
        assertFalse(ran("pg_create_logical_replication_slot"));
        assertFalse(ran("pg_drop_replication_slot"));
    }

    @Test
    void aStartPositionBehindTheSlotIsRefused() {
        slot = new String[] {"pgoutput", "0/3000"};
        run.cdcStartPosition = "0/2000";

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("before 0/3000"), failure.getMessage());
    }

    @Test
    void aSlotThatDecodesWithAnotherPluginIsRefused() {
        slot = new String[] {"test_decoding", "0/1000"};
        run.resumed = true;

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::open);

        assertTrue(failure.getMessage().contains("pgoutput"), failure.getMessage());
    }

    @Test
    void aSlotNamedByTheEndpointIsUsedAndNeverDropped() throws Exception {
        run.sourceEndpoint.putObject("PostgreSQLSettings").put("SlotName", "my_slot");
        slot = new String[] {"pgoutput", "0/1000"};

        open();
        worker.releaseChanges(run);

        assertFalse(ran("pg_create_logical_replication_slot"));
        assertFalse(ran("pg_drop_replication_slot"));
        assertTrue(ran("DROP PUBLICATION IF EXISTS \"" + PostgresToRedshiftWorker.publicationName(run) + "\""));
    }

    @Test
    void releasingTheChangesDropsThePublicationAndTheSlotTheTaskOwns() throws Exception {
        slot = new String[] {"pgoutput", "0/1000"};

        worker.releaseChanges(run);

        assertTrue(ran("DROP PUBLICATION IF EXISTS \"" + PostgresToRedshiftWorker.publicationName(run) + "\""));
        assertTrue(ran("pg_drop_replication_slot"));
    }

    @Test
    void anUnreadableStopPositionFailsTheTaskBeforeItTouchesTheSource() {
        run.cdcStopPosition = "tomorrow";

        assertThrows(IllegalArgumentException.class, this::open);

        assertTrue(sql.isEmpty());
    }

    @Test
    void theSlotNameIsStableAndFitsPostgresIdentifiers() {
        String name = PostgresToRedshiftWorker.slotName(run);

        assertEquals(name, PostgresToRedshiftWorker.slotName(run));
        assertTrue(name.matches("[a-z0-9_]+"), name);
        assertTrue(PostgresToRedshiftWorker.publicationName(run).length() <= 63);
    }
}
