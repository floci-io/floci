package io.floci.aws.services.athena;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.BatchGetPreparedStatementResponse;
import software.amazon.awssdk.services.athena.model.BatchGetQueryExecutionResponse;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;
import software.amazon.awssdk.services.athena.model.PreparedStatement;
import software.amazon.awssdk.services.athena.model.PreparedStatementSummary;
import software.amazon.awssdk.services.athena.model.QueryExecution;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.ResourceNotFoundException;
import software.amazon.awssdk.services.athena.model.StatementType;
import software.amazon.awssdk.services.athena.model.UnprocessedPreparedStatementName;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Prepared statements over the API and in SQL. Queries here don't reach the engine; AthenaServiceTest binds them. */
@QuarkusTest
class AthenaPreparedStatementIntegrationTest {

    private static final String REGION = "eu-west-2";
    private static final AtomicLong ACCOUNTS = new AtomicLong(741680810000L);

    private String account;
    private AthenaClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
        client = AwsTestClients.create(AthenaClient.builder(), account, Region.of(REGION));
        client.createWorkGroup(request -> request.name("team"));
    }

    @AfterEach
    void closeClient() {
        try (AthenaClient closing = client) {
            closing.deleteWorkGroup(request -> request.workGroup("team").recursiveDeleteOption(true));
        }
    }

    @Test
    void aStatementIsCreatedReadUpdatedAndDeleted() {
        create("by_year", "SELECT ? AS col");
        PreparedStatement created = read("by_year");
        assertEquals("SELECT ? AS col", created.queryStatement());
        assertEquals("team", created.workGroupName());
        assertNull(created.description());

        client.updatePreparedStatement(request -> request.workGroup("team").statementName("by_year")
                .queryStatement("SELECT ? AS other").description("yearly"));
        client.updatePreparedStatement(request -> request.workGroup("team").statementName("by_year")
                .queryStatement("SELECT ? AS third"));
        PreparedStatement updated = read("by_year");
        assertEquals("SELECT ? AS third", updated.queryStatement());
        assertEquals("yearly", updated.description());
        assertFalse(updated.lastModifiedTime().isBefore(created.lastModifiedTime()));

        client.deletePreparedStatement(request -> request.workGroup("team").statementName("by_year"));
        assertEquals("No Prepared Statement with statement name by_year exists in WorkGroup team",
                assertThrows(ResourceNotFoundException.class, () -> read("by_year"))
                        .awsErrorDetails().errorMessage());
    }

    @Test
    void refusalsReadAsAthenasDo() {
        create("by_year", "SELECT 1");

        json("CreatePreparedStatement", """
                {"WorkGroup":"team","StatementName":"by_year","QueryStatement":"SELECT 2"}""")
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("AthenaErrorCode", equalTo("INVALID_INPUT"))
                .body("message", equalTo("Prepared Statement by_year already exists in WorkGroup team "));
        assertEquals("SELECT 1", read("by_year").queryStatement());
        json("UpdatePreparedStatement", """
                {"WorkGroup":"team","StatementName":"absent","QueryStatement":"SELECT 2"}""")
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Prepared Statement absent does not exist in WorkGroup team "));
        json("DeletePreparedStatement", """
                {"WorkGroup":"team","StatementName":"absent"}""")
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("PreparedStatement absent was not found in WorkGroup team"));
        for (String action : List.of("CreatePreparedStatement", "UpdatePreparedStatement", "GetPreparedStatement",
                "DeletePreparedStatement", "ListPreparedStatements")) {
            json(action, """
                    {"WorkGroup":"gone","StatementName":"by_year","QueryStatement":"SELECT 2"}""")
                    .statusCode(400)
                    .body("__type", equalTo("InvalidRequestException"))
                    .body("message", equalTo("WorkGroup is not found."));
        }
        json("CreatePreparedStatement", """
                {"WorkGroup":"team","StatementName":"by_month","QueryStatement":""}""")
                .statusCode(400)
                .body("AthenaErrorCode", equalTo("INVALID_INPUT"))
                .body("message", equalTo("1 validation error detected: Value at 'queryStatement' failed to satisfy "
                        + "constraint: Member must have length greater than or equal to 1"));
        json("ListPreparedStatements", """
                {"WorkGroup":"team","NextToken":"nonsense"}""")
                .statusCode(400)
                .body("message", equalTo("The nextPageToken is malformed: nonsense"));
    }

    @Test
    void listPagesThroughNamesAndTimesAndBatchGetReportsTheMissing() {
        create("b_second", "SELECT 2");
        create("a_first", "SELECT 1");

        List<PreparedStatementSummary> listed = client.listPreparedStatementsPaginator(request -> request
                .workGroup("team").maxResults(1)).stream().flatMap(page -> page.preparedStatements().stream()).toList();
        assertEquals(List.of("a_first", "b_second"),
                listed.stream().map(PreparedStatementSummary::statementName).toList());
        json("ListPreparedStatements", "{\"WorkGroup\":\"team\",\"MaxResults\":1}")
                .statusCode(200)
                .body("PreparedStatements[0]", aMapWithSize(2));

        BatchGetPreparedStatementResponse batch = client.batchGetPreparedStatement(request -> request
                .workGroup("team").preparedStatementNames("a_first", "absent"));
        assertEquals(List.of("SELECT 1"),
                batch.preparedStatements().stream().map(PreparedStatement::queryStatement).toList());
        UnprocessedPreparedStatementName missing = batch.unprocessedPreparedStatementNames().getFirst();
        assertEquals("absent", missing.statementName());
        assertEquals("STATEMENTNAME_NOT_FOUND", missing.errorCode());
        assertEquals("PreparedStatement absent was not found", missing.errorMessage());
        json("BatchGetPreparedStatement", "{\"WorkGroup\":\"team\",\"PreparedStatementNames\":[]}")
                .statusCode(200)
                .body("PreparedStatements", equalTo(List.of()))
                .body("UnprocessedPreparedStatementNames", equalTo(List.of()));
    }

    @Test
    void sqlPreparesReplacesRunsAndDeallocatesAStatement() {
        QueryExecution prepared = run("PREPARE by_year FROM SELECT ? AS col;");
        assertEquals(QueryExecutionState.SUCCEEDED, prepared.status().state());
        assertEquals(StatementType.UTILITY, prepared.statementType());
        assertEquals("SELECT ? AS col", read("by_year").queryStatement());

        run("PREPARE by_year FROM SELECT ? AS other");
        assertEquals("SELECT ? AS other", read("by_year").queryStatement());

        QueryExecution executed = run("EXECUTE by_year USING 1");
        assertEquals("EXECUTE by_year USING 1", executed.query());
        assertEquals("EXECUTE", executed.substatementType());
        InvalidRequestException elsewhere = assertThrows(InvalidRequestException.class, () -> client
                .startQueryExecution(request -> request.queryString("EXECUTE by_year USING 1")));
        assertEquals("PreparedStatement was not found in workGroup", elsewhere.awsErrorDetails().errorMessage());
        assertTrue(client.listQueryExecutions(request -> request.workGroup("primary")).queryExecutionIds().isEmpty());

        assertEquals(QueryExecutionState.SUCCEEDED, run("DEALLOCATE PREPARE by_year").status().state());
        assertThrows(ResourceNotFoundException.class, () -> read("by_year"));
        assertThrows(InvalidRequestException.class, () -> run("EXECUTE by_year USING 1"));
    }

    @Test
    void aWorkgroupTakesItsStatementsWithIt() {
        create("by_year", "SELECT 1");

        client.deleteWorkGroup(request -> request.workGroup("team"));
        client.createWorkGroup(request -> request.name("team"));

        assertTrue(client.listPreparedStatements(request -> request.workGroup("team")).preparedStatements().isEmpty());
    }

    @Test
    void theRestRoutesReachEveryOperation() {
        String statements = "/workgroups/team/prepared-statements";
        rest().body("{\"StatementName\":\"by_year\",\"QueryStatement\":\"SELECT 1\"}")
                .when().post(statements).then().statusCode(200);
        rest().body("{\"QueryStatement\":\"SELECT 2\"}")
                .when().patch(statements + "/by_year").then().statusCode(200);
        rest().when().get(statements + "/by_year").then().statusCode(200)
                .body("PreparedStatement.QueryStatement", equalTo("SELECT 2"))
                .body("PreparedStatement", not(hasKey("Description")));
        rest().when().get(statements + "?MaxResults=5").then().statusCode(200)
                .body("PreparedStatements.StatementName", equalTo(List.of("by_year")));
        rest().body("{\"PreparedStatementNames\":[\"by_year\"]}")
                .when().post("/workgroups/team/batch-get-prepared-statements").then().statusCode(200)
                .body("PreparedStatements.StatementName", equalTo(List.of("by_year")));
        String id = run("EXECUTE by_year").queryExecutionId();
        rest().body("{\"QueryExecutionIds\":[\"" + id + "\"]}")
                .when().post("/batch-get-query-executions").then().statusCode(200)
                .body("QueryExecutions.QueryExecutionId", equalTo(List.of(id)));
        rest().when().delete(statements + "/by_year").then().statusCode(200);
        rest().when().get(statements + "/by_year").then().statusCode(400);
    }

    @Test
    void queryExecutionsAreReadInABatch() {
        String first = run("SELECT 1").queryExecutionId();
        String second = run("SELECT 2").queryExecutionId();
        String absent = UUID.randomUUID().toString();

        BatchGetQueryExecutionResponse batch = client.batchGetQueryExecution(request -> request
                .queryExecutionIds(first, absent, second));
        assertEquals(List.of("SELECT 1", "SELECT 2"),
                batch.queryExecutions().stream().map(QueryExecution::query).toList());
        assertEquals(absent, batch.unprocessedQueryExecutionIds().getFirst().queryExecutionId());
        assertEquals("QUERY_EXECUTION_NOT_FOUND", batch.unprocessedQueryExecutionIds().getFirst().errorCode());
        assertEquals("QueryExecution " + absent + " was not found",
                batch.unprocessedQueryExecutionIds().getFirst().errorMessage());

        assertEquals("At least one valid query execution Id is required.", batchRefusal(List.of(absent)));
        assertEquals("Duplicate keys in queryExecutionIds", batchRefusal(List.of(first, first)));
        assertEquals("1 validation error detected: Value at 'queryExecutionIds' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 50",
                batchRefusal(IntStream.range(0, 51).mapToObj(i -> UUID.randomUUID().toString()).toList()));
    }

    private String batchRefusal(List<String> ids) {
        return assertThrows(InvalidRequestException.class,
                () -> client.batchGetQueryExecution(request -> request.queryExecutionIds(ids)))
                .awsErrorDetails().errorMessage();
    }

    private void create(String name, String query) {
        client.createPreparedStatement(request -> request.workGroup("team").statementName(name).queryStatement(query));
    }

    private PreparedStatement read(String name) {
        return client.getPreparedStatement(request -> request.workGroup("team").statementName(name))
                .preparedStatement();
    }

    private QueryExecution run(String query) {
        String id = client.startQueryExecution(request -> request.workGroup("team").queryString(query))
                .queryExecutionId();
        return client.getQueryExecution(request -> request.queryExecutionId(id)).queryExecution();
    }

    private ValidatableResponse json(String action, String body) {
        return AthenaRequests.json(EnforcementFixtures.auth(account, REGION, "athena"), action, body);
    }

    private RequestSpecification rest() {
        return given().contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(account, REGION, "athena"));
    }
}
