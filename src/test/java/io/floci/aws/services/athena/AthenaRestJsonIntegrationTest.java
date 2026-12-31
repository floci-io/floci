package io.floci.aws.services.athena;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingDatabase;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingTable;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Athena as the SDKs released since December 2026 send it: REST-JSON, each operation on the route
 * its model gives it, its input spread over the path, the query string and the body.
 */
@QuarkusTest
class AthenaRestJsonIntegrationTest {

    private static final String ACCOUNT = "741680900001";
    private static final String REGION = "eu-west-3";
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();

    private final List<String> workGroups = new ArrayList<>();
    private final List<String> dataCatalogs = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteWhatTheTestMade() {
        workGroups.forEach(name -> athena().when().delete("/workgroups/" + name + "?RecursiveDeleteOption=true"));
        dataCatalogs.forEach(name -> athena().when().delete("/data-catalogs/" + name));
    }

    @Test
    void listsWorkGroups() {
        athena().when().get("/workgroups")
                .then().statusCode(200)
                .contentType(containsString("application/json"))
                .body("WorkGroups.Name", hasItem("primary"));
    }

    @Test
    void readsAMemberFromThePath() {
        athena().when().get("/workgroups/primary")
                .then().statusCode(200)
                .body("WorkGroup.Name", equalTo("primary"));
    }

    @Test
    void readsMembersFromThePathAndTheBodyTogether() {
        String name = createWorkGroup();

        athena().body("{\"Description\":\"updated over REST\"}")
                .when().patch("/workgroups/" + name)
                .then().statusCode(200);

        athena().when().get("/workgroups/" + name)
                .then().statusCode(200)
                .body("WorkGroup.Description", equalTo("updated over REST"));
    }

    @Test
    void readsAnIntegerFromTheQueryString() {
        createWorkGroup();

        athena().when().get("/workgroups?MaxResults=1")
                .then().statusCode(200)
                .body("WorkGroups", hasSize(1))
                .body("NextToken", notNullValue());
    }

    @Test
    void refusesAQueryStringIntegerThatIsNoInteger() {
        athena().when().get("/workgroups?MaxResults=many")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void keepsANumericStringMemberAString() {
        String digits = Long.toString(System.nanoTime());
        createWorkGroup(digits);

        athena().when().get("/query-executions?WorkGroup=" + digits)
                .then().statusCode(200)
                .body("QueryExecutionIds", empty());
    }

    @Test
    void readsABooleanFromTheQueryString() {
        String name = createWorkGroup();
        createNamedQuery(name);

        athena().when().delete("/workgroups/" + name)
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
        athena().when().delete("/workgroups/" + name + "?RecursiveDeleteOption=false")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));

        athena().when().delete("/workgroups/" + name + "?RecursiveDeleteOption=true")
                .then().statusCode(200);

