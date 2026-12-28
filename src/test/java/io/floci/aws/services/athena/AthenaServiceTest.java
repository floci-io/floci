package io.floci.aws.services.athena;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.QueryExecutionStatus;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.athena.model.UpdateWorkGroupRequest;
import io.floci.aws.services.athena.model.WorkGroupConfigurationUpdates;
import io.floci.aws.services.athena.model.WorkGroupTag;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.athena.AthenaResultSets.values;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A {@code StopQueryExecution} must stay terminal. The async worker used to overwrite whatever
 * {@code stopQueryExecution} wrote, so a stopped query later reported {@code SUCCEEDED} or
 * {@code FAILED}. These tests drive the worker with a stubbed duck client.
 */
class AthenaServiceTest {

    private static final String REGION = "us-east-1";

    private Vertx vertx;
    private FlociDuckClient duckClient;
    private GlueService glueService;
    private GlueViewDdlBuilder ddlBuilder;
    private AthenaIcebergStatements icebergStatements;
    private S3Service s3Service;
    private AthenaService service;
    private RegionResolver regionResolver;
    private IamEnforcementFilter iamEnforcementFilter;
    private AthenaPreparedStatements preparedStatements;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        duckClient = mock(FlociDuckClient.class);

        StorageFactory storageFactory = mock(StorageFactory.class);
        doAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"))
                .when(storageFactory).create(anyString(), anyString(), any());

        glueService = mock(GlueService.class);
        when(glueService.getTables(anyString())).thenReturn(List.of());
        s3Service = mock(S3Service.class);
        ddlBuilder = mock(GlueViewDdlBuilder.class);
        icebergStatements = mock(AthenaIcebergStatements.class);

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.AthenaServiceConfig athena = mock(EmulatorConfig.AthenaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.athena()).thenReturn(athena);
        when(athena.mock()).thenReturn(false);

