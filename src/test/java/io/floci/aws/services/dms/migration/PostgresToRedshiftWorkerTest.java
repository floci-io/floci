package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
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
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

import static io.floci.aws.services.dms.migration.MappingRules.transformation;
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
            FakeMigrationRun run = new FakeMigrationRun(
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
        FakeMigrationRun failureRun = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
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

        FakeMigrationRun stopRun = new FakeMigrationRun(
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

        FakeMigrationRun stopDuringCopyRun = new FakeMigrationRun(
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
        FakeMigrationRun stopAtCommitRun = new FakeMigrationRun(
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

        FakeMigrationRun closeFailureRun = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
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
        FakeMigrationRun parallelRun = new FakeMigrationRun(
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
        FakeMigrationRun iamFailRun = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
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
        FakeMigrationRun duplicateRun = new FakeMigrationRun(
                TaskSettings.parse("{\"TargetMetadata\":{\"TargetSchema\":\"analytics\"}}"), Set.of());
        assertThrows(IllegalArgumentException.class,
                () -> duplicateWorker.fullLoad(duplicateRun));
    }

    @Test
    void appliesTransformationRulesToTargetTableColumnsAndCopy() throws Exception {
        TableMappings mappings = MappingRules.mappings(
                MappingRules.selection("1", "include", "%", "%"),
                transformation("10", "table", "rename", "\"schema-name\":\"public\",\"table-name\":\"orders\"",
                        ",\"value\":\"purchases\""),
                transformation("11", "column", "remove-column",
                        "\"schema-name\":\"public\",\"table-name\":\"orders\",\"column-name\":\"note\"", ""),
                transformation("12", "column", "rename",
                        "\"schema-name\":\"public\",\"table-name\":\"customers\",\"column-name\":\"name\"",
                        ",\"value\":\"full_name\""),
                transformation("13", "column", "add-column",
                        "\"schema-name\":\"public\",\"table-name\":\"customers\"",
                        ",\"value\":\"source_system\",\"data-type\":{\"type\":\"string\",\"length\":20}"));
        FakeMigrationRun run = new FakeMigrationRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":1}}"), Set.of(), mappings);
        List<List<String>> readColumns = Collections.synchronizedList(new ArrayList<>());
        List<String> stagedCsv = Collections.synchronizedList(new ArrayList<>());
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class))).thenAnswer(invocation -> {
            stagedCsv.add(gunzip(invocation.getArgument(2)));
            return new S3Object();
        });

        worker((table, out) -> {
            readColumns.add(table.columns().stream().map(SourceColumn::name).toList());
            String row = table.columns().stream()
                    .map(column -> "id".equals(column.name()) ? "1" : "x")
                    .collect(Collectors.joining(","));
            out.write((row + "\n").getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { }).fullLoad(run);

        assertEquals(List.of(ORDERS, CUSTOMERS), run.completed);
        assertEquals(List.of(List.of("id"), List.of("id", "name")), readColumns);
        assertEquals(List.of("1\n", "1,x\n"), stagedCsv.stream().sorted().toList());
        assertTrue(executedSql.contains("DROP TABLE IF EXISTS \"public\".\"purchases\""));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE \"public\".\"purchases\" (")
                && !sql.contains("note")));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE \"public\".\"customers\" (")
                && sql.contains("\"full_name\" ") && sql.contains("\"source_system\" VARCHAR(20)")));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("COPY \"public\".\"purchases\" (\"id\")")));
        assertTrue(executedSql.stream().anyMatch(
                sql -> sql.startsWith("COPY \"public\".\"customers\" (\"id\", \"full_name\")")));
    }

    @Test
    void aSchemaRenameRuleTakesPrecedenceOverTargetSchema() throws Exception {
        TableMappings mappings = MappingRules.mappings(
                MappingRules.selection("1", "include", "%", "%"),
                transformation("10", "schema", "rename", "\"schema-name\":\"public\"", ",\"value\":\"sales\""));
        FakeMigrationRun run = new FakeMigrationRun(
                TaskSettings.parse("{\"TargetMetadata\":{\"TargetSchema\":\"analytics\"}}"), Set.of(), mappings);

        worker((table, out) -> {
            out.write("1,x\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { }).fullLoad(run);

        assertEquals(Set.of(ORDERS, CUSTOMERS), Set.copyOf(run.completed));
        assertTrue(executedSql.contains("CREATE SCHEMA IF NOT EXISTS \"sales\""));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("COPY \"sales\".\"orders\" ")));
        assertTrue(executedSql.stream().noneMatch(sql -> sql.contains("analytics")));
    }

    @Test
    void definePrimaryKeyRuleSetsTheKeyOfTheCreatedTable() throws Exception {
        TableMappings mappings = MappingRules.mappings(
                MappingRules.selection("1", "include", "%", "%"),
                transformation("10", "column", "remove-column",
                        "\"schema-name\":\"public\",\"table-name\":\"customers\",\"column-name\":\"id\"", ""),
                transformation("11", "table", "define-primary-key",
                        "\"schema-name\":\"public\",\"table-name\":\"customers\"",
                        ",\"primary-key-def\":{\"name\":\"pk\",\"columns\":[\"name\"]}"));
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of(), mappings);

        worker((table, out) -> {
            out.write("x\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, sql -> { }).fullLoad(run);

        assertEquals(Set.of(ORDERS, CUSTOMERS), Set.copyOf(run.completed));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE \"public\".\"customers\" (")
                && !sql.contains("PRIMARY KEY") && !sql.contains("\"id\"")));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("COMMENT ON TABLE \"public\".\"customers\" IS ")
                && sql.contains("primary key pk (name)")));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE \"public\".\"orders\" (")
                && sql.endsWith(", PRIMARY KEY (\"id\"))")));
    }

    @Test
    void refusesATableWhoseTransformationsLeaveNoColumnToRead() throws Exception {
        String removeAll = transformation("10", "column", "remove-column",
                "\"schema-name\":\"public\",\"table-name\":\"orders\",\"column-name\":\"%\"", "");
        String addOne = transformation("11", "column", "add-column",
                "\"schema-name\":\"public\",\"table-name\":\"orders\"",
                ",\"value\":\"added\",\"data-type\":{\"type\":\"string\",\"length\":5}");
        for (TableMappings mappings : List.of(
                MappingRules.mappings(MappingRules.selection("1", "include", "%", "%"), removeAll),
                MappingRules.mappings(MappingRules.selection("1", "include", "%", "%"), removeAll, addOne))) {
            executedSql.clear();
            FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of(), mappings);

            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> worker((table, out) -> 0L, sql -> { }).fullLoad(run));

            assertTrue(refused.getMessage().contains("public.orders"));
            assertTrue(run.queued.isEmpty());
            assertTrue(executedSql.isEmpty());
        }
    }

    @Test
    void refusesTwoSourceTablesTransformedIntoOneTargetTable() throws Exception {
        TableMappings mappings = MappingRules.mappings(
                MappingRules.selection("1", "include", "%", "%"),
                transformation("10", "table", "rename", "\"schema-name\":\"public\",\"table-name\":\"orders\"",
                        ",\"value\":\"customers\""));
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of(), mappings);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> worker((table, out) -> 0L, sql -> { }).fullLoad(run));

        assertTrue(refused.getMessage().contains("public.customers"));
        assertTrue(run.queued.isEmpty());
        assertTrue(executedSql.isEmpty());
    }

    @Test
    void refusesAnAddedColumnWhoseExpressionItCannotEvaluate() throws Exception {
        TableMappings mappings = MappingRules.mappings(
                MappingRules.selection("1", "include", "%", "%"),
                transformation("10", "column", "add-column",
                        "\"schema-name\":\"public\",\"table-name\":\"orders\"",
                        ",\"value\":\"total\",\"expression\":\"$id * 2\",\"data-type\":{\"type\":\"int4\"}"));
        FakeMigrationRun run = new FakeMigrationRun(TaskSettings.defaults(), Set.of(), mappings);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> worker((table, out) -> 0L, sql -> { }).fullLoad(run));

        assertTrue(refused.getMessage().contains("total"));
        assertTrue(executedSql.isEmpty());
    }

    private static String gunzip(byte[] bytes) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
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
            DatabaseMetaData metaData = mock(DatabaseMetaData.class);
            ResultSet noTables = mock(ResultSet.class);
            when(conn.getMetaData()).thenReturn(metaData);
            when(metaData.getSearchStringEscape()).thenReturn("\\");
            when(metaData.getTables(any(), any(), any(), any())).thenReturn(noTables);
            when(noTables.next()).thenReturn(false);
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
}
