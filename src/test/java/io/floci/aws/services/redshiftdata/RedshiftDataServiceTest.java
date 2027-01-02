package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.redshift.spectrum.BackendSql;
import io.floci.aws.services.redshift.spectrum.SpectrumQueryPreparation;
import io.floci.aws.services.redshift.spectrum.SpectrumReadException;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import org.awaitility.Awaitility;
import org.h2.Driver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedshiftDataServiceTest {

    static {
        Driver.load();
    }

    private static final String REGION = "us-east-1";

    private final ObjectMapper om = JacksonConfig.jsonMapper();
    private String jdbcUrl;
    private RedshiftDataService service;
    private RedshiftDataStatementStore store;
    private SpectrumQueryPreparation preparation;
    private RedshiftDataExecutor executor;
    private RedshiftDataConnectionFactory factory;
    private RedshiftDataResourceResolver resolver;

    @BeforeEach
    void setUp() throws Exception {
        jdbcUrl = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";

        resolver = mock(RedshiftDataResourceResolver.class);
        RedshiftDataResourceResolver.DatabaseTarget target = new RedshiftDataResourceResolver.DatabaseTarget(
                "arn:aws:redshift:us-east-1:000000000000:cluster:wh", "127.0.0.1", 5439, "dev", "admin", "x",
                new SpectrumSession("000000000000", "000000000000:wh", "dev", List.of(), false));
        when(resolver.resolve(any(), any())).thenReturn(target);
        when(resolver.resolve(any(), any(), any())).thenReturn(target);

        factory = mock(RedshiftDataConnectionFactory.class);
        when(factory.open(any())).thenAnswer(inv -> JdbcConnections.open(jdbcUrl, "sa", ""));

        preparation = mock(SpectrumQueryPreparation.class);
        executor = new RedshiftDataExecutor(2, 100, 1);
        store = new RedshiftDataStatementStore(24, Clock.systemUTC());
        service = new RedshiftDataService(resolver, factory, store, om, preparation, executor, null);
    }

    @AfterEach
    void stopExecutor() {
        executor.close();
    }

    private ObjectNode req(String sql) {
        ObjectNode r = om.createObjectNode().put("WaitTimeSeconds", 5);
        r.put("Sql", sql);
        r.put("ClusterIdentifier", "wh");
        r.put("DbUser", "admin");
        r.put("Database", "dev");
        return r;
    }

    private ObjectNode idOf(String id) {
        return om.createObjectNode().put("Id", id);
    }

    @Test
    void redshiftTableDdlIsRewrittenThroughTheDataApi() {
        String id = service.executeStatement(req("CREATE TABLE events (id int) DISTSTYLE ALL"), REGION)
                .path("Id").asString();
        assertEquals("FINISHED", service.describeStatement(idOf(id)).path("Status").asString());
        String queryId = service.executeStatement(req("SELECT count(*) FROM events"), REGION).path("Id").asString();
        assertEquals("FINISHED", service.describeStatement(idOf(queryId)).path("Status").asString());
        assertEquals(0, service.getStatementResult(idOf(queryId)).path("Records").get(0).get(0)
                .path("longValue").asLong());
    }

    @Test
    void copyJobListAndShowReadTheCatalogThroughTheDataApi() throws SQLException {
        try (Connection connection = JdbcConnections.open(jdbcUrl, "sa", "");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE pg_catalog.sys_copy_job (job_id bigint, job_name varchar(128))");
            statement.execute("INSERT INTO pg_catalog.sys_copy_job VALUES (1, 'saved_job')");
        }
        for (String sql : List.of("COPY JOB LIST", "COPY JOB SHOW saved_job")) {
            String id = service.executeStatement(req(sql), REGION).path("Id").asString();
            assertEquals("FINISHED", service.describeStatement(idOf(id)).path("Status").asString());
            ObjectNode result = service.getStatementResult(idOf(id));
            assertEquals("saved_job", result.path("Records").get(0).get(1).path("stringValue").asString());
        }
    }

    @Test
    void aStatementRunWithATargetsRoleResolvesItsDatabaseUserFromThatRole() {
        String role = "arn:aws:iam::000000000000:role/TargetRole";
        ObjectNode batch = batchReq("SELECT 1");

        service.executeStatement(req("SELECT 1"), REGION, role);
        service.batchExecuteStatement(batch, REGION, role);
        service.executeStatement(req("SELECT 1"), REGION);

        verify(resolver, times(2)).resolve(any(), eq(REGION), eq(role));
        verify(resolver).resolve(any(), eq(REGION), isNull());
    }

    @Test
    void rolledBackBatchDoesNotExposeChildResults() {
        ObjectNode request = batchReq("SELECT 1", "SELECT * FROM nonexistent_batch_table");
        String id = service.batchExecuteStatement(request, REGION).path("Id").asString();
        assertEquals("FAILED", service.describeStatement(idOf(id)).path("Status").asString());
        assertThrows(AwsException.class, () -> service.getStatementResult(idOf(id + ":1")));
    }

    @Test
    void spectrumDdlOwnsCompletionBeforeAutoCommittedWrites() throws Exception {
        String sql = "CREATE EXTERNAL SCHEMA lake";
        when(preparation.handlesDdl(eq(sql), any())).thenReturn(true);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(preparation.prepare(eq(sql), any(), any())).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return true;
        });
        ObjectNode request = req(sql);
        request.remove("WaitTimeSeconds");
        String id = service.executeStatement(request, REGION).path("Id").asString();
        assertTrue(writing.await(5, TimeUnit.SECONDS));
        try {
            assertFalse(service.cancelStatement(idOf(id)).path("Status").asBoolean(),
                    "auto-committed external writes must not be reported as aborted");
        } finally {
            release.countDown();
        }
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals("FINISHED", service.describeStatement(idOf(id)).path("Status").asString()));
    }

    @Test
    void preparationFailureIsStoredAsFailedStatement() {
        doThrow(new SpectrumReadException("42501", "S3 access denied")).when(preparation)
                .prepare(eq("SELECT * FROM lake.events"), any(), any());
        ObjectNode executed = service.executeStatement(req("SELECT * FROM lake.events"), REGION);
        ObjectNode described = service.describeStatement(idOf(executed.path("Id").asString()));
        assertEquals("FAILED", described.path("Status").asString());
        assertEquals("S3 access denied", described.path("Error").asString());
    }

    @Test
    void externalFunctionCallsArePreparedInTheStatementsOwnTransaction() throws SQLException {
        try (Connection connection = JdbcConnections.open(jdbcUrl, "sa", "");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE udf_marker (id int)");
        }
        String succeeds = "SELECT 1";
        String fails = "SELECT * FROM udf_missing_table";
        for (String sql : List.of(succeeds, fails)) {
            when(preparation.referencesExternalFunction(eq(sql), any())).thenReturn(true);
            when(preparation.prepareExternalFunctions(eq(sql), any(), any(), any(), any())).thenAnswer(invocation -> {
                invocation.<BackendSql>getArgument(2).execute("INSERT INTO udf_marker VALUES (1)");
                return true;
            });
        }

        String finished = service.executeStatement(req(succeeds), REGION).path("Id").asString();
        String failed = service.executeStatement(req(fails), REGION).path("Id").asString();

        assertEquals("FINISHED", service.describeStatement(idOf(finished)).path("Status").asString());
        assertEquals("FAILED", service.describeStatement(idOf(failed)).path("Status").asString());
        verify(preparation).prepareExternalFunctions(eq(succeeds), argThat(SpectrumSession::inTransaction), any(),
                eq(List.of()), isNull());
        try (Connection connection = JdbcConnections.open(jdbcUrl, "sa", "");
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT count(*) FROM udf_marker")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1), "the failed statement must roll back what its collect passes wrote");
        }
    }

    @Test
    void batchPreparationUsesTransactionContext() {
        service.batchExecuteStatement(batchReq("SELECT 1"), REGION);
        verify(preparation).prepare(eq("SELECT 1"), argThat(SpectrumSession::inTransaction), any());
    }

    @Test
    void executeReturnsTheStatusTheWaitEndedWith() {
        assertEquals("FINISHED", service.executeStatement(req("select 1"), REGION).path("Status").asString());
        assertEquals("FAILED", service.executeStatement(req("select * from missing_table"), REGION)
                .path("Status").asString());
    }

    @Test
    void batchExecuteReturnsTheStatusTheWaitEndedWith() {
        assertEquals("FINISHED", service.batchExecuteStatement(batchReq("select 1", "select 2"), REGION)
                .path("Status").asString());
        assertEquals("FAILED", service.batchExecuteStatement(batchReq("select 1", "select * from missing_table"), REGION)
                .path("Status").asString());
    }

    @Test
    void aWorkgroupStatementNamesItsWorkgroupAndOmitsTheClusterIdentifier() {
        ObjectNode request = om.createObjectNode().put("WaitTimeSeconds", 5);
        request.put("Sql", "select 1");
        request.put("WorkgroupName", "wg-1");
        request.put("Database", "dev");

        ObjectNode executed = service.executeStatement(request, REGION);

        assertEquals("wg-1", executed.get("WorkgroupName").asString());
        assertFalse(executed.has("ClusterIdentifier"),
                "AWS does not return ClusterIdentifier when connecting to a serverless workgroup");
        ObjectNode described = service.describeStatement(idOf(executed.get("Id").asString()));
        assertEquals("wg-1", described.get("WorkgroupName").asString());
        assertFalse(described.has("ClusterIdentifier"));
    }

    @Test
    void aClusterStatementKeepsItsNullWorkgroupName() {
        ObjectNode executed = service.executeStatement(req("select 1"), REGION);

        assertEquals("wh", executed.get("ClusterIdentifier").asString());
        assertTrue(executed.get("WorkgroupName").isNull());
        ObjectNode described = service.describeStatement(idOf(executed.get("Id").asString()));
        assertEquals("wh", described.get("ClusterIdentifier").asString());
        assertTrue(described.get("WorkgroupName").isNull());
    }

    @Test
    void listStatementsKeepsOnlyTheRequestedClusterWorkgroupAndDatabase() {
        String workgroupArn = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/0f7a3c52-1111-4222-8333-444455556666";
        SpectrumSession spectrum = new SpectrumSession("000000000000", "000000000000:wh", "dev", List.of(), false);
        when(resolver.resolve(any(), any(), any())).thenAnswer(inv -> {
            JsonNode request = inv.getArgument(0);
            boolean serverless = request.has("WorkgroupName");
            String arn = serverless ? workgroupArn
                    : "arn:aws:redshift:us-east-1:000000000000:cluster:" + request.get("ClusterIdentifier").asString();
            return new RedshiftDataResourceResolver.DatabaseTarget(arn, "127.0.0.1", 5439,
                    request.get("Database").asString(), "admin", "x", spectrum, null, null, serverless ? "wg-1" : null);
        });
        String onWh = service.executeStatement(req("select 1"), REGION).path("Id").asString();
        String onOther = service.executeStatement(req("select 1").put("ClusterIdentifier", "other"), REGION).path("Id").asString();
        String onSales = service.executeStatement(req("select 1").put("Database", "sales"), REGION).path("Id").asString();
        String byName = service.executeStatement(workgroupReq("wg-1"), REGION).path("Id").asString();
        String byArn = service.executeStatement(workgroupReq(workgroupArn), REGION).path("Id").asString();

        assertEquals(Set.of(onWh, onSales), listed(om.createObjectNode().put("ClusterIdentifier", "wh")));
        assertEquals(Set.of(onOther), listed(om.createObjectNode().put("ClusterIdentifier", "other")));
        assertEquals(Set.of(), listed(om.createObjectNode().put("ClusterIdentifier", "non-existent-cluster")));
        assertEquals(Set.of(onSales), listed(om.createObjectNode().put("Database", "sales")));
        assertEquals(Set.of(onWh), listed(om.createObjectNode().put("ClusterIdentifier", "wh").put("Database", "dev")));
        assertEquals(Set.of(byName, byArn), listed(om.createObjectNode().put("WorkgroupName", "wg-1")));
        assertEquals(Set.of(byName, byArn), listed(om.createObjectNode().put("WorkgroupName", workgroupArn)));
        assertEquals(Set.of(), listed(om.createObjectNode().put("WorkgroupName", "wg-2")));
        assertEquals(Set.of(onWh, onOther, onSales, byName, byArn), listed(om.createObjectNode()));
    }

    @Test
    void listStatementsRefusesAClusterTogetherWithAWorkgroup() {
        AwsException e = assertThrows(AwsException.class, () -> service.listStatements(
                om.createObjectNode().put("ClusterIdentifier", "wh").put("WorkgroupName", "wg-1")));
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("ClusterIdentifier and WorkgroupName cannot both be specified.", e.getMessage());
    }

    @Test
    void listStatementsDoesNotTakeAClusterArnAsAWorkgroup() {
        service.executeStatement(req("select 1"), REGION);

        assertEquals(Set.of(), listed(om.createObjectNode()
                .put("WorkgroupName", "arn:aws:redshift:us-east-1:000000000000:cluster:wh")));
    }

    private ObjectNode workgroupReq(String workgroup) {
        return om.createObjectNode().put("WaitTimeSeconds", 5).put("Sql", "select 1")
                .put("WorkgroupName", workgroup).put("Database", "dev");
    }

    private Set<String> listed(ObjectNode request) {
        Set<String> ids = new HashSet<>();
        service.listStatements(request).path("Statements").forEach(s -> ids.add(s.path("Id").asString()));
        return ids;
    }

    @Test
    void aWorkgroupBatchPassesItsWorkgroupToEverySubStatement() {
        ObjectNode request = RedshiftDataRequests.batch(om.createObjectNode().put("WaitTimeSeconds", 5),
                "select 1", "select 2");
        request.put("WorkgroupName", "wg-1");
        request.put("Database", "dev");

        ObjectNode executed = service.batchExecuteStatement(request, REGION);

        ObjectNode described = service.describeStatement(idOf(executed.get("Id").asString()));
        assertEquals("wg-1", described.get("WorkgroupName").asString());
        for (JsonNode sub : described.get("SubStatements")) {
            assertFalse(sub.has("ClusterIdentifier"));
        }
    }

    /**
     * Messages checked against a real Redshift cluster on 2026-09-13.
     */
    @Test
    void rejectsResultTypesRedshiftLacksWithTheRedshiftMessage() throws Exception {
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnTypeName(1)).thenReturn("int4");

        when(meta.getColumnTypeName(2)).thenReturn("line");
        SQLException lineError = assertThrows(SQLException.class,
                () -> RedshiftDataService.rejectResultTypesRedshiftLacks(meta));
        assertEquals("ERROR: type \"line\" not yet implemented", lineError.getMessage());

        when(meta.getColumnTypeName(2)).thenReturn("json");
        SQLException jsonError = assertThrows(SQLException.class,
                () -> RedshiftDataService.rejectResultTypesRedshiftLacks(meta));
        assertEquals("ERROR: type \"json\" does not exist", jsonError.getMessage());

        when(meta.getColumnTypeName(2)).thenReturn("point");
        RedshiftDataService.rejectResultTypesRedshiftLacks(meta);
    }

    /** A SUPER column reaches the driver as its jsonb base type, so jsonb is a result type and not an error. */
    @Test
    void acceptsAJsonbResultColumnBecauseItIsSuper() throws Exception {
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnTypeName(1)).thenReturn("jsonb");

        RedshiftDataService.rejectResultTypesRedshiftLacks(meta);
    }

    @Test
    void executeStoresFinishedResultAndDescribeReportsIt() {
        String createId = service.executeStatement(req("create table t (id int, name varchar(20))"), REGION)
                .get("Id").asString();
        ObjectNode createDescribe = service.describeStatement(idOf(createId));
        assertEquals("FINISHED", createDescribe.get("Status").asString());
        assertFalse(createDescribe.get("HasResultSet").asBoolean());

        service.executeStatement(req("insert into t values (1, 'a'), (2, 'b')"), REGION);

        String selectId = service.executeStatement(req("select id, name from t order by id"), REGION)
                .get("Id").asString();
        ObjectNode selectDescribe = service.describeStatement(idOf(selectId));
        assertEquals("FINISHED", selectDescribe.get("Status").asString());
        assertTrue(selectDescribe.get("HasResultSet").asBoolean());
        assertEquals(2, selectDescribe.get("ResultRows").asInt());

        ObjectNode result = service.getStatementResult(idOf(selectId));
        assertEquals(2, result.get("Records").size());
        assertEquals(1L, result.get("Records").get(0).get(0).get("longValue").asLong());
        assertEquals("a", result.get("Records").get(0).get(1).get("stringValue").asString());
        assertTrue(result.get("ColumnMetadata").get(0).get("name").asString().equalsIgnoreCase("id"));
    }

    @Test
    void executionErrorIsStoredAsFailedButExecuteStillReturnsAnId() {
        ObjectNode response = service.executeStatement(req("select * from does_not_exist"), REGION);
        String id = response.get("Id").asString();
        ObjectNode describe = service.describeStatement(idOf(id));
        assertEquals("FAILED", describe.get("Status").asString());
        assertFalse(describe.get("Error").asString().isBlank());
    }

    @Test
    void getStatementResultOnUpdateStatementIsRejected() {
        service.executeStatement(req("create table u (id int)"), REGION);
        String id = service.executeStatement(req("insert into u values (1)"), REGION).get("Id").asString();
        AwsException e = assertThrows(AwsException.class, () -> service.getStatementResult(idOf(id)));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void unknownIdIsResourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.describeStatement(idOf("nope")));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void parameterisedSelectBindsValues() {
        service.executeStatement(req("create table p (id int)"), REGION);
        service.executeStatement(req("insert into p values (1), (2), (3)"), REGION);
        ObjectNode r = req("select id from p where id = :id");
        r.putArray("Parameters").addObject().put("name", "id").put("value", "2");
        String id = service.executeStatement(r, REGION).get("Id").asString();
        ObjectNode result = service.getStatementResult(idOf(id));
        assertEquals(1, result.get("Records").size());
        assertEquals(2L, result.get("Records").get(0).get(0).get("longValue").asLong());
    }

    @Test
    void rejectsMultiStatementSql() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.executeStatement(req("select 1; select 2"), REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    private ObjectNode batchReq(String... sqls) {
        return RedshiftDataRequests.batch(req("unused"), sqls);
    }

    @Test
    void batchBindsSharedParametersAndReportsOriginalValues() {
        service.executeStatement(req("CREATE TABLE batch_parameters(id integer, payload varchar(100))"), REGION);
        ObjectNode request = batchReq("INSERT INTO batch_parameters VALUES (:id, :value)",
                "UPDATE batch_parameters SET payload = :updated WHERE id = :id",
                "SELECT payload FROM batch_parameters WHERE id = :id OR id = :id");
        ArrayNode parameters = request.putArray("Parameters");
        parameters.addObject().put("name", "id").put("value", "42");
        parameters.addObject().put("name", "value").put("value", "first");
        parameters.addObject().put("name", "updated").put("value", "Robert'); DROP TABLE batch_parameters; --");

        String id = service.batchExecuteStatement(request, REGION).path("Id").asString();

        ObjectNode description = service.describeStatement(idOf(id));
        assertEquals("FINISHED", description.path("Status").asString(), description.toString());
        assertEquals(parameters, description.path("QueryParameters"));
        assertEquals(request.path("Sqls").get(0).asString(), description.path("SubStatements").get(0).path("QueryString").asString());
        assertEquals("Robert'); DROP TABLE batch_parameters; --",
                service.getStatementResult(idOf(id)).path("Records").get(0).get(0).path("stringValue").asString());
        assertEquals(parameters, service.listStatements(om.createObjectNode()).path("Statements").get(0).path("QueryParameters"));
    }

    @Test
    void batchParametersBindAcrossCommandsAndSavepointsInOneEntry() {
        service.executeStatement(req("CREATE TABLE batch_savepoint (id INT)"), REGION);
        ObjectNode request = batchReq("INSERT INTO batch_savepoint VALUES (:id); SAVEPOINT s; "
                        + "INSERT INTO batch_savepoint VALUES (:discarded); ROLLBACK TO SAVEPOINT s; COMMIT",
                "SELECT id FROM batch_savepoint WHERE id = :id");
        request.putArray("Parameters").addObject().put("name", "id").put("value", "42");
        request.withArray("Parameters").addObject().put("name", "discarded").put("value", "99");

        String id = service.batchExecuteStatement(request, REGION).path("Id").asString();

        ObjectNode description = service.describeStatement(idOf(id));
        assertEquals("FINISHED", description.path("Status").asString(), description.toString());
        assertEquals(42, service.getStatementResult(idOf(id)).path("Records").get(0).get(0).path("longValue").asInt());
        String count = service.executeStatement(req("SELECT COUNT(*) FROM batch_savepoint"), REGION).path("Id").asString();
        assertEquals(1, service.getStatementResult(idOf(count)).path("Records").get(0).get(0).path("longValue").asInt());
    }

    @Test
    void batchParametersRollBackEarlierWritesWhenALaterStatementFails() {
        service.executeStatement(req("CREATE TABLE batch_rollback(id integer)"), REGION);
        ObjectNode request = batchReq("INSERT INTO batch_rollback VALUES (:id)", "INSERT INTO nonexistent VALUES (:id)");
        request.putArray("Parameters").addObject().put("name", "id").put("value", "42");
        String id = service.batchExecuteStatement(request, REGION).path("Id").asString();
        assertEquals("FAILED", service.describeStatement(idOf(id)).path("Status").asString());
        String count = service.executeStatement(req("SELECT COUNT(*) FROM batch_rollback"), REGION).path("Id").asString();
        assertEquals(0, service.getStatementResult(idOf(count)).path("Records").get(0).get(0).path("longValue").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "{}", "[{}]", "[{\"name\":\"id\"}]", "[{\"name\":\"id\",\"value\":null}]",
            "[{\"name\":\"id\",\"value\":42}]", "[{\"name\":42,\"value\":\"42\"}]",
            "[{\"name\":\"id\",\"value\":\"\"}]", "[{\"name\":\"bad-name\",\"value\":\"42\"}]",
            "[{\"name\":\"id\",\"value\":\"1\"},{\"name\":\"id\",\"value\":\"2\"}]"
    })
    void invalidParameterObjectsAreRejectedBeforeExecution(String json) throws Exception {
        ObjectNode batch = batchReq("SELECT 1", "SELECT :id");
        batch.set("Parameters", om.readTree(json));
        ObjectNode single = req("SELECT :id");
        single.set("Parameters", om.readTree(json));
        AwsException error = assertThrows(AwsException.class, () -> service.batchExecuteStatement(batch, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        error = assertThrows(AwsException.class, () -> service.executeStatement(single, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(factory);
    }

    @Test
    void missingBatchParameterIsRejectedBeforeAnyStatementRuns() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.batchExecuteStatement(batchReq("SELECT 1", "SELECT :missing"), REGION));
        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(factory);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT :id, :missing", "SELECT 1"})
    void executeStatementRefusesMismatchedParametersWithoutStoringAStatement(String sql) {
        ObjectNode request = req(sql);
        request.putArray("Parameters").addObject().put("name", "id").put("value", "42");
        AwsException error = assertThrows(AwsException.class, () -> service.executeStatement(request, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(factory);
        assertTrue(service.listStatements(om.createObjectNode()).path("Statements").isEmpty());
    }

    @Test
    void executeStatementRefusesANamedPlaceholderWithoutParameters() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.executeStatement(req("SELECT :missing AS x"), REGION));
        assertEquals("Parameters list doesn't contain all parameters. Missing parameters: [missing]",
                error.getMessage());
    }

    @Test
    void parameterMentionedOnlyInLiteralsAndCommentsIsUnused() {
        ObjectNode request = batchReq("SELECT ':unused' /* :unused */ -- :unused\n", "SELECT $tag$:unused$tag$");
        request.putArray("Parameters").addObject().put("name", "unused").put("value", "42");
        AwsException error = assertThrows(AwsException.class, () -> service.batchExecuteStatement(request, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(factory);
    }

    @Test
    void batchAcceptsNumericParameterNamesAndDoesNotReexecuteClientTokenRetries() {
        service.executeStatement(req("CREATE TABLE numeric_batch(id integer)"), REGION);
        ObjectNode request = batchReq("INSERT INTO numeric_batch VALUES (:1)", "SELECT id FROM numeric_batch WHERE id = :1");
        request.put("ClientToken", "numeric-batch");
        request.putArray("Parameters").addObject().put("name", "1").put("value", "42");
        String id = service.batchExecuteStatement(request, REGION).path("Id").asString();
        assertEquals("FINISHED", service.describeStatement(idOf(id)).path("Status").asString());
        assertEquals(id, service.batchExecuteStatement(request, REGION).path("Id").asString());
        String count = service.executeStatement(req("SELECT COUNT(*) FROM numeric_batch"), REGION).path("Id").asString();
        assertEquals(1, service.getStatementResult(idOf(count)).path("Records").get(0).get(0).path("longValue").asInt());
    }

    @Test
    void batchExecutesInOneTransactionAndDescribeShowsSubStatements() {
        String id = service.batchExecuteStatement(batchReq(
                "create table b (id int)",
                "insert into b values (1), (2)",
                "select count(*) as c from b"), REGION).get("Id").asString();

        ObjectNode describe = service.describeStatement(idOf(id));
        assertEquals("FINISHED", describe.get("Status").asString());
        assertEquals(3, describe.get("SubStatements").size());

        ObjectNode result = service.getStatementResult(idOf(id));
        assertEquals(1, result.get("Records").size());
        assertEquals(2L, result.get("Records").get(0).get(0).get("longValue").asLong());
    }

    @Test
    void batchRollsBackWhenASubStatementFails() {
        String id = service.batchExecuteStatement(batchReq(
                "create table r1 (id int)",
                "insert into r1 values (1)",
                "insert into r1 (nope) values (2)"), REGION).get("Id").asString();

        ObjectNode describe = service.describeStatement(idOf(id));
        assertEquals("FAILED", describe.get("Status").asString());
        assertFalse(describe.get("Error").asString().isBlank());
    }

    @Test
    void anAutoCommitBatchKeepsTheRowsAroundAFailedStatement() {
        service.executeStatement(req("create table ac (n int)"), REGION);
        ObjectNode request = batchReq("insert into ac values (11)", "insert into ac_absent values (12)",
                "insert into ac values (13)", "select n from ac order by n").put("ExecutionMode", "AUTO_COMMIT");

        String id = service.batchExecuteStatement(request, REGION).get("Id").asString();

        ObjectNode describe = service.describeStatement(idOf(id));
        assertEquals("AUTO_COMMIT", describe.get("ExecutionMode").asString());
        assertEquals("FAILED", describe.get("Status").asString());
        assertEquals("Failed SubQueries: [2]", describe.get("Error").asString());
        assertEquals(List.of("FINISHED", "FAILED", "FINISHED", "FINISHED"),
                describe.get("SubStatements").valueStream().map(sub -> sub.get("Status").asString()).toList());
        assertFalse(describe.get("SubStatements").get(1).get("Error").asString().isBlank());
        assertEquals(List.of(11L, 13L), longs(idOf(id + ":4")), "a committed entry's result stays readable");
        String read = service.executeStatement(req("select n from ac order by n"), REGION).get("Id").asString();
        assertEquals(List.of(11L, 13L), longs(idOf(read)));
    }

    @Test
    void aTransactionBatchNamedAsSuchRollsBackLikeTheDefault() {
        service.executeStatement(req("create table txn (n int)"), REGION);
        ObjectNode request = batchReq("insert into txn values (1)", "insert into txn_absent values (2)",
                "insert into txn values (3)").put("ExecutionMode", "TRANSACTION");

        ObjectNode describe = service.describeStatement(
                idOf(service.batchExecuteStatement(request, REGION).get("Id").asString()));

        assertEquals("TRANSACTION", describe.get("ExecutionMode").asString());
        assertEquals("FAILED", describe.get("Status").asString());
        String read = service.executeStatement(req("select n from txn"), REGION).get("Id").asString();
        assertEquals(List.of(), longs(idOf(read)));
    }

    @Test
    void aFinishedAutoCommitBatchCarriesNoError() {
        ObjectNode describe = service.describeStatement(idOf(service.batchExecuteStatement(
                batchReq("select 1", "select 2").put("ExecutionMode", "AUTO_COMMIT"), REGION).get("Id").asString()));

        assertEquals("FINISHED", describe.get("Status").asString());
        assertFalse(describe.has("Error"));
    }

    @Test
    void aBatchThatNamesNoExecutionModeDescribesNone() {
        String id = service.batchExecuteStatement(batchReq("select 1"), REGION).get("Id").asString();
        assertFalse(service.describeStatement(idOf(id)).has("ExecutionMode"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PIPELINE", "auto_commit"})
    void anExecutionModeOutsideTheEnumIsRefused(String mode) {
        AwsException refused = assertThrows(AwsException.class, () -> service.batchExecuteStatement(
                batchReq("select 1").put("ExecutionMode", mode), REGION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value '" + mode + "' at 'executionMode' failed to satisfy "
                + "constraint: Member must satisfy enum value set: [AUTO_COMMIT, TRANSACTION]", refused.getMessage());
    }

    @Test
    void anAutoCommitBatchRunsExternalDdlOutsideATransaction() {
        String ddl = "CREATE EXTERNAL SCHEMA lake";
        when(preparation.handlesDdl(eq(ddl), any())).thenReturn(true);
        when(preparation.prepare(eq(ddl), any(), any())).thenReturn(true);

        String id = service.batchExecuteStatement(batchReq("select 1", ddl).put("ExecutionMode", "AUTO_COMMIT"),
                REGION).get("Id").asString();

        assertEquals("FINISHED", service.describeStatement(idOf(id)).get("Status").asString());
        verify(preparation).prepare(eq("select 1"), argThat(SpectrumSession::inTransaction), any());
        verify(preparation).prepare(eq(ddl), argThat(session -> !session.inTransaction()), any());
    }

    @Test
    void anAutoCommitBatchGoesOnAfterTheCatalogFailsAnEntry() {
        String ddl = "CREATE EXTERNAL SCHEMA lake";
        when(preparation.handlesDdl(eq(ddl), any())).thenThrow(new IllegalStateException("catalog offline"));

        ObjectNode describe = service.describeStatement(idOf(service.batchExecuteStatement(
                batchReq(ddl, "select 1").put("ExecutionMode", "AUTO_COMMIT"), REGION).get("Id").asString()));

        assertEquals("Failed SubQueries: [1]", describe.get("Error").asString());
        assertEquals("External query preparation failed: catalog offline",
                describe.get("SubStatements").get(0).get("Error").asString());
        assertEquals("FINISHED", describe.get("SubStatements").get(1).get("Status").asString());
    }

    private List<Long> longs(ObjectNode statement) {
        return service.getStatementResult(statement).get("Records").valueStream()
                .map(row -> row.get(0).get("longValue").asLong()).toList();
    }

    @Test
    void listStatementsIsNewestFirstAndFiltersByName() {
        ObjectNode a = req("select 1");
        a.put("StatementName", "alpha");
        service.executeStatement(a, REGION);
        ObjectNode b = req("select 2");
        b.put("StatementName", "beta");
        service.executeStatement(b, REGION);

        ObjectNode all = service.listStatements(om.createObjectNode());
        assertTrue(all.get("Statements").size() >= 2);

        ObjectNode filtered = service.listStatements(om.createObjectNode().put("StatementName", "alpha"));
        assertEquals(1, filtered.get("Statements").size());
        assertEquals("alpha", filtered.get("Statements").get(0).get("StatementName").asString());
    }

    @Test
    void cancelOnFinishedStatementIsRejectedWithoutChangingIt() {
        service.executeStatement(req("create table cf (id int)"), REGION);
        String id = service.executeStatement(req("select id from cf"), REGION).get("Id").asString();
        AwsException rejected = assertThrows(AwsException.class, () -> service.cancelStatement(idOf(id)));
        assertEquals("ValidationException", rejected.getErrorCode());
        assertEquals("Could not cancel a query that is already in FINISHED state with ID: " + id, rejected.getMessage());
        assertEquals("FINISHED", service.describeStatement(idOf(id)).get("Status").asString());
    }

    @Test
    void cancelUnknownIdIsResourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.cancelStatement(idOf("missing")));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    private ObjectNode targetReq() {
        ObjectNode r = om.createObjectNode().put("WaitTimeSeconds", 5);
        r.put("ClusterIdentifier", "wh");
        r.put("DbUser", "admin");
        r.put("Database", "dev");
        return r;
    }

    @Test
    void listTablesAndDescribeTableReadInformationSchema() {
        service.executeStatement(req("create table cat (id int not null, name varchar(30))"), REGION);

        ObjectNode listReq = targetReq();
        listReq.put("TablePattern", "cat");
        ObjectNode tables = service.listTables(listReq, REGION);
        assertTrue(tables.get("Tables").findValuesAsString("name").stream()
                .anyMatch(n -> n.equalsIgnoreCase("cat")));

        ObjectNode descReq = targetReq();
        descReq.put("Table", "cat");
        ObjectNode described = service.describeTable(descReq, REGION);
        assertEquals("cat", described.get("TableName").asString());
        assertEquals(2, described.get("ColumnList").size());
        assertTrue(described.get("ColumnList").get(0).has("typeName"));
        assertTrue(described.get("ColumnList").get(0).has("nullable"));
    }

    @Test
    void listSchemasReturnsSchemata() {
        ObjectNode schemas = service.listSchemas(targetReq(), REGION);
        assertTrue(schemas.get("Schemas").size() >= 1);
    }

    @Test
    void singleStatementWithATrailingCommentContainingASemicolonIsAllowed() {
        String id = service.executeStatement(req("select 1 as one -- pick; the; first\n"), REGION)
                .get("Id").asString();
        assertEquals("FINISHED", service.describeStatement(idOf(id)).get("Status").asString());
    }

    @Test
    void jsonStatementReturnsTypedRecordsOnlyThroughGetStatementResult() {
        service.executeStatement(req("create table v2 (id int, name varchar(20))"), REGION);
        service.executeStatement(req("insert into v2 values (1, 'a')"), REGION);
        String id = service.executeStatement(req("select id, name from v2 order by id"), REGION)
                .get("Id").asString();

        AwsException error = assertThrows(AwsException.class, () -> service.getStatementResultV2(idOf(id)));
        assertEquals("ValidationException", error.getErrorCode());
        ObjectNode result = service.getStatementResult(idOf(id));
        assertEquals(1, result.get("Records").size());
        assertEquals(1L, result.get("Records").get(0).get(0).get("longValue").asLong());
        assertEquals("a", result.get("Records").get(0).get(1).get("stringValue").asString());
    }

    @Test
    void getStatementResultV2CsvFormatQuotesEmbeddedDelimiters() {
        service.executeStatement(req("create table v2csv (v varchar(20))"), REGION);
        service.executeStatement(req("insert into v2csv values ('a,b')"), REGION);
        ObjectNode r = req("select v from v2csv");
        r.put("ResultFormat", "CSV");
        String id = service.executeStatement(r, REGION).get("Id").asString();

        AwsException error = assertThrows(AwsException.class, () -> service.getStatementResult(idOf(id)));
        assertEquals("ValidationException", error.getErrorCode());
        ObjectNode result = service.getStatementResultV2(idOf(id));
        assertEquals("CSV", result.get("ResultFormat").asString());
        assertEquals("\"a,b\"", result.get("Records").get(0).get("CSVRecords").asString());
    }

    @Test
    void legacyUnknownFormatRemainsReadableAsJson() {
        String id = service.executeStatement(req("SELECT 42"), REGION).path("Id").asString();
        RedshiftDataStatementStore.StoredStatement legacy = store.get(id);
        legacy.resultFormat = "XML";
        store.put(legacy);
        assertEquals(42L, service.getStatementResult(idOf(id)).path("Records").get(0).get(0).path("longValue").asLong());
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> service.getStatementResultV2(idOf(id))).getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"XML", "", " JSON "})
    void unknownResultFormatsAreRejectedBeforeSubmission(String format) {
        ObjectNode single = req("SELECT 42").put("ResultFormat", format);
        ObjectNode batch = batchReq("SELECT 42").put("ResultFormat", format);
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> service.executeStatement(single, REGION)).getErrorCode());
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> service.batchExecuteStatement(batch, REGION)).getErrorCode());
        assertTrue(service.listStatements(om.createObjectNode()).path("Statements").isEmpty());
        verifyNoInteractions(factory);
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "cSv"})
    void knownResultFormatsAreCanonicalized(String format) {
        String id = service.executeStatement(req("SELECT 42").put("ResultFormat", format), REGION).path("Id").asString();
        assertEquals(format.toUpperCase(Locale.ROOT),
                service.describeStatement(idOf(id)).path("ResultFormat").asString());
    }

    @Test
    void malformedNextTokenIsRejected() {
        service.executeStatement(req("create table tok (id int)"), REGION);
        service.executeStatement(req("insert into tok values (1)"), REGION);
        String id = service.executeStatement(req("select id from tok"), REGION).get("Id").asString();
        ObjectNode r = idOf(id);
        r.put("NextToken", "not-base64!!");
        AwsException e = assertThrows(AwsException.class, () -> service.getStatementResult(r));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void cancelOnFailedStatementIsRejectedAndLeavesItFailed() {
        String id = service.executeStatement(req("select * from missing_table"), REGION).get("Id").asString();
        assertEquals("FAILED", service.describeStatement(idOf(id)).get("Status").asString());
        AwsException rejected = assertThrows(AwsException.class, () -> service.cancelStatement(idOf(id)));
        assertEquals("Could not cancel a query that is already in FAILED state with ID: " + id, rejected.getMessage());
        assertEquals("FAILED", service.describeStatement(idOf(id)).get("Status").asString());
    }

    @Test
    void listStatementsWithZeroMaxResultsDoesNotEmitANonTerminatingToken() {
        service.executeStatement(req("select 1"), REGION);
        service.executeStatement(req("select 2"), REGION);
        ObjectNode result = service.listStatements(om.createObjectNode().put("MaxResults", 0));
        assertEquals(2, result.get("Statements").size());
        assertFalse(result.has("NextToken"));
    }

    @Test
    void listStatementsRejectsMaxResultsAboveOneHundred() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.listStatements(om.createObjectNode().put("MaxResults", 500)));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void executeStatementStoresAndReturnsQueryParameters() {
        ObjectNode request = req("select CAST(:value AS INTEGER) + 1 as res");
        ArrayNode params = request.putArray("Parameters");
        params.addObject().put("name", "value").put("value", "41");
        String id = service.executeStatement(request, REGION).get("Id").asString();

        ObjectNode described = service.describeStatement(idOf(id));
        assertEquals("FINISHED", described.get("Status").asString());
        assertTrue(described.has("QueryParameters"));
        ArrayNode queryParams = (ArrayNode) described.get("QueryParameters");
        assertEquals(1, queryParams.size());
        assertEquals("value", queryParams.get(0).get("name").asString());
        assertEquals("41", queryParams.get(0).get("value").asString());

        ObjectNode listed = service.listStatements(om.createObjectNode());
        JsonNode listedStatement = null;
        for (JsonNode s : listed.get("Statements")) {
            if (id.equals(s.path("Id").asString())) {
                listedStatement = s;
                break;
            }
        }
        assertNotNull(listedStatement);
        assertTrue(listedStatement.has("QueryParameters"));
        ArrayNode listedParams = (ArrayNode) listedStatement.get("QueryParameters");
        assertEquals(1, listedParams.size());
        assertEquals("value", listedParams.get(0).get("name").asString());
        assertEquals("41", listedParams.get(0).get("value").asString());
    }

    @Test
    void describeTableMatchesTheExactNameNotAPattern() {
        service.executeStatement(req("create table a_b (x int)"), REGION);
        service.executeStatement(req("create table axb (y int, z int)"), REGION);

        ObjectNode descReq = targetReq();
        descReq.put("Table", "a_b");
        ObjectNode described = service.describeTable(descReq, REGION);
        assertEquals(1, described.get("ColumnList").size());
        assertEquals("x", described.get("ColumnList").get(0).get("name").asString().toLowerCase());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "VACUUM t", "  -- note\n create database d", "CREATE INDEX CONCURRENTLY i ON t (c)",
            "create unique index concurrently i on t (c)", "DROP INDEX CONCURRENTLY i",
            "REINDEX TABLE CONCURRENTLY t", "ALTER SYSTEM SET work_mem = '8MB'"})
    void transactionIncompatibleCommandsRunOutsideATransaction(String sql) {
        assertTrue(RedshiftDataService.AUTO_COMMIT_SQL.matcher(sql).find(), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE INDEX i ON t (c)", "REINDEX TABLE t", "select 'vacuum'", "CREATE TABLE concurrently (a int)"})
    void ordinaryCommandsStayInsideATransaction(String sql) {
        assertFalse(RedshiftDataService.AUTO_COMMIT_SQL.matcher(sql).find(), sql);
    }
}
