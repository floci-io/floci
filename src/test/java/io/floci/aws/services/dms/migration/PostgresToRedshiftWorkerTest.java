package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceColumn;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceTable;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PostgresToRedshiftWorkerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TableName ORDERS = new TableName("public", "orders");
    private static final TableName CUSTOMERS = new TableName("public", "customers");

    private DmsEndpointResolver endpointResolver;
    private S3Service s3Service;
    private ServiceRoleAuthorizer roleAuthorizer;
    private IamService iamService;
    private List<String> executedSql;
    private List<TableName> catalogTables;

    @BeforeEach
    void setUp() throws Exception {
        endpointResolver = mock(DmsEndpointResolver.class);
        s3Service = mock(S3Service.class);
        roleAuthorizer = mock(ServiceRoleAuthorizer.class);
        iamService = mock(IamService.class);
        executedSql = Collections.synchronizedList(new ArrayList<>());
        catalogTables = new ArrayList<>(List.of(ORDERS, CUSTOMERS));

        when(endpointResolver.resolvePostgresSource(any())).thenReturn(
                new SourceDatabase("rds-src", DatabaseEngine.POSTGRES, "appdb", "pg", "secret"));
        when(endpointResolver.resolveRedshiftTarget(any())).thenReturn(
                new RedshiftTarget(new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"),
                        "dev", "admin", "secret"));
        when(endpointResolver.openSource(any())).thenAnswer(invocation ->
                new BackendConnection(mock(Connection.class), () -> { }));
        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class))).thenReturn(new S3Object());
    }

    @Test
    void supportsPostgresAndAuroraPostgresToRedshiftOnly() throws SQLException {
        PostgresToRedshiftWorker worker = worker((t, out) -> 0L, sql -> { });
        assertTrue(worker.supports("postgres", "redshift"));
        assertTrue(worker.supports("aurora-postgresql", "redshift"));
        assertFalse(worker.supports("mysql", "redshift"));
        assertFalse(worker.supports("postgres", "s3"));
    }

    @Test
    void preparesSchemaAndTablesPerPrepModeSkipsCompletedAndRunsCopies() throws Exception {
        for (String prepMode : List.of(TaskSettings.DROP_AND_CREATE, TaskSettings.TRUNCATE_BEFORE_LOAD,
                TaskSettings.DO_NOTHING)) {
            executedSql.clear();
            FakeRun run = new FakeRun(
                    TaskSettings.parse("{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"" + prepMode
                            + "\",\"MaxFullLoadSubTasks\":1},\"TargetMetadata\":{\"TargetSchema\":\"analytics\"}}"),
                    Set.of(CUSTOMERS));

            PostgresToRedshiftWorker worker = worker((table, out) -> {
                out.write("1,first\n".getBytes(StandardCharsets.UTF_8));
                return 1L;
            }, sql -> { });
            worker.fullLoad(run);

            assertEquals(List.of(ORDERS), run.queued);
            assertEquals(List.of(ORDERS), run.completed);
            assertEquals(List.of(1L), run.completedRows);
            assertTrue(run.failed.isEmpty());
            assertTrue(executedSql.get(0).equals("CREATE SCHEMA IF NOT EXISTS \"analytics\""));
            if (TaskSettings.DROP_AND_CREATE.equals(prepMode)) {
                assertEquals("DROP TABLE IF EXISTS \"analytics\".\"orders\"", executedSql.get(1));
                assertTrue(executedSql.get(2).startsWith("CREATE TABLE \"analytics\".\"orders\" ("));
            } else if (TaskSettings.TRUNCATE_BEFORE_LOAD.equals(prepMode)) {
                assertTrue(executedSql.get(1).startsWith("CREATE TABLE IF NOT EXISTS \"analytics\".\"orders\" ("));
                assertEquals("TRUNCATE TABLE \"analytics\".\"orders\"", executedSql.get(2));
            } else {
                assertTrue(executedSql.get(1).startsWith("CREATE TABLE IF NOT EXISTS \"analytics\".\"orders\" ("));
            }
            assertTrue(executedSql.stream().anyMatch(sql -> sql.contains("\"note\" VARCHAR(32768)")));
            assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("COPY \"analytics\".\"orders\" ")));
            verify(s3Service, atLeastOnce()).deleteObject(anyString(), anyString());
        }
    }

    @Test
    void isolatesPerTableFailureAndCancelsOnStopRequest() throws Exception {
        FakeRun failureRun = new FakeRun(TaskSettings.defaults(), Set.of());
        PostgresToRedshiftWorker failingWorker = worker((table, out) -> {
            if (table.name().equals(ORDERS)) {
                throw new SQLException("source read error");
            }
            out.write("10,ok\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { });
        failingWorker.fullLoad(failureRun);

        assertEquals(List.of(ORDERS), failureRun.failed);
        assertEquals(List.of(CUSTOMERS), failureRun.completed);

        FakeRun stopRun = new FakeRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":1}}"), Set.of());
        PostgresToRedshiftWorker stoppingWorker = worker((table, out) -> {
            out.write("1,row1\n".getBytes(StandardCharsets.UTF_8));
            stopRun.stop = true;
            out.write("2,row2\n".getBytes(StandardCharsets.UTF_8));
            return 2L;
        }, sql -> { });
        stoppingWorker.fullLoad(stopRun);

        assertEquals(List.of(ORDERS, CUSTOMERS), stopRun.cancelled);
        assertTrue(stopRun.completed.isEmpty());

        FakeRun stopDuringCopyRun = new FakeRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":1}}"), Set.of());
        PostgresToRedshiftWorker stopDuringCopyWorker = worker((table, out) -> {
            out.write("1,row1\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> {
            if (sql.startsWith("COPY ")) {
                stopDuringCopyRun.stop = true;
            }
        });
        stopDuringCopyWorker.fullLoad(stopDuringCopyRun);

        assertEquals(List.of(ORDERS, CUSTOMERS), stopDuringCopyRun.cancelled);
        assertTrue(stopDuringCopyRun.completed.isEmpty());
    }

    @Test
    void keepsTableCompletedOnceCopyCommitsEvenIfStopOrCloseFailureFollows() throws Exception {
        FakeRun stopAtCommitRun = new FakeRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":1}}"), Set.of());
        PostgresToRedshiftWorker stopAtCommitWorker = worker((table, out) -> {
            out.write("1,row1\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { }, conn -> doAnswer(invocation -> {
            stopAtCommitRun.stop = true;
            return null;
        }).when(conn).commit());
        stopAtCommitWorker.fullLoad(stopAtCommitRun);

        assertEquals(List.of(ORDERS), stopAtCommitRun.completed);
        assertEquals(List.of(1L), stopAtCommitRun.completedRows);
        assertEquals(List.of(CUSTOMERS), stopAtCommitRun.cancelled);
        assertTrue(stopAtCommitRun.failed.isEmpty());

        FakeRun closeFailureRun = new FakeRun(TaskSettings.defaults(), Set.of());
        PostgresToRedshiftWorker closeFailureWorker = worker((table, out) -> {
            out.write("1,row1\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { }, conn -> doThrow(new SQLException("connection reset")).when(conn).close());
        closeFailureWorker.fullLoad(closeFailureRun);

        assertEquals(2, closeFailureRun.completed.size());
        assertTrue(closeFailureRun.failed.isEmpty());
        assertTrue(closeFailureRun.cancelled.isEmpty());
    }

    @Test
    void runsUpToMaxFullLoadSubTasksConcurrentlyAndFailsTableOnIamGetObjectRefusal() throws Exception {
        FakeRun parallelRun = new FakeRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":2}}"), Set.of());
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        PostgresToRedshiftWorker parallelWorker = worker((table, out) -> {
            int now = concurrent.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            bothStarted.countDown();
            try {
                assertTrue(bothStarted.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            concurrent.decrementAndGet();
            out.write("1,ok\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { });
        parallelWorker.fullLoad(parallelRun);
        assertEquals(2, peak.get());
        assertEquals(2, parallelRun.completed.size());

        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(invocation -> {
                    List<?> permissions = invocation.getArgument(4);
                    String action = permissions.isEmpty() ? "" : permissions.get(0).toString();
                    return action.contains("s3:GetObject") ? Optional.of("AccessDenied") : Optional.empty();
                });
        FakeRun iamFailRun = new FakeRun(TaskSettings.defaults(), Set.of());
        executedSql.clear();
        PostgresToRedshiftWorker iamFailWorker = worker((table, out) -> {
            out.write("1,ok\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { });
        iamFailWorker.fullLoad(iamFailRun);

        assertEquals(2, iamFailRun.failed.size());
        assertTrue(executedSql.stream().noneMatch(sql -> sql.startsWith("COPY ")));

        PostgresToRedshiftWorker duplicateWorker = new PostgresToRedshiftWorker(
                endpointResolver,
                new RedshiftCsvStager(s3Service, roleAuthorizer),
                new RedshiftTableLoader(roleAuthorizer, iamService, (url, props) -> mock(Connection.class)),
                (conn, mappings, options) -> List.of(
                        new SourceTable(new TableName("sales", "orders"), false, 0, List.of(
                                new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1))),
                        new SourceTable(new TableName("archive", "orders"), false, 0, List.of(
                                new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1)))),
                (conn, table) -> out -> 0L);
        FakeRun duplicateRun = new FakeRun(
                TaskSettings.parse("{\"TargetMetadata\":{\"TargetSchema\":\"analytics\"}}"), Set.of());
        assertThrows(IllegalArgumentException.class,
                () -> duplicateWorker.fullLoad(duplicateRun));
    }

    private PostgresToRedshiftWorker worker(TableRows rows, SqlHook sqlHook) throws SQLException {
        return worker(rows, sqlHook, conn -> { });
    }

    private PostgresToRedshiftWorker worker(TableRows rows, SqlHook sqlHook, ConnectionSetup connectionSetup)
            throws SQLException {
        RedshiftCsvStager stager = new RedshiftCsvStager(s3Service, roleAuthorizer);
        RedshiftTableLoader loader = new RedshiftTableLoader(roleAuthorizer, iamService, (url, props) -> {
            Connection conn = mock(Connection.class);
            Statement stmt = mock(Statement.class);
            when(conn.createStatement()).thenReturn(stmt);
            when(stmt.execute(anyString())).thenAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                sqlHook.onExecute(sql);
                executedSql.add(sql);
                return false;
            });
            connectionSetup.apply(conn);
            return conn;
        });
        return new PostgresToRedshiftWorker(
                endpointResolver,
                stager,
                loader,
                (conn, mappings, options) -> List.of(
                        new SourceTable(ORDERS, false, 10, List.of(
                                new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1),
                                new SourceColumn("note", "text", DmsDataType.of(Name.NCLOB), true, 0))),
                        new SourceTable(CUSTOMERS, false, 5, List.of(
                                new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1),
                                new SourceColumn("name", "text", DmsDataType.of(Name.NCLOB), false, 0)))),
                (conn, table) -> out -> rows.write(table, out));
    }

    @FunctionalInterface
    private interface TableRows {
        long write(SourceTable table, OutputStream out) throws SQLException, IOException;
    }

    @FunctionalInterface
    private interface SqlHook {
        void onExecute(String sql) throws SQLException;
    }

    @FunctionalInterface
    private interface ConnectionSetup {
        void apply(Connection conn) throws SQLException;
    }

    private static final class FakeRun implements DmsMigrationRun {
        private final TaskSettings settings;
        private final Set<TableName> completedBefore;
        private final List<TableName> queued = Collections.synchronizedList(new ArrayList<>());
        private final List<TableName> completed = Collections.synchronizedList(new ArrayList<>());
        private final List<Long> completedRows = Collections.synchronizedList(new ArrayList<>());
        private final List<TableName> failed = Collections.synchronizedList(new ArrayList<>());
        private final List<TableName> cancelled = Collections.synchronizedList(new ArrayList<>());
        private volatile boolean stop;

        private FakeRun(TaskSettings settings, Set<TableName> completedBefore) {
            this.settings = settings;
            this.completedBefore = completedBefore;
        }

        @Override
        public String accountId() {
            return "000000000000";
        }

        @Override
        public String region() {
            return "us-east-1";
        }

        @Override
        public String taskArn() {
            return "arn:aws:dms:us-east-1:000000000000:task:t1";
        }

        @Override
        public String migrationType() {
            return "full-load";
        }

        @Override
        public ObjectNode sourceEndpoint() {
            return MAPPER.createObjectNode();
        }

        @Override
        public ObjectNode targetEndpoint() {
            ObjectNode endpoint = MAPPER.createObjectNode();
            endpoint.putObject("RedshiftSettings")
                    .put("BucketName", "stage-bucket")
                    .put("ServiceAccessRoleArn", "arn:aws:iam::000000000000:role/dms-redshift");
            return endpoint;
        }

        @Override
        public String sourcePassword() {
            return "secret";
        }

        @Override
        public String targetPassword() {
            return "secret";
        }

        @Override
        public TableMappings tableMappings() {
            return TableMappings.parse("{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\","
                    + "\"rule-name\":\"all\",\"object-locator\":{\"schema-name\":\"%\",\"table-name\":\"%\"},"
                    + "\"rule-action\":\"include\"}]}");
        }

        @Override
        public TaskSettings settings() {
            return settings;
        }

        @Override
        public Set<TableName> completedTables() {
            return completedBefore;
        }

        @Override
        public boolean stopRequested() {
            return stop;
        }

        @Override
        public void tableQueued(TableName table) {
            queued.add(table);
        }

        @Override
        public void tableLoading(TableName table) {
        }

        @Override
        public void tableCompleted(TableName table, long rows) {
            completed.add(table);
            completedRows.add(rows);
        }

        @Override
        public void tableFailed(TableName table, String message) {
            failed.add(table);
        }

        @Override
        public void tableCancelled(TableName table) {
            cancelled.add(table);
        }
    }
}
