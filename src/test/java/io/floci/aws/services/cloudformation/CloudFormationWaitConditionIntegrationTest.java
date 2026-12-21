package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A wait condition holds its stack until signals PUT to its handle's URL release it (User Guide, "Create wait
 * conditions in a CloudFormation template").
 */
@QuarkusTest
class CloudFormationWaitConditionIntegrationTest {

    private static final String HANDLE = "\"Handle\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}";

    @Test
    void signalsPutToTheHandleUrlReleaseTheWaitConditionWithTheirData() {
        String stack = uniqueStackName();
        String stackId = createStack(stack, """
                {"Resources":{%s,
                  "Wait":{"Type":"AWS::CloudFormation::WaitCondition",
                          "Properties":{"Handle":{"Ref":"Handle"},"Timeout":"900","Count":"2"}}},
                 "Outputs":{"Url":{"Value":{"Ref":"Handle"}},
                            "Data":{"Value":{"Fn::GetAtt":["Wait","Data"]}},
                            "WaitRef":{"Value":{"Ref":"Wait"}}}}
                """.formatted(HANDLE));
        try {
            String url = awaitWaiting(stack, "Wait");
            assertTrue(url.matches("https?://[^/]+/_floci/cfn-waitcondition/[0-9a-f-]{36}"), url);
            assertEquals("CREATE_IN_PROGRESS", stackStatus(stack));

            signal(url, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"first\",\"Data\":\"one\",\"Reason\":\"ok\"}");
            signal(url, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"second\",\"Data\":\"two\",\"Reason\":\"ok\"}");

            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
            Map<String, String> outputs = outputs(stack);
            assertEquals(url, outputs.get("Url"));
            assertEquals("{\"first\":\"one\",\"second\":\"two\"}", outputs.get("Data"));
            assertEquals(stackId + "/Handle", outputs.get("WaitRef"));
            assertEquals(stackId + "/Handle", resource(stack, "Wait").get("PhysicalResourceId"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aFailureSignalFailsTheCreateWithItsReason() {
        String stack = uniqueStackName();
        createStack(stack, waitTemplate("900", 2));
        try {
            String url = awaitWaiting(stack, "Wait");
            signal(url, "{\"Status\":\"FAILURE\",\"UniqueId\":\"setup\",\"Data\":\"\",\"Reason\":\"install failed\"}");

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack);
            assertEquals("ROLLBACK_COMPLETE", state.status());
            assertEquals("The following resource(s) failed to create: [Wait]. Rollback requested by user.",
                    state.reason());
            assertEquals("WaitCondition received failed message: 'install failed' for uniqueId: setup",
                    failureReason(stack, "Wait"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aWaitConditionThatReceivesNoSignalTimesOut() {
        String stack = uniqueStackName();
        createStack(stack, waitTemplate("0", 1));
        try {
            assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
            assertEquals("WaitCondition timed out. Received 0 conditions when expecting 1",
                    failureReason(stack, "Wait"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aResourceThatDoesNotDependOnTheWaitConditionIsCreatedWhileItWaits() {
        String stack = uniqueStackName();
        createStack(stack, """
                {"Resources":{%s,
                  "Wait":{"Type":"AWS::CloudFormation::WaitCondition",
                          "Properties":{"Handle":{"Ref":"Handle"},"Timeout":"900"}},
                  "Notifier":{"Type":"AWS::SSM::Parameter",
                              "Properties":{"Name":"%s","Type":"String","Value":{"Ref":"Handle"}}}}}
                """.formatted(HANDLE, "/" + stack + "/signal-url"));
        try {
            String url = awaitWaiting(stack, "Wait");
            assertEquals("CREATE_COMPLETE", resource(stack, "Notifier").get("ResourceStatus"));

            signal(url, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"instance\",\"Data\":\"ready\"}");

            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void deletingTheStackWhileItWaitsCancelsTheWaitAndDeletesTheStack() {
        String stack = uniqueStackName();
        createStack(stack, waitTemplate("43200", 1));
        String url = awaitWaiting(stack, "Wait");

        deleteStack(stack);

        // The handle went with the stack, so a late signal is accepted and counts for nothing.
        signal(url, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"late\",\"Data\":\"x\"}");
    }

    @Test
    void anUpdateWaitsAgainOnlyWhenTheWaitConditionGetsANewHandle() {
        String stack = uniqueStackName();
        String stackId = createStack(stack, updateTemplate("Handle", "900", 1));
        try {
            signal(awaitWaiting(stack, "Wait"), "{\"Status\":\"SUCCESS\",\"UniqueId\":\"create\",\"Data\":\"v1\"}");
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");

            updateStack(stack, updateTemplate("Second", "900", 1));
            String second = awaitPhysicalId(stack, "Second");
            assertEquals("UPDATE_IN_PROGRESS", stackStatus(stack));
            signal(second, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"update\",\"Data\":\"v2\"}");
            CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE");
            assertEquals("{\"update\":\"v2\"}", outputs(stack).get("Data"));
            assertEquals(stackId + "/Second", resource(stack, "Wait").get("PhysicalResourceId"));

            // A wait on the same handle would time out at once, one signal short of two.
            updateStack(stack, updateTemplate("Second", "0", 2));
            CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE");
            assertEquals("{\"update\":\"v2\"}", outputs(stack).get("Data"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aWaitConditionWhoseSignallerWaitsOnAnotherOneWaitsAfterIt() {
        String stack = uniqueStackName();
        createStack(stack, """
                {"Resources":{
                  "FirstHandle":{"Type":"AWS::CloudFormation::WaitConditionHandle"},
                  "SecondHandle":{"Type":"AWS::CloudFormation::WaitConditionHandle"},
                  "First":{"Type":"AWS::CloudFormation::WaitCondition",
                           "Properties":{"Handle":{"Ref":"FirstHandle"},"Timeout":"900"}},
                  "Second":{"Type":"AWS::CloudFormation::WaitCondition",
                            "Properties":{"Handle":{"Ref":"SecondHandle"},"Timeout":"900"}},
                  "Notifier":{"Type":"AWS::SSM::Parameter","DependsOn":"Second",
                              "Properties":{"Name":"%s","Type":"String","Value":{"Ref":"FirstHandle"}}}}}
                """.formatted("/" + stack + "/signal-url"));
        try {
            String second = awaitPhysicalId(stack, "SecondHandle");
            awaitInProgress(stack, "Second");
            assertNotEquals("CREATE_IN_PROGRESS", resource(stack, "First").get("ResourceStatus"));

            signal(second, "{\"Status\":\"SUCCESS\",\"UniqueId\":\"second\",\"Data\":\"b\"}");
            awaitInProgress(stack, "First");
            assertEquals("CREATE_COMPLETE", resource(stack, "Notifier").get("ResourceStatus"));
            signal(awaitPhysicalId(stack, "FirstHandle"),
                    "{\"Status\":\"SUCCESS\",\"UniqueId\":\"first\",\"Data\":\"a\"}");

            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void deletingAStackWhileAStackNestedInItWaitsCancelsThatWait() {
        String stack = uniqueStackName();
        String bucket = stack + "-templates";
        given().when().put("/" + bucket).then().statusCode(200);
        given().contentType("application/json").body(waitTemplate("43200", 1))
                .when().put("/" + bucket + "/child.json").then().statusCode(200);
        try {
            createStack(stack, """
                    {"Resources":{"Child":{"Type":"AWS::CloudFormation::Stack",
                      "Properties":{"TemplateURL":"http://localhost/%s/child.json"}}}}
                    """.formatted(bucket));
            awaitWaiting(stack + "-Child", "Wait");

            deleteStack(stack);
        } finally {
            given().when().delete("/" + bucket + "/child.json");
            given().when().delete("/" + bucket);
        }
    }

    @Test
    void anUpdateThatMovedTheWaitConditionToANewHandleRollsBackToTheOldOne() {
        String stack = uniqueStackName();
        String stackId = createStack(stack, updateTemplate("Handle", "900", 1));
        try {
            signal(awaitWaiting(stack, "Wait"), "{\"Status\":\"SUCCESS\",\"UniqueId\":\"create\",\"Data\":\"v1\"}");
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");

            String failing = updateTemplate("Second", "900", 1)
                    .replace("}},\n \"Outputs\"", "}" + CfnStackWaits.failingResourceAfter("Wait") + "},\n \"Outputs\"");
            assertTrue(failing.contains("\"Later\""), failing);
            updateStack(stack, failing);
            signal(awaitPhysicalId(stack, "Second"), "{\"Status\":\"SUCCESS\",\"UniqueId\":\"update\",\"Data\":\"v2\"}");

            CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(stackId + "/Handle", resource(stack, "Wait").get("PhysicalResourceId"));
            assertEquals("{\"create\":\"v1\"}", outputs(stack).get("Data"));
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aWaitConditionUnderACreationPolicyCompletesWithoutWaiting() {
        String stack = uniqueStackName();
        createStack(stack, """
                {"Resources":{"Wait":{"Type":"AWS::CloudFormation::WaitCondition",
                  "CreationPolicy":{"ResourceSignal":{"Count":1,"Timeout":"PT5M"}}}}}
                """);
        try {
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
            assertEquals(WaitConditionCfnProvisioner.NO_SIGNALS_REASON, events(stack).stream()
                    .filter(event -> "Wait".equals(event.get("LogicalResourceId"))
                            && "CREATE_COMPLETE".equals(event.get("ResourceStatus")))
                    .map(event -> event.get("ResourceStatusReason"))
                    .findFirst().orElse(null));
        } finally {
            deleteStack(stack);
        }
    }

    private static String waitTemplate(String timeout, int count) {
        return """
                {"Resources":{%s,
                  "Wait":{"Type":"AWS::CloudFormation::WaitCondition",
                          "Properties":{"Handle":{"Ref":"Handle"},"Timeout":"%s","Count":%d}}}}
                """.formatted(HANDLE, timeout, count);
    }

    private static String updateTemplate(String handle, String timeout, int count) {
        String second = "Second".equals(handle) ? ",\"Second\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}" : "";
        return """
                {"Resources":{%s%s,
                  "Wait":{"Type":"AWS::CloudFormation::WaitCondition",
                          "Properties":{"Handle":{"Ref":"%s"},"Timeout":"%s","Count":%d}}},
                 "Outputs":{"Data":{"Value":{"Fn::GetAtt":["Wait","Data"]}}}}
                """.formatted(HANDLE, second, handle, timeout, count);
    }

    // The handle's URL, once the wait condition is waiting on it.
    private static String awaitWaiting(String stack, String waitCondition) {
        String url = awaitPhysicalId(stack, "Handle");
        awaitInProgress(stack, waitCondition);
        return url;
    }

    private static void awaitInProgress(String stack, String logicalId) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals("CREATE_IN_PROGRESS", resource(stack, logicalId).get("ResourceStatus")));
    }

    private static String awaitPhysicalId(String stack, String logicalId) {
        String[] physicalId = new String[1];
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            Map<String, String> resource = resource(stack, logicalId);
            assertEquals("CREATE_COMPLETE", resource.get("ResourceStatus"));
            physicalId[0] = resource.get("PhysicalResourceId");
        });
        return physicalId[0];
    }

    // A signal as the User Guide sends one: a PUT of the JSON with no Content-Type, to the handle URL's path on the
    // port the test reaches Floci by.
    private static void signal(String url, String body) {
        URI target = URI.create("http://localhost:" + RestAssured.port + URI.create(url).getRawPath());
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(target).PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while signalling " + url, e);
        }
    }

    private static Map<String, String> resource(String stack, String logicalId) {
        String xml = cfn("DescribeStackResources", stack).formParam("LogicalResourceId", logicalId)
                .when().post("/").then().statusCode(200).extract().asString();
        List<Map<String, String>> members = XmlParser.extractGroups(xml, "member");
        return members.isEmpty() ? Map.of() : members.get(0);
    }

    private static String failureReason(String stack, String logicalId) {
        return events(stack).stream()
                .filter(event -> logicalId.equals(event.get("LogicalResourceId"))
                        && "CREATE_FAILED".equals(event.get("ResourceStatus")))
                .map(event -> event.get("ResourceStatusReason"))
                .findFirst().orElse(null);
    }

    private static List<Map<String, String>> events(String stack) {
        String xml = cfn("DescribeStackEvents", stack).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractGroups(xml, "member");
    }

    private static Map<String, String> outputs(String stack) {
        String xml = cfn("DescribeStacks", stack).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private static String stackStatus(String stack) {
        String xml = cfn("DescribeStacks", stack).when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractFirst(xml, "StackStatus", null);
    }

    private static String createStack(String stack, String template) {
        return cfn("CreateStack", stack).formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("**.find { it.name() == 'StackId' }");
    }

    private static void updateStack(String stack, String template) {
        cfn("UpdateStack", stack).formParam("TemplateBody", template).when().post("/").then().statusCode(200);
    }

    private static void deleteStack(String stack) {
        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static RequestSpecification cfn(String action, String stack) {
        return given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("StackName", stack);
    }

    private static String uniqueStackName() {
        return "wait-condition-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
