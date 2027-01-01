package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SchedulerIntegrationTest {

    @Test
    @Order(44)
    void directScheduleRequestsRejectInvalidExpressionAndRoleArn() {
        String validTarget = """
                {"Arn":"arn:aws:sqs:us-east-1:000000000000:queue",
                 "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"}
                """;
        String invalidExpression = """
                {"ScheduleExpression":"cron(invalid)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},"Target":%s}
                """.formatted(validTarget);
        given().contentType("application/json").body(invalidExpression)
                .when().post("/schedules/invalid-expression")
                .then().statusCode(400).header("x-amzn-ErrorType", containsString("ValidationException"));

        String invalidRole = """
                {"ScheduleExpression":"rate(1 hour)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:sqs:us-east-1:000000000000:queue",
                           "RoleArn":"not-a-role-arn"}}
                """;
        given().contentType("application/json").body(invalidRole)
                .when().post("/schedules/invalid-role")
                .then().statusCode(400).header("x-amzn-ErrorType", containsString("ValidationException"));

        String valid = """
                {"ScheduleExpression":"rate(1 hour)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},"Target":%s}
                """.formatted(validTarget);
        given().contentType("application/json").body(valid)
                .when().post("/schedules/validation-update")
                .then().statusCode(200);
        given().contentType("application/json").body(invalidExpression)
                .when().put("/schedules/validation-update")
                .then().statusCode(400).header("x-amzn-ErrorType", containsString("ValidationException"));
        given().when().get("/schedules/validation-update")
                .then().statusCode(200).body("ScheduleExpression", equalTo("rate(1 hour)"));
    }

    @Test
    @Order(48)
    void aRoleOfAnotherAccountIsRefusedOnCreateAndUpdate() {
        String ownRole = """
                {"ScheduleExpression":"rate(1 hour)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:sqs:us-east-1:000000000000:queue",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"}}
                """;
        String otherRole = ownRole.replace("iam::000000000000", "iam::111122223333");
        given().contentType("application/json").body(otherRole)
                .when().post("/schedules/cross-account-role")
                .then().statusCode(403)
                .header("x-amzn-ErrorType", startsWith("AccessDeniedException:"))
                .body("Message", equalTo("Cross-account pass role is not allowed."));
        given().when().get("/schedules/cross-account-role").then().statusCode(404);

        given().contentType("application/json").body(ownRole)
                .when().post("/schedules/cross-account-role")
                .then().statusCode(200);
        try {
            given().contentType("application/json").body(otherRole)
                    .when().put("/schedules/cross-account-role")
                    .then().statusCode(403)
                    .header("x-amzn-ErrorType", startsWith("AccessDeniedException:"))
                    .body("Message", equalTo("Cross-account pass role is not allowed."));
            given().when().get("/schedules/cross-account-role")
                    .then().statusCode(200)
                    .body("Target.RoleArn", equalTo("arn:aws:iam::000000000000:role/scheduler-role"));
        } finally {
            given().when().delete("/schedules/cross-account-role");
        }
    }

    @Test
    @Order(50)
    void anErrorNamesItsTypeInAHeaderAndItsTextInMessage() {
        given().when().get("/schedules/no-such-schedule")
                .then().statusCode(404)
                .header("x-amzn-ErrorType",
                        equalTo("ResourceNotFoundException:http://internal.amazon.com/coral/com.amazonaws.chronos/"))
                .body(equalTo("{\"Message\":\"Schedule no-such-schedule does not exist.\"}"));

        for (String route : List.of("/schedules/no-such-schedule?groupName=no-such-group",
                "/schedules?ScheduleGroup=no-such-group")) {
            given().when().get(route)
                    .then().statusCode(404)
                    .body(equalTo("{\"Message\":\"Schedule group no-such-group does not exist.\"}"));
        }

        given().contentType("application/json").body("""
                        {"ScheduleExpression":"rate(1 hour)",
                         "FlexibleTimeWindow":{"Mode":"OFF"},
                         "Target":{"Arn":"arn:aws:sqs:us-east-1:000000000000:queue",
                                   "RoleArn":"arn:aws:iam::111122223333:role/scheduler-role"}}
                        """)
                .when().post("/schedules/error-body")
                .then().statusCode(403)
                .header("x-amzn-ErrorType",
                        equalTo("AccessDeniedException:http://internal.amazon.com/coral/com.amazon.coral.service/"))
                .body(equalTo("{\"Context\":null,\"Message\":\"Cross-account pass role is not allowed.\"}"));
    }

    @Test
    @Order(50)
    void aTagRequestWritesItsErrorTheSameWay() {
        given().urlEncodingEnabled(false)
                .when().get(tagsPath("arn:aws:scheduler:us-east-1:000000000000:schedule-group/no-such-group"))
                .then().statusCode(404)
                .header("x-amzn-ErrorType",
                        equalTo("ResourceNotFoundException:http://internal.amazon.com/coral/com.amazonaws.chronos/"))
                .body(equalTo("{\"Message\":\"Schedule group no-such-group does not exist.\"}"));

        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}")
                .when().post(tagsPath("arn:aws:scheduler:us-east-1:000000000000:schedule/default/some-schedule"))
                .then().statusCode(400)
                .header("x-amzn-ErrorType",
                        equalTo("ValidationException:http://internal.amazon.com/coral/com.amazonaws.chronos/"))
                .body("$", not(hasKey("__type")))
                .body("Message", containsString("schedule groups"));
    }

    @Test
    @Order(1)
    void createScheduleGroup() {
        given()
            .contentType("application/json")
            .body("{\"ClientToken\":\"ct-1\"}")
        .when()
            .post("/schedule-groups/my-group")
        .then()
            .statusCode(200)
            .body("ScheduleGroupArn", containsString("schedule-group/my-group"))
            .body("ScheduleGroupArn", containsString(":scheduler:"));
    }

    @Test
    @Order(2)
    void createScheduleGroupWithTags() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ClientToken": "ct-2",
                    "Tags": [
                        {"Key": "env", "Value": "test"},
                        {"Key": "team", "Value": "platform"}
                    ]
                }
                """)
        .when()
            .post("/schedule-groups/tagged-group")
        .then()
            .statusCode(200)
            .body("ScheduleGroupArn", containsString("schedule-group/tagged-group"));
    }

    @Test
    @Order(3)
    void createScheduleGroupDuplicateReturns409() {
        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/schedule-groups/my-group")
        .then()
            .statusCode(409)
            .body("Message", equalTo("Schedule group my-group already exists."));
    }

    @Test
    @Order(4)
    void createScheduleGroupReservedDefaultNameReturns400() {
        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/schedule-groups/default")
        .then()
            .statusCode(400)
            .header("x-amzn-ErrorType", startsWith("ValidationException:"))
            .body("Message", equalTo("This operation cannot be performed on schedule group default."));
    }

    @Test
    @Order(5)
    void getScheduleGroup() {
        given()
        .when()
            .get("/schedule-groups/my-group")
        .then()
            .statusCode(200)
            .body("Name", equalTo("my-group"))
            .body("State", equalTo("ACTIVE"))
            .body("Arn", containsString("schedule-group/my-group"))
            .body("CreationDate", notNullValue())
            .body("LastModificationDate", notNullValue());
    }

    @Test
    @Order(6)
    void getDefaultScheduleGroupIsAutoCreated() {
        given()
        .when()
            .get("/schedule-groups/default")
        .then()
            .statusCode(200)
            .body("Name", equalTo("default"))
            .body("State", equalTo("ACTIVE"))
            .body("$", not(hasKey("Arn")))
            .body("$", not(hasKey("CreationDate")))
            .body("$", not(hasKey("LastModificationDate")));
    }

    @Test
    @Order(7)
    void getScheduleGroupNotFoundReturns404() {
        given()
        .when()
            .get("/schedule-groups/nonexistent-group")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(8)
    void listScheduleGroupsIncludesDefault() {
        given()
        .when()
            .get("/schedule-groups")
        .then()
            .statusCode(200)
            .body("ScheduleGroups.Name", hasItem("default"))
            .body("ScheduleGroups.Name", hasItem("my-group"))
            .body("ScheduleGroups.Name", hasItem("tagged-group"))
            .body("ScheduleGroups.find { it.Name == 'default' }.Arn", endsWith(":schedule-group/default"))
            .body("ScheduleGroups.find { it.Name == 'default' }", not(hasKey("CreationDate")))
            .body("ScheduleGroups.find { it.Name == 'default' }", not(hasKey("LastModificationDate")))
            .body("ScheduleGroups.find { it.Name == 'my-group' }.CreationDate", notNullValue());
    }

    @Test
    @Order(9)
    void listScheduleGroupsWithPrefix() {
        given()
            .queryParam("NamePrefix", "tag")
        .when()
            .get("/schedule-groups")
        .then()
            .statusCode(200)
            .body("ScheduleGroups.Name", hasItem("tagged-group"))
            .body("ScheduleGroups.Name", not(hasItem("my-group")))
            .body("ScheduleGroups.Name", not(hasItem("default")));
    }

    @Test
    @Order(10)
    void deleteScheduleGroup() {
        assertEmptyObject(given().when().delete("/schedule-groups/my-group").then());

        given()
        .when()
            .get("/schedule-groups/my-group")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(11)
    void deleteDefaultScheduleGroupReturns400() {
        given()
        .when()
            .delete("/schedule-groups/default")
        .then()
            .statusCode(400)
            .body("Message", equalTo("This operation cannot be performed on schedule group default."));
    }

    @Test
    @Order(12)
    void deleteScheduleGroupNotFoundReturns404() {
        given()
        .when()
            .delete("/schedule-groups/already-gone")
        .then()
            .statusCode(404);
    }

    // ──────────────────────────── Tag tests ────────────────────────────

    private static final String TAGGED_GROUP_ARN =
            "arn:aws:scheduler:us-east-1:000000000000:schedule-group/tagged-group";

    /**
     * The modeled {@code /tags/{ResourceArn}} for an ARN, encoded as one path segment as an SDK sends it. Send it with
     * {@code urlEncodingEnabled(false)}, or it is encoded twice.
     */
    private static String tagsPath(String arn) {
        return "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static void assertEmptyObject(ValidatableResponse response) {
        response.statusCode(200)
                .header("Content-Type", containsString("application/json"))
                .body(equalTo("{}"));
    }

    @Test
    @Order(13)
    void listTagsReturnsTagsFromCreate() {
        // tagged-group was created at @Order(2) with env=test and team=platform.
        given().urlEncodingEnabled(false)
        .when()
            .get(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(200)
            .body("Tags.find { it.Key == 'env' }.Value", equalTo("test"))
            .body("Tags.find { it.Key == 'team' }.Value", equalTo("platform"));
    }

    @Test
    @Order(14)
    void tagResourceAddsTags() throws InterruptedException {
        // createScheduleGroup uses one Instant.now() for both CreationDate and
        // LastModificationDate (so they are byte-identical at creation). Sleep here so the
        // tagScheduleGroup Instant.now() below is guaranteed to be strictly later, even on
        // a system whose clock granularity collides with the test class's startup speed.
        Thread.sleep(2);

        assertEmptyObject(given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {
                    "Tags": [
                        {"Key": "owner", "Value": "Alice"},
                        {"Key": "env", "Value": "staging"}
                    ]
                }
                """)
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then());

        given().urlEncodingEnabled(false)
        .when()
            .get(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(200)
            .body("Tags.find { it.Key == 'owner' }.Value", equalTo("Alice"))
            // overwrite of existing key
            .body("Tags.find { it.Key == 'env' }.Value", equalTo("staging"))
            .body("Tags.find { it.Key == 'team' }.Value", equalTo("platform"));

        // Tag mutation must bump LastModificationDate above the initial CreationDate
        // so a regression in this AWS-visible field is caught. Parse via Jackson directly
        // because RestAssured coerces sub-second epoch doubles to Float and loses the
        // sub-second delta the test relies on.
        String body = given()
        .when()
            .get("/schedule-groups/tagged-group")
        .then()
            .statusCode(200)
            .extract().asString();
        try {
            JsonNode tree = JacksonConfig.jsonMapper().readTree(body);
            double creation = tree.get("CreationDate").asDouble();
            double lastMod = tree.get("LastModificationDate").asDouble();
            assertThat(lastMod, greaterThan(creation));
        } catch (Exception e) {
            throw new AssertionError("Failed to parse schedule-group response: " + body, e);
        }
    }

    @Test
    @Order(15)
    void untagResourceRemovesKeys() {
        assertEmptyObject(given().urlEncodingEnabled(false)
            .queryParam("TagKeys", "owner")
            .queryParam("TagKeys", "env")
        .when()
            .delete(tagsPath(TAGGED_GROUP_ARN))
        .then());

        given().urlEncodingEnabled(false)
        .when()
            .get(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(200)
            .body("Tags.find { it.Key == 'owner' }", nullValue())
            .body("Tags.find { it.Key == 'env' }", nullValue())
            .body("Tags.find { it.Key == 'team' }.Value", equalTo("platform"));
    }

    @Test
    @Order(16)
    void taggingOnARouteSchedulerDoesNotHaveIsRefusedAndTagsNothing() {
        // AWS serves Scheduler's tagging on /tags/{ResourceArn} alone: the bare /tags the shared controller serves
        // other services on, and a path whose ARN's slash is not encoded, are no route of Scheduler's.
        given()
            .contentType("application/json")
            .body("{\"resourceArn\":\"" + TAGGED_GROUP_ARN + "\",\"tags\":[{\"key\":\"refused\",\"value\":\"x\"}]}")
        .when()
            .post("/tags")
        .then()
            .statusCode(400)
            .body(containsString("Invalid resource ARN"));
        given()
            .contentType("application/json")
            .body("{\"Tags\":[{\"Key\":\"refused\",\"Value\":\"x\"}]}")
        .when()
            .post("/tags/" + TAGGED_GROUP_ARN)
        .then()
            .statusCode(400)
            .body(containsString("Invalid resource ARN"));
        given()
            .queryParam("resourceArn", TAGGED_GROUP_ARN)
        .when()
            .get("/tags")
        .then()
            .statusCode(400);

        given().urlEncodingEnabled(false)
        .when()
            .get(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(200)
            .body("Tags.find { it.Key == 'refused' }", nullValue());
    }

    @Test
    @Order(16)
    void tagResourceOnMissingGroupReturns404() {
        String arn = "arn:aws:scheduler:us-east-1:000000000000:schedule-group/no-such-group";
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {"Tags": [{"Key": "k", "Value": "v"}]}
                """)
        .when()
            .post(tagsPath(arn))
        .then()
            .statusCode(404);
    }

    @Test
    @Order(16)
    void tagResourceWithEmptyBodyReturns400() {
        // Null/blank request body must surface as the structured AWS validation error
        // ("Value null at 'Tags' ...") rather than leaking a Jackson parser message.
        given().urlEncodingEnabled(false)
            .contentType("application/json")
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(16)
    void tagResourceWithNonObjectBodyReturns400() {
        // A syntactically valid JSON array at the root must be rejected as a wire-shape
        // error, not silently treated as "missing 'Tags'".
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("[1,2,3]")
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(17)
    void tagResourceOnScheduleArnReturns400() {
        // AWS only allows tagging schedule groups, not individual schedules.
        String arn = "arn:aws:scheduler:us-east-1:000000000000:schedule/default/some-schedule";
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {"Tags": [{"Key": "k", "Value": "v"}]}
                """)
        .when()
            .post(tagsPath(arn))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(18)
    void tagResourceWithoutTagsReturns400() {
        // AWS spec: Tags is required on TagResource. Empty body must surface as
        // ValidationException rather than silently succeed.
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("{}")
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(19)
    void untagResourceWithoutTagKeysReturns400() {
        // AWS spec: TagKeys is required on UntagResource.
        given().urlEncodingEnabled(false)
        .when()
            .delete(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    // ──────────────────────────── Schedule tests ────────────────────────────

    @Test
    @Order(20)
    void createSchedule() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:my-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role"
                    }
                }
                """)
        .when()
            .post("/schedules/my-schedule")
        .then()
            .statusCode(200)
            .body("ScheduleArn", containsString("schedule/default/my-schedule"));
    }

    @Test
    @Order(20)
    void createScheduleWithSqsParametersRoundTrips() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:sqs:us-east-1:000000000000:my-queue.fifo",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "SqsParameters": {"MessageGroupId": "group-1"}
                    }
                }
                """)
        .when()
            .post("/schedules/fifo-schedule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/schedules/fifo-schedule")
        .then()
            .statusCode(200)
            .body("Target.SqsParameters.MessageGroupId", equalTo("group-1"));
    }

    @Test
    @Order(20)
    void createScheduleWithKinesisParametersRoundTrips() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:kinesis:us-east-1:000000000000:stream/orders",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "KinesisParameters":%s}}
                """;
        given().contentType("application/json").body(body.formatted("{\"PartitionKey\":\"order-1\"}"))
                .when().post("/schedules/kinesis-schedule")
                .then().statusCode(200);
        try {
            given().when().get("/schedules/kinesis-schedule")
                    .then().statusCode(200)
                    .body("Target.KinesisParameters", equalTo(Map.of("PartitionKey", "order-1")));
        } finally {
            given().when().delete("/schedules/kinesis-schedule").then().statusCode(200);
        }

        given().contentType("application/json").body(body.formatted("{}"))
                .when().post("/schedules/kinesis-schedule")
                .then().statusCode(400)
                .header("x-amzn-ErrorType", containsString("ValidationException"))
                .body("Message", equalTo("1 validation error detected: Value null at "
                        + "'target.kinesisParameters.partitionKey' failed to satisfy constraint: Member must not be null"));
        given().when().get("/schedules/kinesis-schedule").then().statusCode(404);
    }

    @Test
    @Order(39)
    void createScheduleWithEventBridgeParametersRoundTrips() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"DetailType": "schedule.completed", "Source": "my.app"}
                    }
                }
                """)
        .when()
            .post("/schedules/eb-schedule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/schedules/eb-schedule")
        .then()
            .statusCode(200)
            .body("Target.EventBridgeParameters.DetailType", equalTo("schedule.completed"))
            .body("Target.EventBridgeParameters.Source", equalTo("my.app"));
    }

    @Test
    @Order(40)
    void createScheduleWithOnlyDetailTypeOrSourceReturns400() {
        // AWS spec: EventBridgeParameters requires BOTH DetailType and Source.
        // Providing only one must surface as ValidationException.
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"DetailType": "schedule.completed"}
                    }
                }
                """)
        .when()
            .post("/schedules/eb-only-detailtype")
        .then()
            .statusCode(400);

        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"Source": "my.app"}
                    }
                }
                """)
        .when()
            .post("/schedules/eb-only-source")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(41)
    void createScheduleWithOversizedDetailTypeOrSourceReturns400() {
        // AWS spec: DetailType max 128 chars, Source max 256 chars.
        String longDetailType = "d".repeat(129);
        String longSource = "s".repeat(257);

        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"DetailType": "%s", "Source": "my.app"}
                    }
                }
                """.formatted(longDetailType))
        .when()
            .post("/schedules/eb-long-detailtype")
        .then()
            .statusCode(400);

        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"DetailType": "schedule.completed", "Source": "%s"}
                    }
                }
                """.formatted(longSource))
        .when()
            .post("/schedules/eb-long-source")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(42)
    void createScheduleWithReservedSourcePrefixReturns400() {
        // AWS spec: Source cannot start with the reserved "aws." or "aws:" prefix.
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EventBridgeParameters": {"DetailType": "schedule.completed", "Source": "aws.myservice"}
                    }
                }
                """)
        .when()
            .post("/schedules/eb-reserved-source")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(43)
    void createScheduleWithNonJsonInputForLambdaTargetReturns400() {
        // Target.Input in the Scheduler API reference: templated Lambda, Step Functions and
        // EventBridge targets require well-formed JSON.
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:my-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "Input": "not json"
                    }
                }
                """)
        .when()
            .post("/schedules/lambda-text-input")
        .then()
            .statusCode(400)
            .header("x-amzn-ErrorType", containsString("ValidationException"));
    }

    @Test
    @Order(21)
    void createScheduleWithEcsParametersRoundTrips() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 day)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "State": "DISABLED",
                    "Target": {
                        "Arn": "arn:aws:ecs:us-east-1:000000000000:cluster/proof",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EcsParameters": {
                            "CapacityProviderStrategy": [{"capacityProvider": "FARGATE", "weight": 1, "base": 0}],
                            "EnableECSManagedTags": true,
                            "EnableExecuteCommand": true,
                            "Group": "batch-group",
                            "TaskDefinitionArn": "arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                            "LaunchType": "FARGATE",
                            "PlacementConstraints": [{"type": "distinctInstance"}],
                            "PlacementStrategy": [{"type": "spread", "field": "attribute:ecs.availability-zone"}],
                            "TaskCount": 1,
                            "PlatformVersion": "1.4.0",
                            "PropagateTags": "TASK_DEFINITION",
                            "ReferenceId": "ref-123",
                            "Tags": [{"key": "env", "value": "test"}],
                            "NetworkConfiguration": {
                                "awsvpcConfiguration": {
                                    "Subnets": ["subnet-a"],
                                    "SecurityGroups": ["sg-a"],
                                    "AssignPublicIp": "DISABLED"
                                }
                            }
                        }
                    }
                }
                """)
        .when()
            .post("/schedules/ecs-schedule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/schedules/ecs-schedule")
        .then()
            .statusCode(200)
            .body("State", equalTo("DISABLED"))
            .body("Target.EcsParameters.CapacityProviderStrategy[0].capacityProvider", equalTo("FARGATE"))
            .body("Target.EcsParameters.CapacityProviderStrategy[0].weight", equalTo(1))
            .body("Target.EcsParameters.EnableECSManagedTags", equalTo(true))
            .body("Target.EcsParameters.EnableExecuteCommand", equalTo(true))
            .body("Target.EcsParameters.Group", equalTo("batch-group"))
            .body("Target.EcsParameters.TaskDefinitionArn", equalTo("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1"))
            .body("Target.EcsParameters.LaunchType", equalTo("FARGATE"))
            .body("Target.EcsParameters.PlacementConstraints[0].type", equalTo("distinctInstance"))
            .body("Target.EcsParameters.PlacementStrategy[0].type", equalTo("spread"))
            .body("Target.EcsParameters.TaskCount", equalTo(1))
            .body("Target.EcsParameters.PlatformVersion", equalTo("1.4.0"))
            .body("Target.EcsParameters.PropagateTags", equalTo("TASK_DEFINITION"))
            .body("Target.EcsParameters.ReferenceId", equalTo("ref-123"))
            .body("Target.EcsParameters.Tags[0].key", equalTo("env"))
            .body("Target.EcsParameters.NetworkConfiguration.awsvpcConfiguration.Subnets", contains("subnet-a"))
            .body("Target.EcsParameters.NetworkConfiguration.awsvpcConfiguration.SecurityGroups", contains("sg-a"))
            .body("Target.EcsParameters.NetworkConfiguration.awsvpcConfiguration.AssignPublicIp", equalTo("DISABLED"));

        given()
        .when()
            .delete("/schedules/ecs-schedule")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(22)
    void createScheduleInGroup() {
        // First create the group
        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/schedule-groups/sched-test-group")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                {
                    "GroupName": "sched-test-group",
                    "ScheduleExpression": "rate(5 minutes)",
                    "FlexibleTimeWindow": {"Mode": "FLEXIBLE", "MaximumWindowInMinutes": 10},
                    "Target": {
                        "Arn": "arn:aws:sqs:us-east-1:000000000000:my-queue",
                        "RoleArn": "arn:aws:iam::000000000000:role/r",
                        "Input": "hello"
                    },
                    "Description": "test schedule",
                    "State": "DISABLED"
                }
                """)
        .when()
            .post("/schedules/grouped-schedule")
        .then()
            .statusCode(200)
            .body("ScheduleArn", containsString("schedule/sched-test-group/grouped-schedule"));
    }

    @Test
    @Order(23)
    void createScheduleDuplicateReturns409() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {"Arn": "arn:aws:sqs:us-east-1:000000000000:queue", "RoleArn": "arn:aws:iam::000000000000:role/r"}
                }
                """)
        .when()
            .post("/schedules/my-schedule")
        .then()
            .statusCode(409)
            .body("Message", equalTo("Schedule my-schedule already exists."));
    }

    @Test
    @Order(24)
    void getSchedule() {
        given()
        .when()
            .get("/schedules/my-schedule")
        .then()
            .statusCode(200)
            .body("Name", equalTo("my-schedule"))
            .body("GroupName", equalTo("default"))
            .body("State", equalTo("ENABLED"))
            .body("ScheduleExpression", equalTo("rate(1 hour)"))
            .body("FlexibleTimeWindow.Mode", equalTo("OFF"))
            .body("Target.Arn", containsString("function:my-func"))
            .body("Target.RoleArn", containsString("role/scheduler-role"))
            .body("CreationDate", notNullValue())
            .body("LastModificationDate", notNullValue());
    }

    @Test
    @Order(25)
    void getScheduleInGroup() {
        given()
            .queryParam("groupName", "sched-test-group")
        .when()
            .get("/schedules/grouped-schedule")
        .then()
            .statusCode(200)
            .body("Name", equalTo("grouped-schedule"))
            .body("GroupName", equalTo("sched-test-group"))
            .body("State", equalTo("DISABLED"))
            .body("Description", equalTo("test schedule"));
    }

    @Test
    @Order(26)
    void getScheduleNotFoundReturns404() {
        given()
        .when()
            .get("/schedules/nonexistent-schedule")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(27)
    void listSchedules() {
        given()
        .when()
            .get("/schedules")
        .then()
            .statusCode(200)
            .body("Schedules.Name", hasItem("my-schedule"))
            .body("Schedules.Name", hasItem("grouped-schedule"));
    }

    @Test
    @Order(28)
    void listSchedulesInGroup() {
        given()
            .queryParam("ScheduleGroup", "sched-test-group")
        .when()
            .get("/schedules")
        .then()
            .statusCode(200)
            .body("Schedules.Name", hasItem("grouped-schedule"))
            .body("Schedules.Name", not(hasItem("my-schedule")));
    }

    @Test
    @Order(29)
    void createScheduleWithDeadLetterConfig() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(10 minutes)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:dlc-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/r",
                        "DeadLetterConfig": {
                            "Arn": "arn:aws:sqs:us-east-1:000000000000:my-dlq"
                        }
                    }
                }
                """)
        .when()
            .post("/schedules/dlc-schedule")
        .then()
            .statusCode(200)
            .body("ScheduleArn", containsString("schedule/default/dlc-schedule"));

        // Verify DeadLetterConfig is returned on get
        given()
        .when()
            .get("/schedules/dlc-schedule")
        .then()
            .statusCode(200)
            .body("Target.DeadLetterConfig.Arn", equalTo("arn:aws:sqs:us-east-1:000000000000:my-dlq"));

        // Cleanup
        given()
        .when()
            .delete("/schedules/dlc-schedule")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(30)
    void createScheduleWithRetryPolicy() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(10 minutes)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:rp-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/r",
                        "RetryPolicy": {
                            "MaximumEventAgeInSeconds": 3600,
                            "MaximumRetryAttempts": 5
                        }
                    }
                }
                """)
        .when()
            .post("/schedules/rp-schedule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/schedules/rp-schedule")
        .then()
            .statusCode(200)
            .body("Target.RetryPolicy.MaximumEventAgeInSeconds", equalTo(3600))
            .body("Target.RetryPolicy.MaximumRetryAttempts", equalTo(5));

        // Cleanup
        given()
        .when()
            .delete("/schedules/rp-schedule")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(51)
    void getScheduleFillsTheMembersARequestLeftOut() {
        String request = """
                {
                    "ScheduleExpression": "rate(10 minutes)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:sqs:us-east-1:000000000000:defaults-queue",
                        "RoleArn": "arn:aws:iam::000000000000:role/r"%s
                    }
                }
                """;
        try {
            given()
                .contentType("application/json")
                .body(request.formatted(", \"RetryPolicy\": {\"MaximumRetryAttempts\": 0}"))
            .when()
                .post("/schedules/defaults-schedule")
            .then()
                .statusCode(200);

            given()
            .when()
                .get("/schedules/defaults-schedule")
            .then()
                .statusCode(200)
                .body("ScheduleExpressionTimezone", equalTo("UTC"))
                .body("ActionAfterCompletion", equalTo("NONE"))
                .body("Target.RetryPolicy.MaximumEventAgeInSeconds", equalTo(86400))
                .body("Target.RetryPolicy.MaximumRetryAttempts", equalTo(0));

            given()
                .contentType("application/json")
                .body(request.formatted(""))
            .when()
                .put("/schedules/defaults-schedule")
            .then()
                .statusCode(200);

            given()
            .when()
                .get("/schedules/defaults-schedule")
            .then()
                .statusCode(200)
                .body("Target.RetryPolicy.MaximumEventAgeInSeconds", equalTo(86400))
                .body("Target.RetryPolicy.MaximumRetryAttempts", equalTo(185));
        } finally {
            given()
            .when()
                .delete("/schedules/defaults-schedule");
        }
    }

    @Test
    @Order(52)
    void datesAreWrittenToTheMillisecond() {
        try {
            long before = Instant.now().toEpochMilli();
            given()
                .contentType("application/json")
                .body("""
                    {
                        "ScheduleExpression": "rate(1 hour)",
                        "FlexibleTimeWindow": {"Mode": "OFF"},
                        "Target": {
                            "Arn": "arn:aws:sqs:us-east-1:000000000000:millis-queue",
                            "RoleArn": "arn:aws:iam::000000000000:role/r"
                        }
                    }
                    """)
            .when()
                .post("/schedules/millis-schedule")
            .then()
                .statusCode(200);
            long after = Instant.now().toEpochMilli();

            String body = given()
            .when()
                .get("/schedules/millis-schedule")
            .then()
                .statusCode(200)
                .body(matchesPattern(".*\"CreationDate\":1\\.\\d{1,12}E9[,}].*"))
                .body(matchesPattern(".*\"LastModificationDate\":1\\.\\d{1,12}E9[,}].*"))
                .extract().asString();
            // A date cut to the second would fall before the request.
            long created = Math.round(JacksonConfig.jsonMapper().readTree(body).get("CreationDate").asDouble() * 1000);
            assertThat(created, allOf(greaterThanOrEqualTo(before), lessThanOrEqualTo(after)));
        } finally {
            given()
            .when()
                .delete("/schedules/millis-schedule");
        }
    }

    @Test
    @Order(31)
    void createScheduleWithStartAndEndDate() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:dated-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/r"
                    },
                    "StartDate": 1780329600.0,
                    "EndDate": 1798761599.0
                }
                """)
        .when()
            .post("/schedules/dated-schedule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/schedules/dated-schedule")
        .then()
            .statusCode(200)
            .body("StartDate", notNullValue())
            .body("EndDate", notNullValue());

        // Cleanup
        given()
        .when()
            .delete("/schedules/dated-schedule")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(32)
    void updateSchedule() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(30 minutes)",
                    "FlexibleTimeWindow": {"Mode": "FLEXIBLE", "MaximumWindowInMinutes": 5},
                    "Target": {
                        "Arn": "arn:aws:lambda:us-east-1:000000000000:function:updated-func",
                        "RoleArn": "arn:aws:iam::000000000000:role/updated-role"
                    },
                    "State": "DISABLED",
                    "Description": "updated description"
                }
                """)
        .when()
            .put("/schedules/my-schedule")
        .then()
            .statusCode(200)
            .body("ScheduleArn", containsString("schedule/default/my-schedule"));

        // Verify the update
        given()
        .when()
            .get("/schedules/my-schedule")
        .then()
            .statusCode(200)
            .body("ScheduleExpression", equalTo("rate(30 minutes)"))
            .body("State", equalTo("DISABLED"))
            .body("Description", equalTo("updated description"))
            .body("FlexibleTimeWindow.Mode", equalTo("FLEXIBLE"))
            .body("FlexibleTimeWindow.MaximumWindowInMinutes", equalTo(5));
    }

    @Test
    @Order(33)
    void updateScheduleNotFoundReturns404() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {"Arn": "arn:aws:sqs:us-east-1:000000000000:queue", "RoleArn": "arn:aws:iam::000000000000:role/r"}
                }
                """)
        .when()
            .put("/schedules/nonexistent-schedule")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(34)
    void deleteSchedule() {
        assertEmptyObject(given().when().delete("/schedules/my-schedule").then());

        given()
        .when()
            .get("/schedules/my-schedule")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(35)
    void deleteScheduleNotFoundReturns404() {
        given()
        .when()
            .delete("/schedules/already-gone-schedule")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(36)
    void deleteScheduleInGroup() {
        given()
            .queryParam("groupName", "sched-test-group")
        .when()
            .delete("/schedules/grouped-schedule")
        .then()
            .statusCode(200);

        given()
            .queryParam("groupName", "sched-test-group")
        .when()
            .get("/schedules/grouped-schedule")
        .then()
            .statusCode(404);
    }

    // ──────────────────────────── Tag validation tests ────────────────────────────

    @Test
    @Order(37)
    void tagResourceEntryMissingKeyOrValueReturns400() {
        // AWS Tag shape requires both Key and Value; entries with either missing
        // must surface as ValidationException, not be silently dropped.
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {"Tags": [{"Key": "k"}]}
                """)
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(37)
    void tagResourceTagsWrongTypeReturns400() {
        // Tags must be a list. An object or string in its place is a wire-format
        // error, not a missing value, so the message should differ from "Value null".
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {"Tags": "not-a-list"}
                """)
        .when()
            .post(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(400);
    }

    @Test
    @Order(38)
    void tagResourceWithPutMethodReturns405() {
        // AWS Scheduler only defines POST for TagResource. PUT is not in the spec
        // and must be rejected so floci does not expose a non-AWS mutation route.
        given().urlEncodingEnabled(false)
            .contentType("application/json")
            .body("""
                {"Tags": [{"Key": "k", "Value": "v"}]}
                """)
        .when()
            .put(tagsPath(TAGGED_GROUP_ARN))
        .then()
            .statusCode(405);
    }

    @Test
    @Order(39)
    void createScheduleWithMalformedEcsParameterListsReturns400() {
        // CapacityProviderStrategy is a list of objects and Subnets a list of strings. An element of
        // the wrong shape is a malformed body, which AWS answers with 400 SerializationException
        // rather than with a server error.
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:ecs:us-east-1:000000000000:cluster/batch",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EcsParameters": {
                            "TaskDefinitionArn": "arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                            "CapacityProviderStrategy": ["FARGATE"]
                        }
                    }
                }
                """)
        .when()
            .post("/schedules/ecs-scalar-capacity-provider")
        .then()
            .statusCode(400);

        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {
                        "Arn": "arn:aws:ecs:us-east-1:000000000000:cluster/batch",
                        "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                        "EcsParameters": {
                            "TaskDefinitionArn": "arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                            "NetworkConfiguration": {
                                "awsvpcConfiguration": {"Subnets": [{"Id": "subnet-a"}]}
                            }
                        }
                    }
                }
                """)
        .when()
            .post("/schedules/ecs-object-subnet")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(40)
    void createScheduleWithAScalarSubnetReturnsSerializationException() {
        // Jackson converts a number or a boolean to a String rather than refusing it, so a
        // scalar element reaches the store unless the conversion is checked before it runs.
        // AWS answers 400 SerializationException, measured through the Scheduler API.
        for (String element : new String[]{"123", "true"}) {
            given()
                .contentType("application/json")
                .body("""
                    {
                        "ScheduleExpression": "rate(1 hour)",
                        "FlexibleTimeWindow": {"Mode": "OFF"},
                        "Target": {
                            "Arn": "arn:aws:ecs:us-east-1:000000000000:cluster/batch",
                            "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                            "EcsParameters": {
                                "TaskDefinitionArn": "arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                                "NetworkConfiguration": {
                                    "awsvpcConfiguration": {"Subnets": [%s]}
                                }
                            }
                        }
                    }
                    """.formatted(element))
            .when()
                .post("/schedules/ecs-scalar-subnet-" + element)
            .then()
                .statusCode(400)
                .header("x-amzn-ErrorType", containsString("SerializationException"));
        }
    }

    @Test
    @Order(41)
    void createScheduleWithANonListEcsParameterReturnsSerializationException() {
        // Every EcsParameters list field answers 400 SerializationException "Expected list or null"
        // on AWS when it holds a scalar, measured through the Scheduler API for all six.
        record ListField(String path, String body) { }
        List<ListField> fields = List.of(
                new ListField("CapacityProviderStrategy", "\"CapacityProviderStrategy\": \"FARGATE\""),
                new ListField("PlacementConstraints", "\"PlacementConstraints\": \"distinctInstance\""),
                new ListField("PlacementStrategy", "\"PlacementStrategy\": \"spread\""),
                new ListField("Tags", "\"Tags\": \"owner\""),
                new ListField("Subnets",
                        "\"NetworkConfiguration\": {\"awsvpcConfiguration\": {\"Subnets\": \"subnet-a\"}}"),
                new ListField("SecurityGroups",
                        "\"NetworkConfiguration\": {\"awsvpcConfiguration\": {\"SecurityGroups\": \"sg-a\"}}"));

        for (ListField field : fields) {
            given()
                .contentType("application/json")
                .body("""
                    {
                        "ScheduleExpression": "rate(1 hour)",
                        "FlexibleTimeWindow": {"Mode": "OFF"},
                        "Target": {
                            "Arn": "arn:aws:ecs:us-east-1:000000000000:cluster/batch",
                            "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
                            "EcsParameters": {
                                "TaskDefinitionArn": "arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                                %s
                            }
                        }
                    }
                    """.formatted(field.body()))
            .when()
                .post("/schedules/ecs-non-list-" + field.path())
            .then()
                .statusCode(400)
                .header("x-amzn-ErrorType", containsString("SerializationException"));
        }
    }

    @Test
    @Order(45)
    void listScheduleGroupsPagesWithMaxResultsAndNextToken() {
        for (String name : List.of("paging-group-a", "paging-group-b")) {
            given().contentType("application/json").body("{}")
                    .when().post("/schedule-groups/" + name)
                    .then().statusCode(200);
        }

        String token = given().queryParam("NamePrefix", "paging-group-").queryParam("MaxResults", 1)
                .when().get("/schedule-groups")
                .then().statusCode(200)
                .body("ScheduleGroups.Name", contains("paging-group-a"))
                .body("NextToken", notNullValue())
                .extract().path("NextToken");

        given().queryParam("NamePrefix", "paging-group-").queryParam("MaxResults", 1)
                .queryParam("NextToken", token)
                .when().get("/schedule-groups")
                .then().statusCode(200)
                .body("ScheduleGroups.Name", contains("paging-group-b"))
                .body("$", not(hasKey("NextToken")));
    }

    @Test
    @Order(46)
    void listSchedulesPagesWithMaxResultsAndNextToken() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "GroupName":"paging-group-a",
                 "Target":{"Arn":"arn:aws:sqs:us-east-1:000000000000:queue",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"}}
                """;
        for (String name : List.of("paging-1", "paging-2")) {
            given().contentType("application/json").body(body)
                    .when().post("/schedules/" + name)
                    .then().statusCode(200);
        }

        String token = given().queryParam("ScheduleGroup", "paging-group-a").queryParam("MaxResults", 1)
                .when().get("/schedules")
                .then().statusCode(200)
                .body("Schedules.Name", contains("paging-1"))
                .body("NextToken", notNullValue())
                .extract().path("NextToken");

        given().queryParam("ScheduleGroup", "paging-group-a").queryParam("MaxResults", 1)
                .queryParam("NextToken", token)
                .when().get("/schedules")
                .then().statusCode(200)
                .body("Schedules.Name", contains("paging-2"))
                .body("$", not(hasKey("NextToken")));
    }

    @Test
    @Order(47)
    void listOperationsRejectInvalidMaxResultsAndNextToken() {
        for (String path : List.of("/schedule-groups", "/schedules")) {
            for (String maxResults : List.of("0", "101", "abc")) {
                given().queryParam("MaxResults", maxResults)
                        .when().get(path)
                        .then().statusCode(400)
                        .header("x-amzn-ErrorType", containsString("ValidationException"));
            }
            for (String nextToken : List.of("bogus-token", "")) {
                given().queryParam("NextToken", nextToken)
                        .when().get(path)
                        .then().statusCode(400)
                        .header("x-amzn-ErrorType", containsString("ValidationException"));
            }
        }
    }

    @Test
    @Order(62)
    void aUniversalTargetWithAnUnknownMemberIsRefusedOnCreateAndUpdate() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:scheduler:::aws-sdk:dynamodb:deleteTable",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "Input":"{\\"TableName\\":\\"t\\"%s}"}}
                """;
        String unknown = body.formatted(",\\\"Bogus\\\":1");
        String refusal = "Invalid RequestJson provided. Reason The field 'Bogus' is not supported by api 'deleteTable' "
                + "for the service 'aws-sdk:dynamodb'.";
        try {
            given().contentType("application/json").body(unknown)
                    .when().post("/schedules/unknown-member")
                    .then().statusCode(400)
                    .header("x-amzn-ErrorType", containsString("ValidationException"))
                    .body("Message", equalTo(refusal));
            given().contentType("application/json").body(body.formatted(""))
                    .when().post("/schedules/unknown-member")
                    .then().statusCode(200);
            given().contentType("application/json").body(unknown)
                    .when().put("/schedules/unknown-member")
                    .then().statusCode(400)
                    .body("Message", equalTo(refusal));
        } finally {
            given().when().delete("/schedules/unknown-member");
        }
    }

    @Test
    @Order(49)
    void aUniversalTargetThatStartsASynchronousExecutionIsRefused() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)",
                 "FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:scheduler:::aws-sdk:sfn:%s",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "Input":"{\\"StateMachineArn\\":\\"arn:aws:states:us-east-1:000000000000:stateMachine:m\\"}"}}
                """;
        try {
            given().contentType("application/json").body(body.formatted("startSyncExecution"))
                    .when().post("/schedules/sync-execution")
                    .then().statusCode(400)
                    .header("x-amzn-ErrorType", containsString("ValidationException"))
                    .body("Message", equalTo(
                            "Invalid RequestJson provided. Reason StartSyncExecution API is not supported."));
            given().when().get("/schedules/sync-execution").then().statusCode(404);

            given().contentType("application/json").body(body.formatted("startExecution"))
                    .when().post("/schedules/sync-execution")
                    .then().statusCode(200);
            given().contentType("application/json").body(body.formatted("startSyncExecution"))
                    .when().put("/schedules/sync-execution")
                    .then().statusCode(400)
                    .body("Message", equalTo(
                            "Invalid RequestJson provided. Reason StartSyncExecution API is not supported."));
            given().when().get("/schedules/sync-execution")
                    .then().statusCode(200)
                    .body("Target.Arn", equalTo("arn:aws:scheduler:::aws-sdk:sfn:startExecution"));
        } finally {
            given().when().delete("/schedules/sync-execution");
        }
    }

    @Test
    @Order(53)
    void createScheduleWithATargetOfAnotherRegionReturns400() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ScheduleExpression": "rate(1 hour)",
                    "FlexibleTimeWindow": {"Mode": "OFF"},
                    "Target": {"Arn": "arn:aws:sqs:eu-west-1:000000000000:queue",
                               "RoleArn": "arn:aws:iam::000000000000:role/r"}
                }
                """)
        .when()
            .post("/schedules/other-region-target")
        .then()
            .statusCode(400)
            .header("x-amzn-ErrorType", containsString("ValidationException"))
            .body("Message", equalTo("The target ARN provided does not match the current region us-east-1."));
    }

    @Test
    @Order(54)
    void createScheduleWithEventBridgeV2ParametersRoundTrips() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:events:us-east-1:000000000000:event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"%s}}
                """;
        try {
            given().contentType("application/json").body(body.formatted(
                            ",\"EventBridgePutEventsV2Parameters\":{\"DetailType\":\"run\",\"Source\":\"my.app\"}"))
                    .when().post("/schedules/v2-bus").then().statusCode(200);
            given().when().get("/schedules/v2-bus").then().statusCode(200)
                    .body("Target.EventBridgePutEventsV2Parameters", equalTo(Map.of("DetailType", "run", "Source", "my.app")))
                    .body("Target.EventBridgePutRawEventsParameters", nullValue());

            given().contentType("application/json").body(body.formatted(
                            ",\"Input\":\"{}\",\"EventBridgePutRawEventsParameters\":{\"Metadata\":{\"app\":\"shop\"}}"))
                    .when().put("/schedules/v2-bus").then().statusCode(200);
            given().when().get("/schedules/v2-bus").then().statusCode(200)
                    .body("Target.EventBridgePutRawEventsParameters.Metadata", equalTo(Map.of("app", "shop")))
                    .body("Target.EventBridgePutEventsV2Parameters", nullValue());

            given().contentType("application/json").body(body.formatted(
                            ",\"Input\":\"{}\",\"EventBridgePutRawEventsParameters\":{}"))
                    .when().put("/schedules/v2-bus").then().statusCode(200);
            given().when().get("/schedules/v2-bus").then().statusCode(200)
                    .body("Target.EventBridgePutRawEventsParameters.Metadata", equalTo(Map.of()));
        } finally {
            given().when().delete("/schedules/v2-bus");
        }
    }

    @ParameterizedTest
    @Order(55)
    @CsvSource(delimiter = '|', value = {
            "'' | Parameters not valid due to the following reason: Parameters EventBridgePutEventsV2Parameters or "
                    + "EventBridgePutRawEventsParameters must be specified.",
            "',\"EventBridgePutRawEventsParameters\":{}' | Parameters not valid due to the following reason: "
                    + "Parameters Input must be specified.",
            "',\"EventBridgePutRawEventsParameters\":{},\"EventBridgePutEventsV2Parameters\":{\"DetailType\":\"d\","
                    + "\"Source\":\"s\"}' | Exactly one set of target API parameters should be provided. 2 targets were "
                    + "provided.",
            "',\"EventBridgePutEventsV2Parameters\":{\"DetailType\":\"d\"}' | 1 validation error detected: Value null at "
                    + "'target.eventBridgePutEventsV2Parameters.source' failed to satisfy constraint: Member must not "
                    + "be null",
            "',\"EventBridgePutEventsV2Parameters\":{\"Source\":\"s\"}' | 1 validation error detected: Value null at "
                    + "'target.eventBridgePutEventsV2Parameters.detailType' failed to satisfy constraint: Member must "
                    + "not be null",
            "',\"Input\":\"{}\",\"EventBridgePutRawEventsParameters\":{\"Metadata\":{\"app\":\"\"}}' | 1 validation "
                    + "error detected: Value '{app=}' at 'target.eventBridgePutRawEventsParameters.metadata' failed to "
                    + "satisfy constraint: Map value must satisfy constraint: [Member must have length greater than or "
                    + "equal to 1]"})
    void createScheduleForAnEventBridgeV2BusWithoutWhatItNeedsReturns400(String parameters, String message) {
        given().contentType("application/json").body("""
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:events:us-east-1:000000000000:event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"%s}}
                """.formatted(parameters))
                .when().post("/schedules/v2-bus-missing").then().statusCode(400)
                .header("x-amzn-ErrorType", containsString("ValidationException"))
                .body("Message", equalTo(message));
        given().when().get("/schedules/v2-bus-missing").then().statusCode(404);
    }

    @Test
    @Order(56)
    void createScheduleWithSageMakerPipelineParametersRoundTrips() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:sagemaker:us-east-1:000000000000:pipeline/p",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role"%s}}
                """;
        try {
            given().contentType("application/json").body(body.formatted(""))
                    .when().post("/schedules/pipeline").then().statusCode(400)
                    .body("Message", equalTo("Parameters not valid due to the following reason: Parameters "
                            + "SageMakerPipelineParameters must be specified."));
            given().contentType("application/json").body(body.formatted(",\"SageMakerPipelineParameters\":"
                            + "{\"PipelineParameterList\":[{\"Name\":\"day\",\"Value\":\"mon\"}]}"))
                    .when().post("/schedules/pipeline").then().statusCode(200);
            given().when().get("/schedules/pipeline").then().statusCode(200)
                    .body("Target.SageMakerPipelineParameters",
                            equalTo(Map.of("PipelineParameterList", List.of(Map.of("Name", "day", "Value", "mon")))));

            for (String none : List.of("{}", "{\"PipelineParameterList\":[]}", "{\"PipelineParameterList\":null}")) {
                given().contentType("application/json").body(body.formatted(",\"SageMakerPipelineParameters\":" + none))
                        .when().put("/schedules/pipeline").then().statusCode(200);
                given().when().get("/schedules/pipeline").then().statusCode(200)
                        .body("Target.SageMakerPipelineParameters", equalTo(Map.of("PipelineParameterList", List.of())));
            }
        } finally {
            given().when().delete("/schedules/pipeline");
        }
    }

    @Test
    @Order(57)
    void createScheduleWithParametersOfAnotherTargetReturns400() {
        given().contentType("application/json").body("""
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:sqs:us-east-1:000000000000:q",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "SqsParameters":null,"SageMakerPipelineParameters":{}}}
                """)
                .when().post("/schedules/other-parameters").then().statusCode(400)
                .header("x-amzn-ErrorType", containsString("ValidationException"))
                .body("Message", equalTo("Parameters SageMakerPipelineParameters not supported for the target."));
        given().when().get("/schedules/other-parameters").then().statusCode(404);
    }

    @ParameterizedTest
    @Order(58)
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"bad\" | Expected null",
            "[] | Start of list found where not expected",
            "{\"PipelineParameterList\":\"bad\"} | Expected list or null",
            "{\"PipelineParameterList\":{}} | Start of structure or map found where not expected.",
            "{\"PipelineParameterList\":[\"bad\"]} | Expected null",
            "{\"PipelineParameterList\":[{\"Name\":\"n\",\"Value\":1}]} | NUMBER_VALUE can not be converted to a String",
            "{\"PipelineParameterList\":[{\"Name\":true,\"Value\":\"v\"}]} | TRUE_VALUE can not be converted to a String"})
    void pipelineParametersOfTheWrongTypeReturnSerializationException(String parameters, String message) {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"OFF"},
                 "Target":{"Arn":"arn:aws:sagemaker:us-east-1:000000000000:pipeline/p",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "SageMakerPipelineParameters":%s}}
                """.formatted(parameters);
        for (Method method : List.of(Method.POST, Method.PUT)) {
            given().contentType("application/json").body(body)
                    .when().request(method, "/schedules/pipeline-types").then().statusCode(400)
                    .header("x-amzn-ErrorType", containsString("SerializationException"))
                    .body("Message", equalTo(message));
        }
        given().when().get("/schedules/pipeline-types").then().statusCode(404);
    }

    @ParameterizedTest
    @Order(59)
    @ValueSource(strings = {"nope", "{", "{} {}", "null", "1", "\"text\""})
    void aBodyThatIsNotOneJsonObjectReturnsSerializationExceptionWithoutAMessage(String body) {
        for (Method method : List.of(Method.POST, Method.PUT)) {
            given().contentType("application/json").body(body)
                    .when().request(method, "/schedules/bad-body").then().statusCode(400)
                    .header("x-amzn-ErrorType", containsString("SerializationException"))
                    .body("$", hasKey("Message"))
                    .body("Message", nullValue());
        }
    }

    @Test
    @Order(60)
    void anEmptyBodyMissesEveryRequiredMember() {
        given().contentType("application/json")
                .when().post("/schedules/no-body").then().statusCode(400)
                .header("x-amzn-ErrorType", containsString("ValidationException"))
                .body("Message", equalTo("3 validation errors detected: Value null at 'scheduleExpression' failed to "
                        + "satisfy constraint: Member must not be null; Value null at 'flexibleTimeWindow' failed to "
                        + "satisfy constraint: Member must not be null; Value null at 'target' failed to satisfy "
                        + "constraint: Member must not be null"));
    }

    @Test
    @Order(61)
    void numbersAndBooleansAreReadAsAwsReadsThem() {
        String body = """
                {"ScheduleExpression":"rate(1 hour)","FlexibleTimeWindow":{"Mode":"FLEXIBLE","MaximumWindowInMinutes":%s},
                 "Target":{"Arn":"arn:aws:ecs:us-east-1:000000000000:cluster/c",
                           "RoleArn":"arn:aws:iam::000000000000:role/scheduler-role",
                           "EcsParameters":{"TaskDefinitionArn":"arn:aws:ecs:us-east-1:000000000000:task-definition/t:1",
                                            "EnableExecuteCommand":%s}}}
                """;
        try {
            given().contentType("application/json").body(body.formatted("5.9", "\"yes\""))
                    .when().post("/schedules/coerced").then().statusCode(200);
            given().when().get("/schedules/coerced").then().statusCode(200)
                    .body("FlexibleTimeWindow.MaximumWindowInMinutes", equalTo(5))
                    .body("Target.EcsParameters.EnableExecuteCommand", equalTo(true));

            given().contentType("application/json").body(body.formatted("99999999999", "true"))
                    .when().put("/schedules/coerced").then().statusCode(400)
                    .body("Message", equalTo("1 validation error detected: Value '2147483647' at "
                            + "'flexibleTimeWindow.maximumWindowInMinutes' failed to satisfy constraint: Member must "
                            + "have value less than or equal to 1440"));
            given().contentType("application/json").body(body.formatted("5", "1"))
                    .when().put("/schedules/coerced").then().statusCode(400)
                    .header("x-amzn-ErrorType", containsString("SerializationException"))
                    .body("Message", equalTo("NUMBER_VALUE can not be converted to a Boolean"));
        } finally {
            given().when().delete("/schedules/coerced");
        }
    }
}
