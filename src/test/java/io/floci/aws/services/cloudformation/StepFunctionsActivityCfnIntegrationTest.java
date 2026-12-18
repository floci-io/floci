package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Provisions {@code AWS::StepFunctions::Activity} through a stack and reads it back through Step Functions:
 * {@code Ref}, {@code Arn} and {@code Name} name the activity, a tag update keeps the activity and a tag added
 * outside the stack, a later resource's failure puts the tags back, a new {@code Name} replaces the activity,
 * and deleting the stack removes it.
 */
@QuarkusTest
class StepFunctionsActivityCfnIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sfn-activity-cfn-it");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createRetagRollBackReplaceAndDeleteActivity() {
        String name = stack.name() + "-worker";
        String arn = "arn:aws:states:us-east-1:000000000000:activity:" + name;

        Stack created = stack.create(template(name, "v1", false));
        assertEquals(arn, output(created, "Ref"));
        assertEquals(arn, output(created, "Arn"));
        assertEquals(name, output(created, "Name"));
        stepFunctions("DescribeActivity", Map.of("activityArn", arn)).statusCode(200)
            .body("name", equalTo(name));
        stepFunctions("TagResource", Map.of("resourceArn", arn,
                "tags", List.of(Map.of("key", "owner", "value", "ops")))).statusCode(200);

        Stack retagged = stack.update(template(name, "v2", false), "UPDATE_COMPLETE");
        assertEquals(arn, output(retagged, "Ref"));
        assertTags(arn, "stage=v2", "owner=ops");

        stack.update(template(name, "v3", true), "UPDATE_ROLLBACK_COMPLETE");
        assertTags(arn, "stage=v2", "owner=ops");

        // Name is create-only: a new one makes a new activity, and the committed update deletes the old one.
        String renamed = name + "-2";
        Stack replaced = stack.update(template(renamed, "v2", false), "UPDATE_COMPLETE");
        String replacement = output(replaced, "Ref");
        assertNotEquals(arn, replacement);
        assertEquals(renamed, output(replaced, "Name"));
        stepFunctions("DescribeActivity", Map.of("activityArn", replacement)).statusCode(200)
            .body("name", equalTo(renamed));
        assertMissing(arn);

        CfnStackWaits.deleteStack(stack.name());

        assertMissing(replacement);
    }

    private static String template(String name, String stage, boolean laterFails) {
        return """
            {
              "Resources": {
                "Worker": {
                  "Type": "AWS::StepFunctions::Activity",
                  "Properties": {
                    "Name": "%s",
                    "Tags": [{"Key": "stage", "Value": "%s"}]
                  }
                }%s
              },
              "Outputs": {
                "Ref": {"Value": {"Ref": "Worker"}},
                "Arn": {"Value": {"Fn::GetAtt": ["Worker", "Arn"]}},
                "Name": {"Value": {"Fn::GetAtt": ["Worker", "Name"]}}
              }
            }
            """.formatted(name, stage, laterFails ? CfnStackWaits.failingResourceAfter("Worker") : "");
    }

    private static void assertTags(String arn, String... expected) {
        List<Map<String, String>> tags = stepFunctions("ListTagsForResource", Map.of("resourceArn", arn))
            .statusCode(200).extract().jsonPath().getList("tags");
        List<String> pairs = tags.stream().map(tag -> tag.get("key") + "=" + tag.get("value")).toList();
        assertThat(pairs, containsInAnyOrder(expected));
    }

    private static void assertMissing(String arn) {
        stepFunctions("DescribeActivity", Map.of("activityArn", arn)).statusCode(400)
            .body("__type", equalTo("ActivityDoesNotExist"));
    }

    private static ValidatableResponse stepFunctions(String action, Map<String, Object> body) {
        return given()
            .header("X-Amz-Target", "AWSStepFunctions." + action)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when().post("/").then();
    }
}
