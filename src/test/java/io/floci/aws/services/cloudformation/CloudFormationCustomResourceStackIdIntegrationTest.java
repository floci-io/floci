package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Every request CloudFormation sends a custom resource carries the {@code StackId} of the stack that
 * contains it, the value {@code Ref AWS::StackId} returns. Handlers use it to tie what they create to
 * the owning stack, so a made-up id breaks them.
 *
 * <p>The ServiceToken Lambda is mocked, as {@code SecretsManagerRotationIntegrationTest} mocks its
 * rotation Lambda, so no Docker is needed. The mock answers like a real handler: it PUTs its result to
 * the event's {@code ResponseURL}, returning the event's {@code StackId} as {@code Data}.
 */
@QuarkusTest
class CloudFormationCustomResourceStackIdIntegrationTest {

    private static final String SERVICE_TOKEN =
            "arn:aws:lambda:us-east-1:000000000000:function:stack-id-probe";

    private CustomResourceProbe probe;

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubHandler() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "stack-id-probe")
                .data(event -> Map.of("EventStackId", event.get("StackId").asString()));
    }

    @Test
    void customResourceRequestsCarryTheStacksOwnStackId() {
        String stackName = "cr-stack-id-" + Long.toString(System.nanoTime(), 36);

        String stackId = createStack(stackName, probeTemplate("1"));
        XmlPath created = awaitStackStatus(stackId, "CREATE_COMPLETE");
        assertEquals(stackId, created.getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member.StackId"));
        assertEquals(stackId, CfnRequests.output(created, "RefStackId"));
        assertEquals(stackId, CfnRequests.output(created, "EventStackId"));

        updateStack(stackName, probeTemplate("2"));
        XmlPath updated = awaitStackStatus(stackId, "UPDATE_COMPLETE");
        assertEquals(stackId, CfnRequests.output(updated, "EventStackId"));

        CfnStackWaits.deleteStackAndVerifyStatus(stackName, stackId, null);

        assertEquals(List.of("Create", "Update", "Delete"),
                probe.events().stream().map(e -> e.get("RequestType").asString()).toList());
        for (JsonNode event : probe.events()) {
            assertEquals(stackId, event.get("StackId").asString(), event.toString());
        }
        // What a handler compares: the property built from Ref AWS::StackId against the event.
        assertEquals(probe.events().get(0).get("StackId").asString(),
                probe.events().get(0).get("ResourceProperties").get("OwningStackArn").asString());
    }

    @Test
    void customResourceInANestedStackGetsTheNestedStacksStackId() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cr-stack-id-templates-" + suffix;
        String childKey = "child-" + suffix + ".json";
        given().when().put("/" + bucket).then().statusCode(200);
        given().contentType("application/json").body(probeTemplate("1"))
        .when().put("/" + bucket + "/" + childKey).then().statusCode(200);

        String parentTemplate = """
                {
                  "Resources": {
                    "Child": {
                      "Type": "AWS::CloudFormation::Stack",
                      "Properties": {"TemplateURL": "http://localhost/%s/%s"}
                    }
                  },
                  "Outputs": {
                    "ChildStackId": {"Value": {"Ref": "Child"}},
                    "ChildEventStackId": {"Value": {"Fn::GetAtt": ["Child", "Outputs.EventStackId"]}}
                  }
                }
                """.formatted(bucket, childKey);
        String parentName = "cr-nested-stack-id-" + suffix;
        String parentStackId = createStack(parentName, parentTemplate);
        String childStackId;
        try (AutoCloseable parentCleanup = () -> CfnStackWaits.deleteStackAndVerifyStatus(parentName, parentStackId, null)) {
            XmlPath parent = awaitStackStatus(parentStackId, "CREATE_COMPLETE");

            childStackId = CfnRequests.output(parent, "ChildStackId");
            assertNotEquals(parentStackId, childStackId);
            assertEquals(childStackId, CfnRequests.output(parent, "ChildEventStackId"));
            XmlPath child = awaitStackStatus(childStackId, "CREATE_COMPLETE");
            assertEquals(childStackId, CfnRequests.output(child, "RefStackId"));
            assertEquals(1, probe.events().size());
            assertEquals(childStackId, probe.events().get(0).get("StackId").asString());
        }

        CfnStackWaits.awaitStatus(childStackId, "DELETE_COMPLETE");
        assertEquals(List.of("Create", "Delete"),
                probe.events().stream().map(event -> event.get("RequestType").asString()).toList());
        assertEquals(childStackId, probe.events().get(1).get("StackId").asString());
    }

    private static String probeTemplate(String revision) {
        return """
                {
                  "Resources": {
                    "Probe": {
                      "Type": "Custom::StackIdProbe",
                      "Properties": {
                        "ServiceToken": "%s",
                        "OwningStackArn": {"Ref": "AWS::StackId"},
                        "Revision": "%s"
                      }
                    }
                  },
                  "Outputs": {
                    "EventStackId": {"Value": {"Fn::GetAtt": ["Probe", "EventStackId"]}},
                    "RefStackId": {"Value": {"Ref": "AWS::StackId"}}
                  }
                }
                """.formatted(SERVICE_TOKEN, revision);
    }

    private static String createStack(String stackName, String template) {
        String xml = cfn(Map.of("Action", "CreateStack", "StackName", stackName, "TemplateBody", template));
        return XmlParser.extractFirst(xml, "StackId", null);
    }

    private static void updateStack(String stackName, String template) {
        cfn(Map.of("Action", "UpdateStack", "StackName", stackName, "TemplateBody", template));
    }

    private static XmlPath awaitStackStatus(String stackId, String status) {
        CfnStackWaits.awaitStatus(stackId, status);
        return CfnRequests.describe(stackId, null);
    }

    private static String cfn(Map<String, String> params) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .formParams(params)
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract().asString();
    }
}
