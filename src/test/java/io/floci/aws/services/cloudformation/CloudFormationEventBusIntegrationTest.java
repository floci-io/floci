package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies CloudFormation provisions {@code AWS::Events::EventBus} as a real custom EventBridge bus.
 *
 * <p>Previously the type had no provisioner case, so it fell through to the generic stub: the resource
 * reported CREATE_COMPLETE with a physical id but the bus was never registered with the EventBridge
 * service. Any {@code AWS::Events::Rule} referencing it via {@code {"Ref": bus}} then failed
 * "Event bus ... does not exist.", rolling the whole stack back. Per the AWS spec {@code Ref} returns the bus
 * <em>name</em> and {@code Fn::GetAtt "Arn"} the ARN.
 *
 * <p>All resources are metadata-only (no container), so the test is Docker-free.
 */
@QuarkusTest
class CloudFormationEventBusIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String EVENTS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/events/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void assertStackStatus(String stackName, String status) {
        CfnStackWaits.awaitStatus(stackName, status, CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>" + status + "</StackStatus>"));
    }

    private void deleteStack(String stackName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void updateStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private String describeStackResources(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
    }

    private String describeStackEvents(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
    }

    private String getTemplate(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "GetTemplate")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
    }

    private static String eventBusOnlyTemplate(String busName, String description) {
        String nameProperty = busName == null ? "" : "\"Name\": \"" + busName + "\",";
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        %s
                        "Description": "%s"
                      }
                    }
                  }
                }
                """.formatted(nameProperty, description);
    }

    private static String eventBusWithTagsTemplate(String busName, String tags) {
        return eventBusWithTagsTemplate(busName, tags, "");
    }

    private static String eventBusWithTagsTemplate(String busName, String tags, String moreResources) {
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "%s",
                        "Description": "tagged bus",
                        "Tags": %s
                      }
                    }
                    %s
                  }
                }
                """.formatted(busName, tags, moreResources);
    }

    private static String eventBusWithPolicyTemplate(String busName, String statementId) {
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "%s",
                        "Policy": {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Sid": "%s",
                            "Effect": "Allow",
                            "Principal": "*",
                            "Action": "events:PutEvents",
                            "Resource": "*"
                          }]
                        }
                      }
                    }
                  }
                }
                """.formatted(busName, statementId);
    }

    private JsonPath callEventBridge(String target, String body, int expectedStatus) {
        return given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", target)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(expectedStatus)
            .extract().jsonPath();
    }

    private static String eventBusAndRuleTemplate(String busName) {
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": { "Name": "%s" }
                    },
                    "Rule": {
                      "Type": "AWS::Events::Rule",
                      "Properties": {
                        "EventBusName": { "Ref": "Bus" },
                        "EventPattern": { "source": ["com.example.orders"] },
                        "State": "ENABLED"
                      }
                    }
                  },
                  "Outputs": {
                    "BusRef": { "Value": { "Ref": "Bus" } },
                    "BusArn": { "Value": { "Fn::GetAtt": ["Bus", "Arn"] } }
                  }
                }
                """.formatted(busName);
    }

    private static String eventBusAndNamedRuleTemplate(String busName, String description) {
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "%s",
                        "Description": "%s"
                      }
                    },
                    "Rule": {
                      "Type": "AWS::Events::Rule",
                      "Properties": {
                        "Name": "%s-rule",
                        "EventBusName": { "Ref": "Bus" },
                        "EventPattern": { "source": ["com.example.orders"] },
                        "State": "ENABLED"
                      }
                    }
                  }
                }
                """.formatted(busName, description, busName);
    }

    @Test
    void customEventBusIsRegisteredSoRuleReferencingItSucceeds() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "domain-events-" + suffix;
        String stackName = "eventbus-stack-" + suffix;

        // The stub-only behaviour failed the Rule with "Event bus ... does not exist." -> ROLLBACK.
        createStack(stackName, eventBusAndRuleTemplate(busName));
        assertStackStatus(stackName, "CREATE_COMPLETE");

        // Ref returns the bus NAME (not the ARN) per the AWS spec.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<OutputKey>BusRef</OutputKey>"))
            .body(containsString("<OutputValue>" + busName + "</OutputValue>"))
            .body(containsString("event-bus/" + busName));

        // The bus is really registered with the EventBridge service (not just a stub).
        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(busName));

        // Deleting the stack must remove the bus (and its rule) from EventBridge, not leak it: the
        // rule lives on the custom bus, so its cleanup must target that bus or the bus delete fails.
        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("ResourceNotFoundException"));
    }

    @Test
    void getAttRuleNameResolvesToTheRuleName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String ruleName = "cfn-rulename-" + suffix;
        String stackName = "rulename-stack-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Named": {
                      "Type": "AWS::Events::Rule",
                      "Properties": {
                        "Name": "%s",
                        "EventPattern": { "source": ["com.example.orders"] }
                      }
                    },
                    "Unnamed": {
                      "Type": "AWS::Events::Rule",
                      "Properties": {
                        "EventPattern": { "source": ["com.example.orders"] }
                      }
                    }
                  },
                  "Outputs": {
                    "NamedRuleName": { "Value": { "Fn::GetAtt": ["Named", "RuleName"] } },
                    "UnnamedRuleName": { "Value": { "Fn::GetAtt": ["Unnamed", "RuleName"] } },
                    "UnnamedRef": { "Value": { "Ref": "Unnamed" } }
                  }
                }
                """.formatted(ruleName);

        createStack(stackName, template);
        try {
            assertStackStatus(stackName, "CREATE_COMPLETE");
            String xml = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stackName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();
            Map<String, String> outputs = XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");

            assertEquals(ruleName, outputs.get("NamedRuleName"));
            assertEquals(outputs.get("UnnamedRef"), outputs.get("UnnamedRuleName"));
        } finally {
            deleteStack(stackName);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
    }

    private void awaitStackStatus(String stackName, String expectedStatus) throws InterruptedException {
        String lastBody = null;
        for (int i = 0; i < 100; i++) {
            lastBody = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stackName)
            .when().post("/").then().extract().asString();
            if (lastBody.contains("<StackStatus>" + expectedStatus + "</StackStatus>")) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for stack " + stackName + " to reach "
                + expectedStatus + ". Last response: " + lastBody);
    }

    @Test
    void eventBusWithExistingNameInAnotherStackFailsWithoutAdoption() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "collision-bus-" + suffix;
        String stackA = "eventbus-collision-a-" + suffix;
        String stackB = "eventbus-collision-b-" + suffix;

        createStack(stackA, eventBusAndRuleTemplate(busName));
        assertStackStatus(stackA, "CREATE_COMPLETE");

        // A second stack must not adopt a bus owned by the first stack.
        createStack(stackB, eventBusAndRuleTemplate(busName));
        assertStackStatus(stackB, "ROLLBACK_COMPLETE");
        String resources = describeStackResources(stackB);
        if (!resources.contains("<ResourceStatus>CREATE_FAILED</ResourceStatus>")) {
            throw new AssertionError("collision failure was not preserved: " + resources);
        }
        String events = describeStackEvents(stackB);
        if (!events.contains("Event bus " + busName + " already exists.")) {
            throw new AssertionError("collision reason was not preserved: " + events);
        }

        deleteStack(stackB);
        CfnStackWaits.awaitStackDeleted(stackB);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 200);

        deleteStack(stackA);
        CfnStackWaits.awaitStackDeleted(stackA);

        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("ResourceNotFoundException"));
    }

    @Test
    void sameStackNoOpUpdateReusesOwnedBusAndMutableDescriptionIsRejected()
            {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "update-bus-" + suffix;
        String stackName = "eventbus-update-" + suffix;
        String originalTemplate = eventBusAndNamedRuleTemplate(busName, "before");

        createStack(stackName, originalTemplate);
        assertStackStatus(stackName, "CREATE_COMPLETE");

        updateStack(stackName, CfnUpdates.forceUpdate(originalTemplate));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        updateStack(stackName, eventBusAndNamedRuleTemplate(busName, "after"));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("\"Description\":\"before\""));

        String activeTemplate = getTemplate(stackName);
        if (!activeTemplate.contains("before") || activeTemplate.contains("after")) {
            throw new AssertionError("failed update replaced the active template: " + activeTemplate);
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);

        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("ResourceNotFoundException"));
    }

    @Test
    void explicitBusNameChangeFailsWithoutReplacingOwnedBus() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String originalName = "original-bus-" + suffix;
        String replacementName = "replacement-bus-" + suffix;
        String stackName = "eventbus-rename-" + suffix;

        createStack(stackName, eventBusOnlyTemplate(originalName, "original"));
        assertStackStatus(stackName, "CREATE_COMPLETE");

        updateStack(stackName, eventBusOnlyTemplate(replacementName, "replacement"));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + originalName + "\"}", 200);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + replacementName + "\"}", 400);
        String activeTemplate = getTemplate(stackName);
        if (!activeTemplate.contains(originalName) || activeTemplate.contains(replacementName)) {
            throw new AssertionError("failed update replaced the active template: " + activeTemplate);
        }

        updateStack(stackName, eventBusOnlyTemplate(null, "missing"));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + originalName + "\"}", 200);

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + originalName + "\"}", 400);
    }

    @Test
    void eventBusNameIsRequired() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "eventbus-missing-name-" + suffix;

        createStack(stackName, eventBusOnlyTemplate(null, "missing"));
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Name is required for AWS::Events::EventBus")) {
            throw new AssertionError("missing-name failure was not preserved: " + events);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "contains/slash", "contains space", "contains*star"})
    void invalidCustomEventBusNamesFailValidation(String busName) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "eventbus-invalid-name-" + suffix;

        createStack(stackName, eventBusOnlyTemplate(busName, "invalid"));
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Invalid custom event bus Name")) {
            throw new AssertionError("invalid-name failure was not preserved: " + events);
        }
    }

    @Test
    void eventBusNameAndDescriptionLengthLimitsAreValidated() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String longNameStack = "eventbus-long-name-" + suffix;
        createStack(longNameStack, eventBusOnlyTemplate("n".repeat(257), "invalid"));
        assertStackStatus(longNameStack, "ROLLBACK_COMPLETE");
        if (!describeStackEvents(longNameStack).contains("Invalid custom event bus Name")) {
            throw new AssertionError("long-name validation failure was not preserved");
        }

        String longDescriptionStack = "eventbus-long-description-" + suffix;
        createStack(longDescriptionStack,
                eventBusOnlyTemplate("valid-bus-" + suffix, "d".repeat(513)));
        assertStackStatus(longDescriptionStack, "ROLLBACK_COMPLETE");
        if (!describeStackEvents(longDescriptionStack).contains(
                "Description must not exceed 512 characters")) {
            throw new AssertionError("long-description validation failure was not preserved");
        }
    }

    @Test
    void partnerEventBusIsProvisionedFromItsEventSourceName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "aws.partner/example.com/cfn-" + suffix;
        String stackName = "eventbus-partner-" + suffix;

        createStack(stackName, partnerEventBusTemplate(busName, busName));
        assertStackStatus(stackName, "CREATE_COMPLETE");

        JsonPath bus = callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 200);
        assertEquals(busName, bus.getString("Name"));
        if (!bus.getString("Arn").endsWith(":event-bus/" + busName)) {
            throw new AssertionError("unexpected partner bus ARN: " + bus.getString("Arn"));
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    @Test
    void ruleOnAPartnerEventBusIsProvisionedAndRemovedWithTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "aws.partner/example.com/cfn-rule-" + suffix;
        String stackName = "eventbus-partner-rule-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": { "Name": "%1$s", "EventSourceName": "%1$s" }
                    },
                    "Rule": {
                      "Type": "AWS::Events::Rule",
                      "DependsOn": "Bus",
                      "Properties": {
                        "Name": "partner-rule",
                        "EventBusName": "%1$s",
                        "EventPattern": { "source": ["example.com"] }
                      }
                    }
                  }
                }
                """.formatted(busName);

        createStack(stackName, template);
        assertStackStatus(stackName, "CREATE_COMPLETE");
        JsonPath rule = callEventBridge("AWSEvents.DescribeRule",
                "{\"Name\":\"partner-rule\",\"EventBusName\":\"" + busName + "\"}", 200);
        assertEquals(busName, rule.getString("EventBusName"));
        if (!rule.getString("Arn").endsWith(":rule/" + busName + "/partner-rule")) {
            throw new AssertionError("unexpected partner rule ARN: " + rule.getString("Arn"));
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    @Test
    void partnerEventBusUpdateValidatesASuppliedEventSourceName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "aws.partner/example.com/cfn-update-" + suffix;
        String stackName = "eventbus-partner-update-" + suffix;

        createStack(stackName, partnerEventBusTemplate(busName, busName));
        assertStackStatus(stackName, "CREATE_COMPLETE");
        String busArn = callEventBridge("AWSEvents.DescribeEventBus",
                "{\"Name\":\"" + busName + "\"}", 200).getString("Arn");

        updateStack(stackName, """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": { "Name": "%s" }
                    }
                  }
                }
                """.formatted(busName));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        updateStack(stackName, partnerEventBusTemplate(busName, busName));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        updateStack(stackName, partnerEventBusTemplate(busName, "aws.partner/example.com/other-" + suffix));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Name must match EventSourceName")) {
            throw new AssertionError("partner-name mismatch on update was not preserved: " + events);
        }

        assertEquals(busArn, callEventBridge("AWSEvents.DescribeEventBus",
                "{\"Name\":\"" + busName + "\"}", 200).getString("Arn"));

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    @Test
    void partnerEventBusNameMustMatchItsEventSourceName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "eventbus-partner-mismatch-" + suffix;

        createStack(stackName, partnerEventBusTemplate("aws.partner/example.com/a-" + suffix,
                "aws.partner/example.com/b-" + suffix));
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Name must match EventSourceName")) {
            throw new AssertionError("partner-name mismatch was not preserved: " + events);
        }
    }

    @Test
    void malformedPartnerEventSourceNameIsAValidationError() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "eventbus-partner-malformed-" + suffix;
        String sourceName = "aws.partner/cfn-" + suffix;

        createStack(stackName, partnerEventBusTemplate(sourceName, sourceName));
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Invalid AWS::Events::EventBus EventSourceName")) {
            throw new AssertionError("malformed partner source name was not preserved: " + events);
        }
    }

    @Test
    void partnerEventBusRejectsAPolicy() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "aws.partner/example.com/cfn-policy-" + suffix;
        String stackName = "eventbus-partner-policy-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "%1$s",
                        "EventSourceName": "%1$s",
                        "Policy": {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Sid": "AllowAccount",
                            "Effect": "Allow",
                            "Principal": {"AWS": "arn:aws:iam::111122223333:root"},
                            "Action": "events:PutEvents",
                            "Resource": "*"
                          }]
                        }
                      }
                    }
                  }
                }
                """.formatted(busName);

        createStack(stackName, template);
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Policy is not supported on a partner event bus")) {
            throw new AssertionError("partner bus policy rejection was not preserved: " + events);
        }
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    @Test
    void eventBusPolicyOnAPartnerEventBusFails() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "aws.partner/example.com/cfn-bus-policy-" + suffix;
        String stackName = "eventbus-partner-bus-policy-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": { "Name": "%1$s", "EventSourceName": "%1$s" }
                    },
                    "BusPolicy": {
                      "Type": "AWS::Events::EventBusPolicy",
                      "Properties": {
                        "EventBusName": { "Ref": "Bus" },
                        "StatementId": "AllowAccount",
                        "Action": "events:PutEvents",
                        "Principal": "111122223333"
                      }
                    }
                  }
                }
                """.formatted(busName);

        createStack(stackName, template);
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("at &apos;eventBusName&apos;")) {
            throw new AssertionError("partner bus policy statement was not refused: " + events);
        }
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    private static String partnerEventBusTemplate(String busName, String eventSourceName) {
        return """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "%s",
                        "EventSourceName": "%s"
                      }
                    }
                  }
                }
                """.formatted(busName, eventSourceName);
    }

    // "Policy" is deliberately absent: an inline resource policy is supported (see
    // provisionEventBridgeEventBus), so rejecting it would regress templates main supports today.
    @ParameterizedTest
    @ValueSource(strings = {
            "KmsKeyIdentifier", "DeadLetterConfig", "LogConfig"
    })
    void unsupportedEventBusPropertiesFailInsteadOfBeingIgnored(String propertyName) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "eventbus-unsupported-property-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": {
                        "Name": "unsupported-property-%s",
                        "%s": "unsupported"
                      }
                    }
                  }
                }
                """.formatted(suffix, propertyName);

        createStack(stackName, template);
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");
        String events = describeStackEvents(stackName);
        if (!events.contains("Unsupported AWS::Events::EventBus properties: " + propertyName)) {
            throw new AssertionError("unsupported-property failure was not preserved: " + events);
        }
    }

    /**
     * A tag-only update changes the tags of the bus the stack already has, as measured on AWS
     * (eu-west-1, 2026-11-09): same ARN and creation time, UPDATE_COMPLETE, a tag the template
     * dropped removed and a tag added outside the stack kept.
     */
    @Test
    void tagOnlyEventBusUpdateRetagsTheSameBus() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "tagged-bus-" + suffix;
        String stackName = "eventbus-tags-" + suffix;

        createStack(stackName, eventBusWithTagsTemplate(busName, """
                [{"Key":"keep","Value":"before"},{"Key":"remove","Value":"old"},{"Key":"version","Value":"0.1.5"}]
                """));
        assertStackStatus(stackName, "CREATE_COMPLETE");
        String busArn = "arn:aws:events:us-east-1:000000000000:event-bus/" + busName;
        callEventBridge("AWSEvents.TagResource", """
                {"ResourceARN":"%s","Tags":[{"Key":"external","Value":"preserve"}]}
                """.formatted(busArn), 200);
        Map<String, Object> busBefore = describeBus(busName);

        updateStack(stackName, eventBusWithTagsTemplate(busName, """
                [{"Key":"keep","Value":"after"},{"Key":"add","Value":"new"},{"Key":"version","Value":"0.1.6"}]
                """));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        assertEquals(busBefore, describeBus(busName));
        assertEquals(Map.of("keep", "after", "add", "new", "version", "0.1.6", "external", "preserve"),
                busTags(busArn));
        if (!describeStackResources(stackName).contains("<PhysicalResourceId>" + busName + "</PhysicalResourceId>")) {
            throw new AssertionError("tag update changed the bus physical id");
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    /**
     * When a later resource fails the update, the tags the bus took go back, and the stack manages
     * the tag keys of the template it kept: the next update still removes a key that template set.
     */
    @Test
    void eventBusTagUpdateRollsBackWhenALaterResourceFails() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "rollback-tags-bus-" + suffix;
        String stackName = "eventbus-tag-rollback-" + suffix;

        createStack(stackName, eventBusWithTagsTemplate(busName, """
                [{"Key":"keep","Value":"before"},{"Key":"remove","Value":"old"}]
                """));
        assertStackStatus(stackName, "CREATE_COMPLETE");
        String busArn = "arn:aws:events:us-east-1:000000000000:event-bus/" + busName;
        callEventBridge("AWSEvents.TagResource", """
                {"ResourceARN":"%s","Tags":[{"Key":"external","Value":"preserve"}]}
                """.formatted(busArn), 200);

        String newTags = """
                [{"Key":"keep","Value":"after"},{"Key":"add","Value":"new"}]
                """;
        updateStack(stackName, eventBusWithTagsTemplate(busName, newTags, """
                ,"Bad": {"Type": "AWS::Events::EventBus", "DependsOn": "Bus",
                         "Properties": {"Description": "no name"}}
                """));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("keep", "before", "remove", "old", "external", "preserve"), busTags(busArn));

        updateStack(stackName, eventBusWithTagsTemplate(busName, newTags));
        assertStackStatus(stackName, "UPDATE_COMPLETE");
        assertEquals(Map.of("keep", "after", "add", "new", "external", "preserve"), busTags(busArn));

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    private Map<String, String> busTags(String busArn) {
        List<Map<String, String>> tags = callEventBridge("AWSEvents.ListTagsForResource",
                "{\"ResourceARN\":\"" + busArn + "\"}", 200).getList("Tags");
        Map<String, String> byKey = new HashMap<>();
        for (Map<String, String> tag : tags) {
            byKey.put(tag.get("Key"), tag.get("Value"));
        }
        return byKey;
    }

    private long busCreationSecond(String busName) {
        return ((Number) describeBus(busName).get("CreationTime")).longValue();
    }

    private Map<String, Object> describeBus(String busName) {
        return callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 200).getMap("");
    }

    @ParameterizedTest
    @ValueSource(strings = {"object", "string", "substitution"})
    void eventBusPolicyJsonSurvivesResolutionAndNoOpUpdate(String form) throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "resolved-policy-bus-" + suffix;
        String stackName = "resolved-policy-stack-" + suffix;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode template = (ObjectNode) mapper.readTree(eventBusWithPolicyTemplate(busName, "AllowEvents"));
        ObjectNode properties = (ObjectNode) template.path("Resources").path("Bus").path("Properties");
        JsonNode policy = properties.get("Policy");
        if ("string".equals(form)) {
            properties.put("Policy", policy.toString());
        } else if ("substitution".equals(form)) {
            ((ObjectNode) policy.path("Statement").get(0)).put("Resource",
                    "arn:${AWS::Partition}:events:${AWS::Region}:${AWS::AccountId}:event-bus/" + busName);
            properties.set("Policy", mapper.createObjectNode().put("Fn::Sub", policy.toString()));
        }
        String body = template.toString();

        createStack(stackName, body);
        try {
            assertStackStatus(stackName, "CREATE_COMPLETE");
            JsonNode stored = mapper.readTree((String) describeBus(busName).get("Policy"));
            assertEquals("AllowEvents", stored.path("Statement").get(0).path("Sid").asString());
            if ("substitution".equals(form)) {
                assertEquals("arn:aws:events:us-east-1:000000000000:event-bus/" + busName,
                        stored.path("Statement").get(0).path("Resource").asString());
            }
            updateStack(stackName, CfnUpdates.forceUpdate(body));
            assertStackStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(stored, mapper.readTree((String) describeBus(busName).get("Policy")));
        } finally {
            deleteStack(stackName);
            CfnStackWaits.awaitStackDeleted(stackName);
        }
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    @Test
    void mutableEventBusPolicyUpdateRollsBackWithoutChangingPolicy() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "policy-bus-" + suffix;
        String stackName = "eventbus-policy-" + suffix;
        String originalTemplate = eventBusWithPolicyTemplate(busName, "Before");

        createStack(stackName, originalTemplate);
        assertStackStatus(stackName, "CREATE_COMPLETE");

        updateStack(stackName, CfnUpdates.forceUpdate(originalTemplate));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        updateStack(stackName, eventBusWithPolicyTemplate(busName, "After"));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Policy", containsString("Before"));

        String activeTemplate = getTemplate(stackName);
        if (!activeTemplate.contains("Before") || activeTemplate.contains("After")) {
            throw new AssertionError("failed policy update replaced the active template: " + activeTemplate);
        }

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    @Test
    void invalidEventBusTagsFailValidation() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String[][] cases = {
                {"reserved-lower", """
                        [{"Key":"aws:reserved","Value":"value"}]
                        """, "reserved aws: prefix"},
                {"reserved-upper", """
                        [{"Key":"AWS:reserved","Value":"value"}]
                        """, "reserved aws: prefix"},
                {"invalid-key", """
                        [{"Key":"bad*key","Value":"value"}]
                        """, "Key contains unsupported characters"},
                {"invalid-value", """
                        [{"Key":"key","Value":"bad*value"}]
                        """, "Value contains unsupported characters"},
                {"duplicate-key", """
                        [{"Key":"duplicate","Value":"one"},{"Key":"duplicate","Value":"two"}]
                        """, "Duplicate event bus tag Key"}
        };

        for (String[] testCase : cases) {
            String stackName = "eventbus-invalid-tag-" + testCase[0] + "-" + suffix;
            createStack(stackName,
                    eventBusWithTagsTemplate("invalid-tag-" + testCase[0] + "-" + suffix,
                            testCase[1]));
            assertStackStatus(stackName, "ROLLBACK_COMPLETE");
            String events = describeStackEvents(stackName);
            if (!events.contains(testCase[2])) {
                throw new AssertionError(
                        testCase[0] + " tag failure was not preserved: " + events);
            }
        }
    }

    @Test
    void eventBusTagCountAndLengthLimitsAreValidated() {
        String suffix = Long.toString(System.nanoTime(), 36);
        StringBuilder tooManyTags = new StringBuilder("[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                tooManyTags.append(',');
            }
            tooManyTags.append("""
                    {"Key":"key-%d","Value":"value"}
                    """.formatted(i).strip());
        }
        tooManyTags.append(']');

        String[][] cases = {
                {"too-many", tooManyTags.toString(), "supports at most 50 tags"},
                {"long-key", """
                        [{"Key":"%s","Value":"value"}]
                        """.formatted("k".repeat(129)), "Key must contain 1 to 128 characters"},
                {"long-value", """
                        [{"Key":"key","Value":"%s"}]
                        """.formatted("v".repeat(257)), "Value must contain at most 256 characters"}
        };

        for (String[] testCase : cases) {
            String stackName = "eventbus-tag-limit-" + testCase[0] + "-" + suffix;
            createStack(stackName,
                    eventBusWithTagsTemplate("tag-limit-" + testCase[0] + "-" + suffix,
                            testCase[1]));
            assertStackStatus(stackName, "ROLLBACK_COMPLETE");
            String events = describeStackEvents(stackName);
            if (!events.contains(testCase[2])) {
                throw new AssertionError(
                        testCase[0] + " tag failure was not preserved: " + events);
            }
        }
    }

    @Test
    void updateDoesNotAdoptBusRecreatedUnderSameName() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "recreated-bus-" + suffix;
        String stackName = "eventbus-recreated-" + suffix;
        String template = eventBusOnlyTemplate(busName, "owned");

        createStack(stackName, template);
        assertStackStatus(stackName, "CREATE_COMPLETE");
        long ownedCreationSecond = busCreationSecond(busName);
        callEventBridge("AWSEvents.DeleteEventBus", "{\"Name\":\"" + busName + "\"}", 200);
        // Floci's DescribeEventBus response exposes creation time in whole seconds.
        await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(25))
                .until(() -> Instant.now().getEpochSecond() > ownedCreationSecond);
        callEventBridge("AWSEvents.CreateEventBus",
                "{\"Name\":\"" + busName + "\",\"Description\":\"external\"}", 200);
        assertThat("replacement bus creation second", busCreationSecond(busName), greaterThan(ownedCreationSecond));

        updateStack(stackName, eventBusOnlyTemplate(busName, "updating"));
        assertStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("external", describeBus(busName).get("Description"));

        deleteStack(stackName);
        awaitStackStatus(stackName, "DELETE_FAILED");
        assertEquals("external", describeBus(busName).get("Description"));

        callEventBridge("AWSEvents.DeleteEventBus", "{\"Name\":\"" + busName + "\"}", 200);
        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    @Test
    void eventBusDeleteFailurePropagatesAndRetrySucceeds() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "blocked-delete-bus-" + suffix;
        String ruleName = "external-rule-" + suffix;
        String stackName = "eventbus-blocked-delete-" + suffix;

        createStack(stackName, eventBusOnlyTemplate(busName, "blocked"));
        assertStackStatus(stackName, "CREATE_COMPLETE");
        callEventBridge("AWSEvents.PutRule", """
                {"Name":"%s","EventBusName":"%s","EventPattern":"{\\\"source\\\":[\\\"external\\\"]}"}
                """.formatted(ruleName, busName), 200);

        deleteStack(stackName);
        awaitStackStatus(stackName, "DELETE_FAILED");
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 200);

        callEventBridge("AWSEvents.DeleteRule",
                "{\"Name\":\"" + ruleName + "\",\"EventBusName\":\"" + busName + "\"}", 200);
        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
        callEventBridge("AWSEvents.DescribeEventBus", "{\"Name\":\"" + busName + "\"}", 400);
    }

    @Test
    void deletingStackTreatsAlreadyAbsentBusAsSuccess() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "already-gone-bus-" + suffix;
        String stackName = "eventbus-already-gone-" + suffix;

        createStack(stackName, eventBusOnlyTemplate(busName, "gone"));
        assertStackStatus(stackName, "CREATE_COMPLETE");
        callEventBridge("AWSEvents.DeleteEventBus", "{\"Name\":\"" + busName + "\"}", 200);

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    @Test
    void failedStackCreateRollsBackRuleAndCustomEventBus() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String busName = "rollback-bus-" + suffix;
        String stackName = "eventbus-rollback-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Bus": {
                      "Type": "AWS::Events::EventBus",
                      "Properties": { "Name": "%s" }
                    },
                    "Rule": {
                      "Type": "AWS::Events::Rule",
                      "DependsOn": "Bus",
                      "Properties": {
                        "EventBusName": { "Ref": "Bus" },
                        "EventPattern": { "source": ["com.example.rollback"] },
                        "State": "ENABLED"
                      }
                    },
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "DependsOn": "Rule",
                      "Properties": {
                        "Name": "rollback-secret-%s",
                        "SecretString": "explicit",
                        "GenerateSecretString": { "PasswordLength": 32 }
                      }
                    }
                  }
                }
                """.formatted(busName, suffix);

        createStack(stackName, template);
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");

        given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", EVENTS_AUTH)
            .header("X-Amz-Target", "AWSEvents.DescribeEventBus")
            .body("{\"Name\":\"" + busName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("ResourceNotFoundException"));
    }
}