        athena().when().get("/workgroups/" + name)
                .then().statusCode(400);
    }

    @Test
    void refusesAQueryStringBooleanThatIsNoBoolean() {
        String name = createWorkGroup();

        athena().when().delete("/workgroups/" + name + "?RecursiveDeleteOption=yes")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));

        athena().when().get("/workgroups/" + name)
                .then().statusCode(200);
    }

    @Test
    void readsAListFromTheQueryString() {
        String arn = workGroupArn(createWorkGroup());
        athena().urlEncodingEnabled(false)
                .body("{\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"},{\"Key\":\"stage\",\"Value\":\"dev\"},"
                        + "{\"Key\":\"owner\",\"Value\":\"Alice\"}]}")
                .when().post("/tags/" + arn)
                .then().statusCode(200);

        athena().urlEncodingEnabled(false)
                .when().delete("/tags/" + arn + "?TagKeys=team")
                .then().statusCode(200);
        athena().urlEncodingEnabled(false)
                .when().get("/tags/" + arn)
                .then().statusCode(200)
                .body("Tags.Key", equalTo(List.of("stage", "owner")));

        athena().urlEncodingEnabled(false)
                .when().delete("/tags/" + arn + "?TagKeys=stage&TagKeys=owner")
                .then().statusCode(200);
        athena().urlEncodingEnabled(false)
                .when().get("/tags/" + arn)
                .then().statusCode(200)
                .body("Tags", empty());
    }

    @Test
    void ignoresABodyMemberNamedInTheQueryString() {
        String named = createWorkGroup();
        String other = createWorkGroup();

        String id = athena().body("{\"Name\":\"q\",\"Database\":\"default\",\"QueryString\":\"SELECT 1\","
                        + "\"WorkGroup\":\"" + named + "\"}")
                .when().post("/named-queries?WorkGroup=" + other)
                .then().statusCode(200)
                .extract().path("NamedQueryId");

        athena().when().get("/named-queries/" + id)
                .then().statusCode(200)
                .body("NamedQuery.WorkGroup", equalTo(named));
        athena().when().post("/workgroups?Name=rest-from-query")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void servesTheNamedQueryRoutes() {
        String workGroup = createWorkGroup();
        String id = createNamedQuery(workGroup);

        athena().when().get("/named-queries?WorkGroup=" + workGroup)
                .then().statusCode(200)
                .body("NamedQueryIds", equalTo(List.of(id)));
        athena().body("{\"NamedQueryIds\":[\"" + id + "\"]}")
                .when().post("/batch-get-named-queries")
                .then().statusCode(200)
                .body("NamedQueries.NamedQueryId", equalTo(List.of(id)));
        athena().body("{\"Name\":\"renamed\",\"QueryString\":\"SELECT 2\"}")
                .when().patch("/named-queries/" + id)
                .then().statusCode(200);
        athena().when().get("/named-queries/" + id)
                .then().statusCode(200)
                .body("NamedQuery.Name", equalTo("renamed"))
                .body("NamedQuery.QueryString", equalTo("SELECT 2"));

        athena().when().delete("/named-queries/" + id)
                .then().statusCode(200);
        athena().when().get("/named-queries?WorkGroup=" + workGroup)
                .then().statusCode(200)
                .body("NamedQueryIds", empty());
    }

    @Test
    void servesTheDataCatalogRoutes() {
        String name = "rest_" + UUID.randomUUID().toString().substring(0, 8);
        dataCatalogs.add(name);

        athena().body("{\"Name\":\"" + name + "\",\"Type\":\"HIVE\","
                        + "\"Parameters\":{\"metadata-function\":\"arn:aws:lambda:" + REGION + ":" + ACCOUNT
                        + ":function:catalog\"}}")
                .when().post("/data-catalogs")
                .then().statusCode(200);
        athena().when().get("/data-catalogs")
                .then().statusCode(200)
                .body("DataCatalogsSummary.CatalogName", hasItem(name));
        athena().body("{\"Type\":\"HIVE\",\"Description\":\"updated over REST\","
                        + "\"Parameters\":{\"metadata-function\":\"arn:aws:lambda:" + REGION + ":" + ACCOUNT
                        + ":function:catalog\"}}")
                .when().patch("/data-catalogs/" + name)
                .then().statusCode(200);
        athena().when().get("/data-catalogs/" + name)
                .then().statusCode(200)
                .body("DataCatalog.Name", equalTo(name))
                .body("DataCatalog.Description", equalTo("updated over REST"));

        athena().when().delete("/data-catalogs/" + name)
                .then().statusCode(200);
        athena().when().get("/data-catalogs/" + name)
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void servesTheDatabaseAndTableRoutes() {
        athena().when().get("/data-catalogs/AwsDataCatalog/databases")
                .then().statusCode(200)
                .body("DatabaseList", notNullValue());
        for (String route : List.of("rest_missing", "rest_missing/tables")) {
            athena().when().get("/data-catalogs/AwsDataCatalog/databases/" + route)
                    .then().statusCode(400)
                    .body("__type", equalTo("MetadataException"))
                    .body("message", relayedMissingDatabase("rest_missing"));
        }
        athena().when().get("/data-catalogs/AwsDataCatalog/databases/rest_missing/tables/rest_table")
                .then().statusCode(400)
                .body("__type", equalTo("MetadataException"))
                .body("message", relayedMissingTable());
    }

    @Test
    void servesTheQueryExecutionRoutes() {
        // Running a query takes the DuckDB sidecar: each route is shown to reach its operation by the refusal
        // that operation gives.
        athena().body("{}").when().post("/query-executions")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo("1 validation error detected: Value at 'queryString' failed to satisfy constraint: Member must "
                        + "not be null"));
        String missing = UUID.randomUUID().toString();
        athena().when().get("/query-executions/" + missing)
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString(missing));
        athena().when().get("/query-executions/" + missing + "/results")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString(missing));
        athena().when().post("/query-executions/" + missing + "/stop")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString(missing));
    }

    @Test
    void namesTheErrorInTheRestJsonHeader() {
        athena().when().get("/workgroups/rest-missing")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("InvalidRequestException"))
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", containsString("rest-missing"));
    }

    @Test
    void refusesABodyThatIsNoJsonObject() {
        athena().body("[").when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));

        athena().body("[]").when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    @Test
    void refusesABodyLabelledCbor() {
        String name = "rest-" + UUID.randomUUID().toString().substring(0, 8);

        athena().contentType("application/cbor")
                .body(("{\"Name\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8))
                .when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
        athena().when().get("/workgroups/" + name)
                .then().statusCode(400);
    }

    @Test
    void readsAGzipBodyAndRefusesOneOnlyLabelledGzip() throws IOException {
        String name = "rest-" + UUID.randomUUID().toString().substring(0, 8);
        workGroups.add(name);
        byte[] json = ("{\"Name\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(json);
        }

        athena().header("Content-Encoding", "gzip").body(json).when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
        athena().header("Content-Encoding", "gzip").body(compressed.toByteArray()).when().post("/workgroups")
                .then().statusCode(200);
        athena().when().get("/workgroups/" + name)
                .then().statusCode(200);
    }

    @Test
    void readsABodyAsTheJson11EndpointReadsIt() {
        String name = "rest-" + UUID.randomUUID().toString().substring(0, 8);

        athena().body("{\"Name\":\"" + name + "\"} trailing").when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
        athena().when().get("/workgroups/" + name)
                .then().statusCode(400);

        athena().body("  ").when().post("/workgroups")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    void answersARouteItDoesNotServeAsAthena() {
        athena().when().get("/sessions/rest-session")
                .then().statusCode(404)
                .contentType(containsString("application/json"))
                .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    void answersARouteItDoesNotServeBesideOnesItServes() {
        athena().when().get("/query-executions/rest-execution/runtime-statistics")
                .then().statusCode(404)
                .body("__type", equalTo("UnknownOperationException"));
        athena().body("{}").when().post("/workgroups/primary/sessions")
                .then().statusCode(404)
                .body("__type", equalTo("UnknownOperationException"));
        athena().body("{}").when().put("/workgroups/primary")
                .then().statusCode(404)
                .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    void leavesTheSamePathToS3WhenTheRequestIsSignedForS3() {
        signedFor("s3").when().get("/workgroups")
                .then().statusCode(404)
                .body(containsString("<Code>NoSuchBucket</Code>"));
    }

    @Test
    void refusesTheInternalPrefixToARequestNotSignedForAthena() {
        signedFor("s3").when().get("/_athena/workgroups")
                .then().statusCode(400)
                .body(containsString("<Code>InvalidBucketName</Code>"));
    }

    @Test
    void stillAnswersJson11SignedForAthena() {
        signedFor("athena")
                .header("X-Amz-Target", "AmazonAthena.ListWorkGroups")
                .contentType("application/x-amz-json-1.1")
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .body("WorkGroups.Name", hasItem("primary"));
    }

    @Test
    void stillAnswersRpcV2CborSignedForAthena() {
        byte[] response = signedFor("athena")
                .header("smithy-protocol", "rpc-v2-cbor")
                .contentType("application/cbor")
                .accept("application/cbor")
                .body(CBOR_MAPPER.writeValueAsBytes(CBOR_MAPPER.createObjectNode()))
                .when().post("/service/AmazonAthena/operation/ListWorkGroups")
                .then().statusCode(200)
                .header("smithy-protocol", equalTo("rpc-v2-cbor"))
                .contentType("application/cbor")
                .extract().asByteArray();

        List<String> names = new ArrayList<>();
        CBOR_MAPPER.readTree(response).path("WorkGroups")
                .forEach(group -> names.add(group.path("Name").asString()));
        assertThat(names, hasItem("primary"));
    }

    private String createWorkGroup() {
        return createWorkGroup("rest-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private String createWorkGroup(String name) {
        workGroups.add(name);
        athena().body("{\"Name\":\"" + name + "\"}")
                .when().post("/workgroups")
                .then().statusCode(200);
        return name;
    }

    private static String createNamedQuery(String workGroup) {
        return athena().body("{\"Name\":\"q\",\"Database\":\"default\",\"QueryString\":\"SELECT 1\","
                        + "\"WorkGroup\":\"" + workGroup + "\"}")
                .when().post("/named-queries")
                .then().statusCode(200)
                .extract().path("NamedQueryId");
    }

    /** A workgroup's ARN as an SDK sends it in a path: percent-encoded into the one segment its label is. */
    private static String workGroupArn(String name) {
        return "arn%3Aaws%3Aathena%3A" + REGION + "%3A" + ACCOUNT + "%3Aworkgroup%2F" + name;
    }

    private static RequestSpecification athena() {
        return signedFor("athena").contentType("application/json");
    }

    private static RequestSpecification signedFor(String service) {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, REGION, service));
    }
}
