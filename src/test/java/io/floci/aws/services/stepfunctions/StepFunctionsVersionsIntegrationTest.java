package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * State machine version APIs — the Terraform AWS provider calls ListStateMachineVersions after
 * creating an aws_sfn_state_machine; previously Floci returned UnsupportedOperation.
 */
@QuarkusTest
class StepFunctionsVersionsIntegrationTest {

    private static final String CT = "application/x-amz-json-1.0";
    private static final String DEF = "{\\\"StartAt\\\":\\\"D\\\",\\\"States\\\":{\\\"D\\\":{\\\"Type\\\":\\\"Pass\\\",\\\"End\\\":true}}}";

    @BeforeAll
    static void setup() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String target, String body) {
        return given().header("X-Amz-Target", "AWSStepFunctions." + target).contentType(CT).body(body).when().post("/");
    }

    private static Response publish(String arn, String revisionId, String description) {
        return call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\",\"revisionId\":\""
                + revisionId + "\",\"description\":\"" + description + "\"}");
    }

    @Test
    void listVersionsEmptyByDefaultThenPublishAndDelete() {
        String name = "ver-test-" + System.currentTimeMillis();
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"}")
                .then().statusCode(200).extract().jsonPath().getString("stateMachineArn");

        // No versions published yet -> empty list (the call that previously failed).
        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersions", is(Collections.emptyList()));

        // Publish a version.
        String versionArn = call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersionArn", containsString(arn + ":1"))
                .extract().jsonPath().getString("stateMachineVersionArn");

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersions[0].stateMachineVersionArn", is(versionArn));

        // Delete it.
        call("DeleteStateMachineVersion", "{\"stateMachineVersionArn\":\"" + versionArn + "\"}")
                .then().statusCode(200);
        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersions", is(Collections.emptyList()));
    }

    @Test
    void publishIsIdempotentPerRevisionAndVersionsAreReturnedNewestFirst() {
        String name = "ver-order-" + System.currentTimeMillis();
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"}")
                .then().statusCode(200).extract().jsonPath().getString("stateMachineArn");

        // Re-publishing the same revision is idempotent and returns the existing version.
        call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersionArn", is(arn + ":1"));
        call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200).body("stateMachineVersionArn", is(arn + ":1"));

        // Each update creates a new revision, so publishing those revisions advances the version.
        call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r2\",\"publish\":true}")
                .then().statusCode(200).body("stateMachineVersionArn", is(arn + ":2"));
        call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r3\",\"publish\":true}")
                .then().statusCode(200).body("stateMachineVersionArn", is(arn + ":3"));

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":3"))
                .body("stateMachineVersions[1].stateMachineVersionArn", is(arn + ":2"))
                .body("stateMachineVersions[2].stateMachineVersionArn", is(arn + ":1"));
    }

    @Test
    void listVersionsPagesNewestFirstWithMaxResultsAndNextToken() {
        String arn = stateMachineWithThreeVersions("ver-page-");

        Response first = call("ListStateMachineVersions",
                "{\"stateMachineArn\":\"" + arn + "\",\"maxResults\":2}");
        first.then().statusCode(200)
                .body("stateMachineVersions.size()", is(2))
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":3"))
                .body("stateMachineVersions[1].stateMachineVersionArn", is(arn + ":2"))
                .body("nextToken", not(emptyOrNullString()));
        String token = first.jsonPath().getString("nextToken");

        call("ListStateMachineVersions",
                "{\"stateMachineArn\":\"" + arn + "\",\"maxResults\":2,\"nextToken\":\"" + token + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersions.size()", is(1))
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":1"))
                .body("nextToken", nullValue());

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\",\"maxResults\":0}")
                .then().statusCode(200)
                .body("stateMachineVersions.size()", is(3))
                .body("nextToken", nullValue());
    }

    @Test
    void listVersionsDefaultsToOneHundredPerPageAndWalksEveryVersionNewestFirst() {
        String arn = stateMachineWithVersions("ver-page-default-", 101);

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersions.size()", is(100))
                .body("nextToken", not(emptyOrNullString()));
        Response first = call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\",\"maxResults\":0}");
        first.then().statusCode(200)
                .body("stateMachineVersions.size()", is(100))
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":101"))
                .body("stateMachineVersions[99].stateMachineVersionArn", is(arn + ":2"));

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\",\"nextToken\":\""
                + first.jsonPath().getString("nextToken") + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersions.size()", is(1))
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":1"))
                .body("nextToken", nullValue());
    }

    @Test
    void listVersionsRejectsAnOutOfRangeMaxResultsAndForeignOrMalformedTokens() {
        String arn = stateMachineWithThreeVersions("ver-page-bad-");
        String other = stateMachineWithThreeVersions("ver-page-other-");

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\",\"maxResults\":1001}")
                .then().statusCode(400).body(containsString("ValidationException"));
        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\",\"nextToken\":\"garbage\"}")
                .then().statusCode(400).body(containsString("InvalidToken"));

        String otherToken = call("ListStateMachineVersions",
                "{\"stateMachineArn\":\"" + other + "\",\"maxResults\":1}")
                .then().statusCode(200).extract().jsonPath().getString("nextToken");
        call("ListStateMachineVersions",
                "{\"stateMachineArn\":\"" + arn + "\",\"nextToken\":\"" + otherToken + "\"}")
                .then().statusCode(400).body(containsString("InvalidToken"));
    }

    private static String stateMachineWithThreeVersions(String prefix) {
        return stateMachineWithVersions(prefix, 3);
    }

    private static String stateMachineWithVersions(String prefix, int count) {
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + prefix + System.nanoTime() + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r1\",\"publish\":true}")
                .then().statusCode(200).extract().jsonPath().getString("stateMachineArn");
        for (int i = 2; i <= count; i++) {
            call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                    + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r" + i + "\",\"publish\":true}")
                    .then().statusCode(200).body("stateMachineVersionArn", is(arn + ":" + i));
        }
        return arn;
    }

    @Test
    void listVersionsForMissingStateMachineReturnsInvalidArn() {
        // AWS returns InvalidArn (not StateMachineDoesNotExist) when the state machine does not exist,
        // since StateMachineDoesNotExist is not a declared error for ListStateMachineVersions.
        String missing = "arn:aws:states:us-east-1:000000000000:stateMachine:missing-" + System.currentTimeMillis();
        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + missing + "\"}")
                .then().statusCode(400).body(containsString("InvalidArn"));
    }

    @Test
    void createWithPublishReturnsVersionArn() {
        String name = "ver-pub-" + System.currentTimeMillis();
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\","
                        + "\"publish\":true,\"versionDescription\":\"initial release\"}")
                .then().statusCode(200)
                .body("stateMachineVersionArn", not(emptyOrNullString()))
                .body("stateMachineVersionArn", containsString(":1"))
                .extract().jsonPath().getString("stateMachineArn");

        call("ListStateMachineVersions", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersions.size()", is(1))
                .body("stateMachineVersions[0].stateMachineVersionArn", is(arn + ":1"));
        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + ":1\"}")
                .then().statusCode(200)
                .body("description", is("initial release"));
    }

    @Test
    void createWithoutPublishReturnsExplicitNullVersionArn() {
        String name = "ver-unpublished-" + System.currentTimeMillis();
        Response response = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"}")
                .then().statusCode(200)
                .extract().response();

        assertTrue(response.asString().contains("\"stateMachineVersionArn\":null"));
    }

    @Test
    void createIsIdempotentForAwsContractFieldsAndIgnoresRoleAndTags() {
        String name = "ver-create-idempotent-" + System.currentTimeMillis();
        String originalRequest = "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/original\","
                + "\"tags\":[{\"key\":\"owner\",\"value\":\"original\"}],"
                + "\"publish\":true,\"versionDescription\":\"initial release\"}";
        String arn = call("CreateStateMachine", originalRequest)
                .then().statusCode(200)
                .body("stateMachineVersionArn", containsString(":1"))
                .extract().jsonPath().getString("stateMachineArn");

        call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/ignored\","
                        + "\"tags\":[{\"key\":\"owner\",\"value\":\"ignored\"}],"
                        + "\"publish\":true,\"versionDescription\":\"initial release\"}")
                .then().statusCode(200)
                .body("stateMachineArn", is(arn))
                .body("stateMachineVersionArn", is(arn + ":1"));

        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("roleArn", is("arn:aws:iam::000000000000:role/original"));
        call("ListTagsForResource", "{\"resourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("tags.size()", is(1))
                .body("tags[0].key", is("owner"))
                .body("tags[0].value", is("original"));

        call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/original\","
                        + "\"publish\":true,\"versionDescription\":\"different\"}")
                .then().statusCode(400)
                .body(containsString("StateMachineAlreadyExists"));
        call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/original\","
                        + "\"tracingConfiguration\":{\"enabled\":true},"
                        + "\"publish\":true,\"versionDescription\":\"initial release\"}")
                .then().statusCode(400)
                .body(containsString("StateMachineAlreadyExists"));
        call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/original\"}")
                .then().statusCode(400)
                .body(containsString("StateMachineAlreadyExists"));
    }

    @Test
    void publishHonorsRevisionAndDescriptionContract() {
        String name = "ver-revision-" + System.currentTimeMillis();
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"}")
                .then().statusCode(200)
                .extract().jsonPath().getString("stateMachineArn");
        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("$", not(hasKey("revisionId")));

        publish(arn, "INITIAL", "first revision")
                .then().statusCode(200)
                .body("stateMachineVersionArn", is(arn + ":1"));
        publish(arn, "INITIAL", "ignored replay")
                .then().statusCode(200)
                .body("stateMachineVersionArn", is(arn + ":1"));
        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + ":1\"}")
                .then().statusCode(200)
                .body("description", is("first revision"));

        String revision = call("UpdateStateMachine",
                "{\"stateMachineArn\":\"" + arn + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r2\"}")
                .then().statusCode(200)
                .extract().jsonPath().getString("revisionId");
        for (String stale : List.of("INITIAL", "00000000-0000-0000-0000-000000000000")) {
            publish(arn, stale, "refused")
                    .then().statusCode(409)
                    .body(containsString("ConflictException"));
        }
        publish(arn, revision, "second revision")
                .then().statusCode(200)
                .body("stateMachineVersionArn", is(arn + ":2"));
    }

    @Test
    void publishEnforcesTheQuotaOfOneThousandVersionsPerStateMachine() {
        String name = "ver-quota-" + System.currentTimeMillis();
        String arn = call("CreateStateMachine",
                "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r0\",\"publish\":true}")
                .then().statusCode(200)
                .extract().jsonPath().getString("stateMachineArn");
        for (int i = 2; i <= 1000; i++) {
            call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                    + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r" + i + "\",\"publish\":true}")
                    .then().statusCode(200);
        }

        call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersionArn", is(arn + ":1000"));
        call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/over\",\"publish\":true}")
                .then().statusCode(402)
                .body(containsString("ServiceQuotaExceededException"));
        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("roleArn", is("arn:aws:iam::000000000000:role/r1000"));
        call("UpdateStateMachine", "{\"stateMachineArn\":\"" + arn
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/unpublished\"}")
                .then().statusCode(200);
        call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(402)
                .body(containsString("ServiceQuotaExceededException"));

        call("DeleteStateMachineVersion", "{\"stateMachineVersionArn\":\"" + arn + ":1\"}")
                .then().statusCode(200);
        call("PublishStateMachineVersion", "{\"stateMachineArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("stateMachineVersionArn", is(arn + ":1001"));
    }

    @Test
    void invalidCreatePublishOptionsAndNamesAreRejectedBeforeStorage() {
        String name = "ver-invalid-publish-" + System.currentTimeMillis();
        String baseRequest = "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"";

        call("CreateStateMachine",
                baseRequest + ",\"versionDescription\":\"requires publish\"}")
                .then().statusCode(400)
                .body(containsString("ValidationException"));
        call("CreateStateMachine", baseRequest + "}")
                .then().statusCode(200)
                .body("stateMachineArn", containsString(name));

        call("CreateStateMachine",
                "{\"name\":\"invalid name\",\"definition\":\"" + DEF
                        + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r\"}")
                .then().statusCode(400)
                .body(containsString("InvalidName"));
    }
}