        regionResolver = mock(RegionResolver.class);
        iamEnforcementFilter = mock(IamEnforcementFilter.class);
        preparedStatements = new AthenaPreparedStatements(storageFactory, regionResolver, Clock.systemUTC());
        service = new AthenaService(storageFactory, duckClient, glueService, s3Service,
                config, vertx, ddlBuilder, regionResolver, icebergStatements, iamEnforcementFilter,
                preparedStatements);
    }

    @AfterEach
    void tearDown() {
        vertx.close();
    }

    @Test
    void createTableAsNeedsTheCallersPermissionOnTheTablesLocationAndItsResult() {
        when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString()))
                .thenAnswer(call -> "arn:aws:s3:::" + call.getArgument(2));
        String sql = "CREATE TABLE t WITH (external_location = 's3://data/t') AS SELECT 1 AS a";
        for (String denied : List.of("s3:ListBucket arn:aws:s3:::data", "s3:PutObject arn:aws:s3:::results/")) {
            when(iamEnforcementFilter.serviceRequestRefusal(anyString(), anyString())).thenAnswer(call ->
                    (call.getArgument(0) + " " + call.getArgument(1)).startsWith(denied)
                            ? Optional.of("denied") : Optional.empty());

            String id = service.startQueryExecution(sql, "primary", null, new ResultConfiguration("s3://results/"));

            QueryExecutionStatus status = service.findQueryExecution(id).orElseThrow().getStatus();
            assertEquals(QueryExecutionState.FAILED, status.getState(), denied);
            assertEquals("Insufficient permissions to execute the query. denied ", status.getStateChangeReason());
        }
        verifyNoInteractions(duckClient, s3Service);
    }

    @Test
    void createTableAsIfNotExistsLeavesAnExistingTableWithoutReadingItsQuery() {
        when(glueService.getTable("default", "t")).thenReturn(new Table());

        String id = service.startQueryExecution("CREATE TABLE IF NOT EXISTS t AS SELECT * FROM missing", "primary",
                null, null);

        await().atMost(Duration.ofSeconds(5)).until(() -> service.findQueryExecution(id).orElseThrow().getStatus()
                .getState() == QueryExecutionState.SUCCEEDED);
        verify(glueService, never()).getTables(anyString());
        verifyNoInteractions(duckClient);
    }

    @Test
    void aQueryExecutionRecordsTheRegionItWasStartedIn() {
        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        assertTrue(service.findQueryExecution(id).isPresent());
        assertEquals("eu-west-1", service.findQueryExecutionRegion(id).orElseThrow());
        assertTrue(service.findQueryExecutionRegion("missing").isEmpty());
    }

    @Test
    void aQueryExecutionStartedWithNoRegionRecordsNone() {
        when(regionResolver.getRegion()).thenReturn(null);
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        assertTrue(service.findQueryExecution(id).isPresent());
        assertTrue(service.findQueryExecutionRegion(id).isEmpty());
    }

    @Test
    void aQueryExecutionIsAnsweredOnlyInTheRegionItWasStartedIn() {
        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        assertEquals(id, service.getQueryExecution("eu-west-1", id).getQueryExecutionId());
        String notFound = "QueryExecution " + id + " was not found";
        AwsException read = assertThrows(AwsException.class, () -> service.getQueryExecution("us-east-1", id));
        assertEquals("InvalidRequestException", read.getErrorCode());
        assertEquals(notFound, read.getMessage());
        assertEquals(notFound, assertThrows(AwsException.class,
                () -> service.getQueryResults("us-east-1", id)).getMessage());
        assertEquals(notFound, assertThrows(AwsException.class,
                () -> service.stopQueryExecution("us-east-1", id)).getMessage());
        assertTrue(service.listQueryExecutionsPage("eu-west-1", "primary", null, null).items().stream()
                .anyMatch(execution -> id.equals(execution.getQueryExecutionId())));
        assertTrue(service.listQueryExecutionsPage("us-east-1", "primary", null, null).items().stream()
                .noneMatch(execution -> id.equals(execution.getQueryExecutionId())));
    }

    @Test
    void aQueryExecutionAthenaHoldsNoneOfIsNotFound() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getQueryExecution(REGION, "not-a-real-id"));
        assertEquals("InvalidRequestException", missing.getErrorCode());
        assertEquals("QueryExecution not-a-real-id was not found", missing.getMessage());
    }

    @Test
    void aQueryExecutionStoredBeforeItsRegionWasRecordedIsAnsweredInEveryRegion() {
        when(regionResolver.getRegion()).thenReturn(null);
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        assertEquals(id, service.getQueryExecution("us-east-1", id).getQueryExecutionId());
        assertEquals(id, service.getQueryExecution("eu-west-1", id).getQueryExecutionId());
    }

    @Test
    void storedTagsReadTheWorkgroupOrTheDataCatalogTheArnNamesInItsAccountAndRegion() {
        CreateWorkGroupRequest request = new CreateWorkGroupRequest();
        request.setName("analytics");
        request.setTags(List.of(new WorkGroupTag("team", "data")));
        service.createWorkGroup(request, "us-east-1");
        service.createDataCatalog("us-east-1", "lake", "LAMBDA", null, null, List.of(new WorkGroupTag("team", "lake")));
        String arn = "arn:aws:athena:us-east-1:000000000000:";

        assertEquals(Map.of("team", "data"), service.storedTags(arn + "workgroup/analytics"));
        assertEquals(Map.of("team", "lake"), service.storedTags(arn + "datacatalog/lake"));
        assertEquals(Map.of(), service.storedTags(arn + "workgroup/primary"));
        assertEquals(Map.of(), service.storedTags(arn + "datacatalog/AwsDataCatalog"));
        assertEquals(Map.of(), service.storedTags(arn + "workgroup/analytics/session/s-1"));
        assertEquals(Map.of(), service.storedTags("arn:aws:athena:us-east-1:111111111111:workgroup/analytics"));
        assertEquals(Map.of(), service.storedTags("arn:aws:athena:us-west-2:000000000000:workgroup/analytics"));
        assertEquals(Map.of(), service.storedTags("arn:aws-cn:athena:us-east-1:000000000000:workgroup/analytics"));
    }

    @Test
    void stopDuringExecutionKeepsCancellationTerminal() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            finished.countDown();
            return null;
        }).when(duckClient).execute(anyString(), any(), any(), any(), any());

        String id = service.startQueryExecution("SELECT 1", "primary", null, null);
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");

        service.stopQueryExecution(REGION, id);
        assertEquals(QueryExecutionState.CANCELLED, service.getQueryExecution(REGION, id).getStatus().getState());

        release.countDown();
        assertTrue(finished.await(10, TimeUnit.SECONDS), "the worker never finished");
        assertEquals(QueryExecutionState.CANCELLED, service.getQueryExecution(REGION, id).getStatus().getState(),
                "the worker must not overwrite a cancellation");
    }

    @Test
    void stopDuringExecutionStaysTerminalWhenTheWorkerFails() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            finished.countDown();
            throw new IllegalStateException("duck failed");
        }).when(duckClient).execute(anyString(), any(), any(), any(), any());

        String id = service.startQueryExecution("SELECT 1", "primary", null, null);
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");

        service.stopQueryExecution(REGION, id);
        release.countDown();
        assertTrue(finished.await(10, TimeUnit.SECONDS), "the worker never finished");
        assertEquals(QueryExecutionState.CANCELLED, service.getQueryExecution(REGION, id).getStatus().getState(),
                "a worker failure must not overwrite a cancellation");
    }

    @Test
    void stopAfterCompletionLeavesTheExecutionSucceeded() throws Exception {
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        awaitState(id, QueryExecutionState.SUCCEEDED);
        service.stopQueryExecution(REGION, id);

        assertEquals(QueryExecutionState.SUCCEEDED, service.getQueryExecution(REGION, id).getStatus().getState(),
                "a late stop must not cancel a finished query");
    }

    @Test
    void stopAfterFailureLeavesTheExecutionFailed() throws Exception {
        doAnswer(invocation -> {
            throw new IllegalStateException("duck failed");
        }).when(duckClient).execute(anyString(), any(), any(), any(), any());

        String id = service.startQueryExecution("SELECT 1", "primary", null, null);

        awaitState(id, QueryExecutionState.FAILED);
        service.stopQueryExecution(REGION, id);

        assertEquals(QueryExecutionState.FAILED, service.getQueryExecution(REGION, id).getStatus().getState(),
                "a late stop must not cancel a failed query");
    }

    @Test
    void getQueryResultsRefusesAnUnsucceededQueryAsAthenaWordsIt() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        // Stubbed once: re-stubbing the mock while the first worker may still call it races Mockito.
        doAnswer(invocation -> {
            if (executions.getAndIncrement() > 0) {
                throw new IllegalStateException("duck failed");
            }
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(duckClient).execute(anyString(), any(), any(), any(), any());
        String id = service.startQueryExecution("SELECT 1", "primary", null, null);
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");

        assertEquals("Query has not yet finished. Current state: RUNNING", resultsRefusal(id));
        service.stopQueryExecution(REGION, id);
        release.countDown();
        assertEquals("Could not find results", resultsRefusal(id));

        String failed = service.startQueryExecution("SELECT 1", "primary", null, null);
        awaitState(failed, QueryExecutionState.FAILED);
        assertEquals("Query did not finish successfully. Final query state: FAILED", resultsRefusal(failed));
    }

    private String resultsRefusal(String id) {
        AwsException refused = assertThrows(AwsException.class, () -> service.getQueryResults(REGION, id));
        assertEquals("InvalidRequestException", refused.getErrorCode());
        return refused.getMessage();
    }

    @Test
    void getQueryResultsReportsTheSqlTypeOfEachColumn() throws Exception {
        String query = "SELECT CAST(1 AS BIGINT) AS n, CAST(1.5 AS DOUBLE) AS d, true AS b, "
                + "DATE '2026-01-01' AS dt, CAST(2.50 AS DECIMAL(10,2)) AS p, 'x' AS s";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "n", "column_type", "BIGINT"),
                Map.of("column_name", "d", "column_type", "DOUBLE"),
                Map.of("column_name", "b", "column_type", "BOOLEAN"),
                Map.of("column_name", "dt", "column_type", "DATE"),
                Map.of("column_name", "p", "column_type", "DECIMAL(10,2)"),
                Map.of("column_name", "s", "column_type", "VARCHAR")));

        assertEquals(List.of("bigint", "double", "boolean", "date", "decimal", "varchar"),
                columnInfo(query, "n,d,b,dt,p,s\n1,1.5,true,2026-01-01,2.50,x\n").stream()
                        .map(ResultSet.ColumnInfo::getType).toList());
    }

    @Test
    void getQueryResultsReportsThePrecisionAndScaleOfADecimalColumn() throws Exception {
        String query = "SELECT CAST(2.50 AS DECIMAL(10,2)) AS p";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "p", "column_type", "DECIMAL(10,2)")));

        ResultSet.ColumnInfo column = columnInfo(query, "p\n2.50\n").get(0);

        assertEquals("decimal", column.getType());
        assertEquals(10, column.getPrecision());
        assertEquals(2, column.getScale());
    }

    @Test
    void getQueryResultsReportsTimeAndTimestampVariantsByTheirAthenaNames() throws Exception {
        String query = "SELECT t, ts_s, ts_ms, ts_ns, ts_tz, t_tz FROM times";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "t", "column_type", "TIME"),
                Map.of("column_name", "ts_s", "column_type", "TIMESTAMP_S"),
                Map.of("column_name", "ts_ms", "column_type", "TIMESTAMP_MS"),
                Map.of("column_name", "ts_ns", "column_type", "TIMESTAMP_NS"),
                Map.of("column_name", "ts_tz", "column_type", "TIMESTAMP WITH TIME ZONE"),
                Map.of("column_name", "t_tz", "column_type", "TIME WITH TIME ZONE")));

        assertEquals(List.of("time", "timestamp", "timestamp", "timestamp", "timestamp with time zone",
                        "time with time zone"),
                columnInfo(query, "t,ts_s,ts_ms,ts_ns,ts_tz,t_tz\n,,,,,\n").stream()
                        .map(ResultSet.ColumnInfo::getType).toList());
    }

    /**
     * Athena (engine v3) renders a timestamp column as {@code 2026-03-14 09:30:00.000}; DuckDB writes
     * {@code 2026-03-14 09:30:00}. Every timestamp variant is padded to milliseconds, a longer
     * fraction is kept, and a timestamp with a time zone is padded the same way and names its zone,
     * {@code UTC}, where DuckDB writes {@code +00}. Other types are left alone.
     */
    @Test
    void getQueryResultsRendersTimestampsWithAtLeastMilliseconds() throws Exception {
        String query = "SELECT ts, ts_ms, ts_us, ts_tz, s FROM times";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "ts", "column_type", "TIMESTAMP"),
                Map.of("column_name", "ts_ms", "column_type", "TIMESTAMP_MS"),
                Map.of("column_name", "ts_us", "column_type", "TIMESTAMP"),
                Map.of("column_name", "ts_tz", "column_type", "TIMESTAMP WITH TIME ZONE"),
                Map.of("column_name", "s", "column_type", "VARCHAR")));

        ResultSet results = results(query, "ts,ts_ms,ts_us,ts_tz,s\n"
                + "2026-03-14 09:30:00,2026-11-12 20:22:54.3,2026-11-12 20:22:54.385678,"
                + "2026-03-14 09:30:00+00,2026-03-14 09:30:00\n"
                + ",infinity,,,\n");

        assertEquals(List.of(
                List.of("ts", "ts_ms", "ts_us", "ts_tz", "s"),
                List.of("2026-03-14 09:30:00.000", "2026-11-12 20:22:54.300", "2026-11-12 20:22:54.385678",
                        "2026-03-14 09:30:00.000 UTC", "2026-03-14 09:30:00"),
                Arrays.asList(null, "infinity", null, null, null)),
                values(results));
    }

    @Test
    void onlyTheDuckDbEngineVersionRunsAStatementAsWritten() {
        when(ddlBuilder.build(any(), any())).thenReturn("VIEWS");
        String sql = "SELECT 1 + 1, date_parse('2026-12-02', '%Y-%m-%d')";

        for (String engineVersion : Arrays.asList(null, "AUTO", "Athena engine version 3", "duckdb")) {
            String id = runIn(workGroup("trino-" + engineVersion, engineVersion), sql);
            assertEquals("Athena engine version 3",
                    service.getQueryExecution(REGION, id).getEngineVersion().getEffectiveEngineVersion());
        }
        verify(duckClient, never()).execute(eq(sql + "\n"), any(), any(), any(), any());
        verify(duckClient, times(4)).execute(contains("AS \"_col0\""),
                eq(TrinoSqlCompatibility.FUNCTION_MACROS + "VIEWS"), any(), any(), any());

        String id = runIn(workGroup("duck", "DuckDB"), sql);

        verify(duckClient).execute(eq(sql + "\n"), eq("SET TimeZone = 'UTC';\nVIEWS"), any(), any(), any());
        QueryExecution.EngineVersion engineVersion = service.getQueryExecution(REGION, id).getEngineVersion();
        assertEquals("DuckDB", engineVersion.getSelectedEngineVersion());
        assertEquals("DuckDB", engineVersion.getEffectiveEngineVersion());
    }

    @Test
    void aStatementThatReturnsRowsOnlyInDuckDbSqlIsAResultCopyInADuckDbWorkGroupAlone() {
        String duck = workGroup("duck", "DuckDB");
        for (String sql : List.of("FROM t", "-- all\nfrom t SELECT a", "(SELECT 1) UNION ALL (SELECT 2)",
                "TABLE t", "UNPIVOT t ON a, b", "PIVOT t ON a IN ('x') USING sum(b)")) {
            assertTrue(outputLocation(runIn(duck, sql)).endsWith(".csv"), sql);
            verify(duckClient).execute(eq(sql + "\n"), any(), endsWith(".csv"), any(), any());
            assertFalse(outputLocation(runIn("primary", sql)).endsWith(".csv"), sql);
        }

        runIn(duck, "SUMMARIZE t -- all");

        // DuckDB describes no SUMMARIZE of its own, only one in a query.
        verify(duckClient).query(eq("DESCRIBE SELECT * FROM (SUMMARIZE t -- all\n)"), any(), any());
    }

    @Test
    void aPreparedStatementOfADuckDbWorkGroupRunsAsWritten() {
        String duck = workGroup("duck", "DuckDB");
        runIn(duck, "PREPARE by_id FROM FROM t SELECT 1 + 1 WHERE id = ?");

        String id = runIn(duck, "EXECUTE by_id USING 10");

        verify(duckClient).execute(eq("FROM t SELECT 1 + 1 WHERE id = 10\n"), any(), endsWith(id + ".csv"), any(),
                any());
    }

    @Test
    void aDuckDbQuerysResultsKeepDuckDbsTypesAndValuesAfterItsWorkGroupChanges() {
        String query = "FROM times";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "n", "column_type", "INTEGER"),
                Map.of("column_name", "p", "column_type", "DECIMAL(10,2)"),
                Map.of("column_name", "a", "column_type", "INTEGER[]"),
                Map.of("column_name", "ts", "column_type", "TIMESTAMP"),
                Map.of("column_name", "ts_tz", "column_type", "TIMESTAMP WITH TIME ZONE")));
        String id = runIn(workGroup("duck", "DuckDB"), query);
        WorkGroupConfigurationUpdates updates = new WorkGroupConfigurationUpdates();
        updates.setEngineVersion(AthenaSidecarQueryRunner.engineVersion("AUTO"));
        UpdateWorkGroupRequest update = new UpdateWorkGroupRequest();
        update.setWorkGroup("duck");
        update.setConfigurationUpdates(updates);
        service.updateWorkGroup(update, REGION);

        ResultSet results = resultsOf(id, "n,p,a,ts,ts_tz\n"
                + "1,4.50,\"[1, 2]\",2026-12-02 10:00:00,2026-12-02 01:00:00+00\n");

        List<ResultSet.ColumnInfo> columns = results.getMetadata().getColumnInfo();
        assertEquals(List.of("INTEGER", "DECIMAL(10,2)", "INTEGER[]", "TIMESTAMP", "TIMESTAMP WITH TIME ZONE"),
                columns.stream().map(ResultSet.ColumnInfo::getType).toList());
        assertEquals(10, columns.get(1).getPrecision());
        assertEquals(2, columns.get(1).getScale());
        assertEquals(List.of("1", "4.50", "[1, 2]", "2026-12-02 10:00:00", "2026-12-02 01:00:00+00"),
                values(results).get(1));
    }

    /** Creates a work group in the region the queries are started in, and returns its name. */
    private String workGroup(String name, String engineVersion) {
        when(regionResolver.getRegion()).thenReturn(REGION);
        return service.createWorkGroup(AthenaSidecarQueryRunner.workGroupRequest(name.replace(' ', '-'),
                engineVersion), REGION).getName();
    }

    private String runIn(String workGroup, String query) {
        String id = service.startQueryExecution(query, workGroup, null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);
        return id;
    }

    /** floci-duck quotes a value holding a line break, and Athena returns it whole, in one row. */
    @Test
    void getQueryResultsKeepsAValueHoldingALineBreakInOneRow() throws Exception {
        assertEquals(List.of(List.of("t", "i"), List.of("a\nb", "1")),
                values(results("SELECT 'a' || chr(10) || 'b' AS t, 1 AS i", "t,i\n\"a\nb\",1\n")));
    }

    /**
     * DuckDB writes a NULL as an empty field and an empty string as {@code ""}. Athena returns a NULL as a datum
     * without a value, so a client can tell it from an empty string.
     */
    @Test
    void getQueryResultsReturnsANullAsADatumWithoutAValue() throws Exception {
        ResultSet results = results("SELECT CAST(NULL AS VARCHAR) AS n, '' AS e", "n,e\n,\"\"\n");

        assertEquals(Arrays.asList(null, ""), values(results).get(1));
        assertEquals("[{},{\"VarCharValue\":\"\"}]",
                JacksonConfig.jsonMapperBuilder().build().writeValueAsString(results.getRows().get(1).getData()));
    }

    @Test
    void aTimestampWithTimeZoneIsRenderedWithMillisecondsAndItsZone() {
        assertEquals("2026-12-02 08:22:50.000 UTC", AthenaService.athenaTimestampWithTimeZone("2026-12-02 08:22:50+00", null));
        assertEquals("2026-12-02 08:22:50.900 UTC", AthenaService.athenaTimestampWithTimeZone("2026-12-02 08:22:50.9+00", null));
        assertEquals("2026-12-02 08:22:50.946123 UTC",
                AthenaService.athenaTimestampWithTimeZone("2026-12-02 08:22:50.946123+00", null));
    }

    @Test
    void aTimestampWithTimeZoneThatIsNotAUtcTimeKeepsDuckDbsForm() {
        assertEquals("2026-12-02 17:22:50+09", AthenaService.athenaTimestampWithTimeZone("2026-12-02 17:22:50+09", null));
        assertEquals("2026-12-02 13:52:50+05:30", AthenaService.athenaTimestampWithTimeZone("2026-12-02 13:52:50+05:30", null));
        assertEquals("infinity", AthenaService.athenaTimestampWithTimeZone("infinity", null));
        assertEquals("", AthenaService.athenaTimestampWithTimeZone("", null));
        assertNull(AthenaService.athenaTimestampWithTimeZone(null, null));
    }

    @Test
    void aTimestampWithTimeZoneIsMovedToTheZoneItsColumnCarries() {
        assertEquals("2026-12-03 05:00:00.946 Asia/Tokyo",
                AthenaService.athenaTimestampWithTimeZone("2026-12-02 20:00:00.946+00", ZoneId.of("Asia/Tokyo")));
        assertEquals("2026-12-02 15:00:00.000 America/New_York",
                AthenaService.athenaTimestampWithTimeZone("2026-12-02 20:00:00+00", ZoneId.of("America/New_York")));
        assertEquals("2026-12-03 05:00:00.946123 +09:00",
                AthenaService.athenaTimestampWithTimeZone("2026-12-02 20:00:00.946123+00", ZoneId.of("+09:00")));
        assertEquals("2026-12-03 01:45:00.900 +05:45",
                AthenaService.athenaTimestampWithTimeZone("2026-12-02 20:00:00.9+00", ZoneId.of("+05:45")));
        assertEquals("2026-03-08 03:30:00.000 America/New_York",
                AthenaService.athenaTimestampWithTimeZone("2026-03-08 07:30:00+00", ZoneId.of("America/New_York")));
    }

    @Test
    void aValueThatIsNotATimeKeepsItsFormInAZoneToo() {
        assertEquals("infinity", AthenaService.athenaTimestampWithTimeZone("infinity", ZoneId.of("Asia/Tokyo")));
        assertNull(AthenaService.athenaTimestampWithTimeZone(null, ZoneId.of("Asia/Tokyo")));
    }

    /** floci-duck keeps a zone name as the query spells it, and reads it in any letter case. */
    @Test
    void theZoneAColumnIsShownInIsTheOneItsTypeCarries() {
        assertEquals(ZoneId.of("Asia/Tokyo"), AthenaService.displayZone("tstz_Asia_sTokyo"));
        assertEquals(ZoneId.of("Asia/Tokyo"), AthenaService.displayZone("tstz_asia_stokyo"));
        assertEquals("+09:00", AthenaService.displayZone("tstz__p09_c00").getId());
        assertNull(AthenaService.displayZone("tstz_Nowhere_sZone"));
        assertNull(AthenaService.displayZone("TIMESTAMP WITH TIME ZONE"));
    }

    /** floci-duck reports the zone a value is shown in as its column's type, and writes the instant in UTC. */
    @Test
    void getQueryResultsShowsAZoneTypedColumnInItsZone() throws Exception {
        String query = "SELECT tokyo, offset, plain FROM zoned";
        when(duckClient.query(eq("DESCRIBE " + query), any(), any())).thenReturn(List.of(
                Map.of("column_name", "tokyo", "column_type", "tstz_Asia_sTokyo"),
                Map.of("column_name", "offset", "column_type", "tstz__p09_c00"),
                Map.of("column_name", "plain", "column_type", "TIMESTAMP WITH TIME ZONE")));

        ResultSet results = results(query, "tokyo,offset,plain\n"
                + "2026-12-02 20:00:00.946+00,2026-12-02 20:00:00.946+00,2026-12-02 20:00:00.946+00\n"
                + ",,\n");

        assertEquals(List.of("timestamp with time zone", "timestamp with time zone", "timestamp with time zone"),
                results.getMetadata().getColumnInfo().stream().map(ResultSet.ColumnInfo::getType).toList());
        assertEquals(List.of(
                List.of("tokyo", "offset", "plain"),
                List.of("2026-12-03 05:00:00.946 Asia/Tokyo", "2026-12-03 05:00:00.946 +09:00",
                        "2026-12-02 20:00:00.946 UTC"),
                Arrays.asList(null, null, null)),
                values(results));
    }

    @Test
    void getQueryResultsReportsVarcharWhenTheTypesCannotBeDescribed() throws Exception {
        when(duckClient.query(anyString(), any(), any())).thenThrow(new IllegalStateException("not describable"));

        assertEquals(List.of("varchar", "varchar"), columnInfo("SELECT 1 AS a, 2 AS b", "a,b\n1,2\n").stream()
                .map(ResultSet.ColumnInfo::getType).toList());
    }

    @Test
    void aQueryHoldingASecondStatementIsRejectedBeforeAnExecutionExists() {
        String twoInserts = "INSERT INTO t VALUES (3); INSERT INTO t VALUES (4)";

        AwsException rejected = assertThrows(AwsException.class,
                () -> service.startQueryExecution(twoInserts, "primary", null, null));

        assertEquals("InvalidRequestException", rejected.getErrorCode());
        assertEquals("Only one sql statement is allowed. Got: " + twoInserts, rejected.getMessage());
        assertEquals(Map.of("AthenaErrorCode", "MALFORMED_QUERY"), rejected.getExtendedData());
        assertEquals(List.of(), service.listQueryExecutions());
        verifyNoInteractions(duckClient);
    }

    @Test
    void aQueryIsRecordedWithoutTheSemicolonsAroundItAndRunsWithItsLastLineEnded() throws Exception {
        String id = service.startQueryExecution("\n;SELECT 1 AS a -- done\n;\n", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        assertEquals("SELECT 1 AS a -- done", service.getQueryExecution(REGION, id).getQuery());
        verify(duckClient).execute(eq("SELECT 1 AS a -- done\n"), any(), any(), any(), eq(List.of()));
    }

    @Test
    void aQueryRunsWithItsExecutionParametersBoundAndIsRecordedWithItsPlaceholders() throws Exception {
        String id = service.startQueryExecution("SELECT ? AS region, ? AS n", "primary", null,
                new ResultConfiguration("s3://athena-results/"), List.of("'eu'", "10"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        assertEquals("SELECT ? AS region, ? AS n", service.getQueryExecution(REGION, id).getQuery());
        verify(duckClient).execute(eq("SELECT 'eu' AS region, 10 AS n\n"), any(), any(), any(), any());
    }

    @Test
    void aParameterCountThatDoesNotMatchFailsTheQueryWithAthenasMessage() throws Exception {
        String id = service.startQueryExecution("SELECT ? AS a, ? AS b", "primary", null, null, List.of("1"));
        awaitState(id, QueryExecutionState.FAILED);

        assertEquals("INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 2 but found 1",
                service.getQueryExecution(REGION, id).getStatus().getStateChangeReason());
        verifyNoInteractions(duckClient);
    }

    @Test
    void executeRunsThePreparedStatementWithItsUsingValuesAndIsRecordedAsWritten() throws Exception {
        prepareInPrimary("SELECT ? AS region, ? AS n;");

        String id = service.startQueryExecution("EXECUTE by_region USING 'eu', 10", "primary", null, null);
        awaitState(id, QueryExecutionState.SUCCEEDED);

        QueryExecution execution = service.getQueryExecution(REGION, id);
        assertEquals("EXECUTE by_region USING 'eu', 10", execution.getQuery());
        assertEquals("DML", execution.getStatementType());
        assertEquals("EXECUTE", execution.getSubstatementType());
        verify(duckClient).execute(eq("SELECT 'eu' AS region, 10 AS n\n"), any(), any(), any(), any());
    }

    @Test
    void executeWithoutUsingTakesTheExecutionParameters() throws Exception {
        prepareInPrimary("SELECT ? AS region, ? AS n");

        String id = service.startQueryExecution("EXECUTE by_region", "primary", null, null, List.of("'eu'", "10"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(duckClient).execute(eq("SELECT 'eu' AS region, 10 AS n\n"), any(), any(), any(), any());
    }

    @Test
    void executeWithTooFewValuesFailsTheQuery() throws Exception {
        prepareInPrimary("SELECT ? AS region, ? AS n");

        String id = service.startQueryExecution("EXECUTE by_region USING 'eu'", "primary", null, null);
        awaitState(id, QueryExecutionState.FAILED);

        assertEquals("INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 2 but found 1",
                service.getQueryExecution(REGION, id).getStatus().getStateChangeReason());
        verifyNoInteractions(duckClient);
    }

    @Test
    void executeOfAStatementHoldingTwoIsRefused() {
        prepareInPrimary("SELECT 1; SELECT 2");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.startQueryExecution("EXECUTE by_region", "primary", null, null));

        assertEquals(Map.of("AthenaErrorCode", "MALFORMED_QUERY"), refused.getExtendedData());
        assertTrue(service.listQueryExecutions().isEmpty());
        verifyNoInteractions(duckClient);
    }

    @Test
    void theRowsOfAnExecutedSelectAreReadWhateverItsStatementHoldsLater() throws Exception {
        prepareInPrimary("SELECT ? AS region");
        when(duckClient.query(eq("DESCRIBE SELECT 'eu' AS region"), any(), any())).thenReturn(List.of(
                Map.of("column_name", "region", "column_type", "VARCHAR")));

        ResultSet results = results("EXECUTE by_region USING 'eu'", "region\neu\n");
        assertEquals(List.of("varchar"), results.getMetadata().getColumnInfo().stream()
                .map(ResultSet.ColumnInfo::getType).toList());
        assertEquals("eu", results.getRows().getLast().getData().getFirst().getVarCharValue());

        String id = service.listQueryExecutions().getFirst().getQueryExecutionId();
        preparedStatements.update(REGION, "primary", "by_region", "INSERT INTO t VALUES (?)", null);
        assertEquals(2, service.getQueryResults(REGION, id).getRows().size());
    }

    @Test
    void anExecutedWriteHasNoRows() throws Exception {
        prepareInPrimary("INSERT INTO t VALUES (?)");

        assertEquals(List.of(), results("EXECUTE by_region USING 1", "").getRows());
    }

    private void prepareInPrimary(String query) {
        when(regionResolver.getRegion()).thenReturn(REGION);
        preparedStatements.create(REGION, "primary", "by_region", query, null);
    }

    /**
     * A value naming a column is bound as written (a TODO at {@code usingListEntry}), so the projection checks read
     * the bound statement: {@code tenant = ?} would pass as a static equality, while {@code tenant = (tenant || '')}
     * filters nothing and fails as written in place would. A string holding the column's name is a
     * literal, and passes.
     */
    @Test
    void anInjectedPartitionColumnIsCheckedAgainstTheBoundValue() throws Exception {
        when(glueService.getTables("analytics")).thenReturn(List.of(injectedTenantTable()));
        String query = "SELECT id FROM audit_events WHERE tenant = ?";

        String unfiltered = service.startQueryExecution(query, "primary", context("analytics"),
                new ResultConfiguration("s3://athena-results/"), List.of("tenant || ''"));
        awaitState(unfiltered, QueryExecutionState.FAILED);
        assertTrue(service.getQueryExecution(REGION, unfiltered).getStatus().getStateChangeReason()
                .startsWith("CONSTRAINT_VIOLATION: For the injected projected partition column tenant"));
        verifyNoInteractions(duckClient);

        String filtered = service.startQueryExecution(query, "primary", context("analytics"),
                new ResultConfiguration("s3://athena-results/"), List.of("'tenant'"));
        awaitState(filtered, QueryExecutionState.SUCCEEDED);
        verify(duckClient).execute(eq("SELECT id FROM audit_events WHERE tenant = 'tenant'\n"), any(), any(), any(), any());
    }

    /** Athena's DuckDB engine reads no table with partition projection, a filter on its injected key or not. */
    @Test
    void aDuckDbWorkGroupRefusesATableWithPartitionProjection() throws Exception {
        when(glueService.getTables("analytics")).thenReturn(List.of(injectedTenantTable()));

        String id = service.startQueryExecution("SELECT id FROM audit_events WHERE tenant = 'abc'",
                workGroup("duck", "DuckDB"), context("analytics"), new ResultConfiguration("s3://athena-results/"),
                List.of());
        awaitState(id, QueryExecutionState.FAILED);

        assertEquals("Glue table 'analytics.audit_events' uses Athena partition projection (projection.enabled), "
                + "which is not supported yet: Athena derives its partitions from the projection.* parameters and "
                + "ignores the ones registered in Glue, so a scan of the registered ones would read no rows or the "
                + "wrong ones. Set projection.enabled to false and register the partitions to read it",
                service.getQueryExecution(REGION, id).getStatus().getStateChangeReason());
        verifyNoInteractions(duckClient);
    }

    private static Table injectedTenantTable() {
        Table events = new Table();
        events.setDatabaseName("analytics");
        events.setName("audit_events");
        StorageDescriptor storage = new StorageDescriptor();
        storage.setLocation("s3://lake/audit_events/");
        storage.setColumns(List.of(column("id")));
        events.setStorageDescriptor(storage);
        events.setPartitionKeys(List.of(column("tenant")));
        events.setParameters(Map.of("projection.enabled", "true", "projection.tenant.type", "injected"));
        return events;
    }

    /** A value bound as an expression can name a table the query doesn't, and its view is set up all the same. */
    @Test
    void theEngineIsSetUpForTheTablesTheBoundStatementNames() throws Exception {
        String id = service.startQueryExecution("SELECT ? AS n", "primary", context("analytics"),
                new ResultConfiguration("s3://athena-results/"), List.of("(SELECT count(*) FROM events)"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        String bound = "SELECT ((SELECT count(*) FROM events)) AS n";
        verify(ddlBuilder).build("analytics", bound);
        verify(icebergStatements).s3TablesAttachment(eq(bound), any(), eq("analytics"));
        verify(duckClient).execute(eq(bound + "\n"), any(), any(), any(), any());
    }

    private static QueryExecutionContext context(String database) {
        QueryExecutionContext context = new QueryExecutionContext();
        context.setDatabase(database);
        return context;
    }

    private static Column column(String name) {
        Column column = new Column();
        column.setName(name);
        column.setType("string");
        return column;
    }

    private List<ResultSet.ColumnInfo> columnInfo(String query, String csv) throws Exception {
        return results(query, csv).getMetadata().getColumnInfo();
    }

    private ResultSet results(String query, String csv) throws Exception {
        return resultsOf(runIn("primary", query), csv);
    }

    private ResultSet resultsOf(String id, String csv) {
        String outputLocation = service.getQueryExecution(REGION, id).getResultConfiguration().getOutputLocation();
        String key = outputLocation.substring("s3://athena-results/".length());
        S3Object result = new S3Object("athena-results", key, csv.getBytes(StandardCharsets.UTF_8), "text/csv");
        when(s3Service.listObjects(eq("athena-results"), anyString(), any(), anyInt())).thenReturn(List.of(result));
        when(s3Service.getObject("athena-results", key)).thenReturn(result);

        return service.getQueryResults(REGION, id);
    }

    private void awaitState(String id, QueryExecutionState expectedTerminalState) {
        QueryExecutionState actual = await("Athena query " + id + " to finish")
                .pollInSameThread()
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .atMost(10, TimeUnit.SECONDS)
                .until(() -> readQueryState(id),
                        state -> state != QueryExecutionState.QUEUED && state != QueryExecutionState.RUNNING);
        assertEquals(expectedTerminalState, actual, "final state of query " + id);
    }

    private QueryExecutionState readQueryState(String id) {
        QueryExecution execution = service.getQueryExecution(REGION, id);
        // The worker holds this lock until it finishes writing the reason or completion time.
        synchronized (execution) {
            return execution.getStatus().getState();
        }
    }

    @Test
    void engineStatementTypesNameTheStatementsThatReturnNoRows() {
        assertEquals(List.of("INSERT"), AthenaService.engineStatementTypes("INSERT INTO t VALUES (1)"));
        assertEquals(List.of("UPDATE"), AthenaService.engineStatementTypes("-- note\n update t SET a = 1"));
        assertEquals(List.of("DELETE"), AthenaService.engineStatementTypes("/* x */ DELETE FROM t WHERE a = 1"));
        assertEquals(List.of("MERGE_INTO"),
                AthenaService.engineStatementTypes("MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE"));
        assertEquals(List.of("CREATE"), AthenaService.engineStatementTypes("CREATE TABLE t AS SELECT 1 AS a"));
        assertEquals(List.of("CREATE"), AthenaService.engineStatementTypes(
                "CREATE TABLE t WITH (format = 'PARQUET') AS SELECT 1 AS a"));
        assertEquals(List.of(), AthenaService.engineStatementTypes("(SELECT 1)"));
        assertEquals(List.of(), AthenaService.engineStatementTypes("DROP TABLE t"));
    }

    @Test
    void engineStatementTypesAdmitNoCreateButACreateTableAs() {
        assertEquals(List.of(), AthenaService.engineStatementTypes("CREATE SCHEMA s"));
        assertEquals(List.of(), AthenaService.engineStatementTypes("CREATE MACRO m(a) AS a + 1"));
        assertEquals(List.of(), AthenaService.engineStatementTypes("CREATE TABLE t (a INT)"));
        assertEquals(List.of(), AthenaService.engineStatementTypes("CREATE SECRET s (TYPE s3)"));
    }

    @Test
    void engineStatementTypesEndALeadingLineCommentAtACarriageReturn() {
        assertEquals(List.of("INSERT"), AthenaService.engineStatementTypes("-- c\rINSERT INTO t VALUES (1)"));
        assertEquals(List.of("CREATE"), AthenaService.engineStatementTypes("-- c\rCREATE TABLE t AS SELECT 1 AS a"));
    }

    @Test
    void everyStatementReportsWhereItsResultGoes() {
        ResultConfiguration results = new ResultConfiguration("s3://athena-results/");
        String select = service.startQueryExecution("SELECT 1", "primary", null, results);
        String insert = service.startQueryExecution("INSERT INTO t VALUES (1)", "primary", null, results);
        String ddl = service.startQueryExecution("CREATE DATABASE sales", "primary", null, results);

        assertEquals("s3://athena-results/" + select + ".csv", outputLocation(select));
        assertEquals("s3://athena-results/" + insert, outputLocation(insert));
        assertEquals("s3://athena-results/" + ddl + ".txt", outputLocation(ddl));
    }

    @Test
    void aStatementThatReturnsNoRowsIsNotRunAsAResultCopyAndHasNoResults() {
        String id = service.startQueryExecution("INSERT INTO t VALUES (1)", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(duckClient).execute(anyString(), any(), isNull(), any(), eq(List.of("INSERT")));
        assertEquals(List.of(), service.getQueryResults(REGION, id).getRows());
    }

    @Test
    void ddlLeavesAnEmptyTextFileAtItsOutputLocation() {
        String id = service.startQueryExecution("CREATE DATABASE sales", "primary", null,
                new ResultConfiguration("s3://athena-results/"));

        assertEquals(QueryExecutionState.SUCCEEDED, readQueryState(id));
        verify(s3Service).putObject(eq("athena-results"), eq(id + ".txt"), eq(new byte[0]), eq("text/plain"), any());
        assertEquals(List.of(), service.getQueryResults(REGION, id).getRows());
    }

    private String outputLocation(String id) {
        return service.getQueryExecution(REGION, id).getResultConfiguration().getOutputLocation();
    }
}
