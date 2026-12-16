package io.floci.aws.services.athena;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * How {@code StartQueryExecution} uses the work group a query names, as Athena (engine version 3) answers: it
 * refuses one that does not exist or is disabled, and writes the result where the work group and the query say.
 */
@QuarkusTest
class AthenaQueryWorkGroupIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    /** A Region of this class's own, so the work groups it leaves are in no other test's listing. */
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20261203/me-central-1/athena/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .header("Authorization", AUTHORIZATION)
            .header("X-Amz-Target", "AmazonAthena." + action)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static void createWorkGroup(String name, boolean enforced, String outputLocation) {
        String result = outputLocation == null ? ""
                : ", \"ResultConfiguration\": { \"OutputLocation\": \"" + outputLocation + "\" }";
        call("CreateWorkGroup", "{ \"Name\": \"" + name + "\", \"Configuration\": { "
                + "\"EnforceWorkGroupConfiguration\": " + enforced + result + " } }").statusCode(200);
    }

    /** Starts {@code SELECT 1} in {@code workGroup} and returns the result object the execution reports. */
    private static String outputLocationOf(String workGroup, String queryLocation) {
        String result = queryLocation == null ? ""
                : ", \"ResultConfiguration\": { \"OutputLocation\": \"" + queryLocation + "\" }";
        String id = call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \""
                + workGroup + "\"" + result + " }").statusCode(200).extract().path("QueryExecutionId");
        String location = call("GetQueryExecution", "{ \"QueryExecutionId\": \"" + id + "\" }")
                .statusCode(200)
                .body("QueryExecution.WorkGroup", equalTo(workGroup))
                .extract().path("QueryExecution.ResultConfiguration.OutputLocation");
        return location.replace(id, "<id>");
    }

    @Test
    void aQueryInAWorkGroupThatDoesNotExistIsRefusedWithoutNamingIt() {
        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"query-wg-missing\" }")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("WorkGroup is not found."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    /** Athena looks the work group up before it reads the statement. */
    @Test
    void theWorkGroupIsCheckedBeforeTheStatement() {
        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1; SELECT 2\", \"WorkGroup\": \"query-wg-missing\" }")
            .statusCode(400)
            .body("message", equalTo("WorkGroup is not found."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    @Test
    void aQueryInADisabledWorkGroupIsRefused() {
        createWorkGroup("query-wg-disabled", false, "s3://query-wg-bucket/disabled/");
        call("UpdateWorkGroup", "{ \"WorkGroup\": \"query-wg-disabled\", \"State\": \"DISABLED\" }").statusCode(200);

        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"query-wg-disabled\","
                + " \"ResultConfiguration\": { \"OutputLocation\": \"s3://query-wg-bucket/query/\" } }")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("WorkGroup query-wg-disabled is disabled."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    @Test
    void aWorkGroupThatEnforcesItsConfigurationOverridesTheQuerysLocation() {
        createWorkGroup("query-wg-enforced", true, "s3://query-wg-bucket/enforced/");

        Assertions.assertEquals("s3://query-wg-bucket/enforced/<id>.csv", outputLocationOf("query-wg-enforced", null));
        Assertions.assertEquals("s3://query-wg-bucket/enforced/<id>.csv",
                outputLocationOf("query-wg-enforced", "s3://query-wg-bucket/query/"));
    }

    @Test
    void aWorkGroupThatDoesNotEnforceItsConfigurationYieldsToTheQuerysLocation() {
        createWorkGroup("query-wg-open", false, "s3://query-wg-bucket/open/");

        Assertions.assertEquals("s3://query-wg-bucket/open/<id>.csv", outputLocationOf("query-wg-open", null));
        Assertions.assertEquals("s3://query-wg-bucket/query/<id>.csv",
                outputLocationOf("query-wg-open", "s3://query-wg-bucket/query/"));
        Assertions.assertEquals("s3://query-wg-bucket/query2/<id>.csv",
                outputLocationOf("query-wg-open", "s3://query-wg-bucket/query2"));
    }

    /** Athena refuses such a query; Floci writes its result to a bucket of its own. */
    @Test
    void aQueryWithALocationInNeitherPlaceIsWrittenToFlocisOwnBucket() {
        createWorkGroup("query-wg-bare", true, null);

        Assertions.assertEquals("s3://floci-athena-results/results/<id>.csv", outputLocationOf("query-wg-bare", null));
        Assertions.assertEquals("s3://query-wg-bucket/query/<id>.csv",
                outputLocationOf("query-wg-bare", "s3://query-wg-bucket/query/"));
    }
}
