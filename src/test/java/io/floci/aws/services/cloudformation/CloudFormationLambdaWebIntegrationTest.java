package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambdaweb.LambdaWebCodeBuckets;
import io.floci.aws.services.lambdaweb.LambdaWebRoles;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack with the three Web Function types against the real service: {@code Ref} is each ARN,
 * {@code Fn::GetAtt} exposes the attributes the registry schemas declare, a changed revision is
 * replaced and its predecessor deleted once the update commits, and deleting the stack removes the
 * function.
 */
@QuarkusTest
class CloudFormationLambdaWebIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String BUCKET = "cfn-web-code";
    private static final String PROBE_TOKEN = "arn:aws:lambda:us-east-1:000000000000:function:cfn-web-regional-probe";

    @InjectMock
    LambdaService lambdaService;

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @Test
    void samWebFunctionRoutesItsEndpointToTheGeneratedRevision() {
        String name = "sam-web-" + Long.toString(System.nanoTime(), 36);
        LambdaWebCodeBuckets.create(s3Service, name);
        String version = s3Service.putObject(name, "app.zip", LambdaCodeFixtures.nodeJsZip(""),
                "application/zip", Map.of()).getVersionId();
        String template = """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  App:
                    Type: AWS::Serverless::WebFunction
                    Properties:
                      Runtime: nodejs24.x
                      CodeUri: s3://%s/app.zip
                      AuthType: ApplicationManaged
                      EndpointName: live
                Outputs:
                  Domain:
                    Value: !GetAtt AppEndpoint.DomainName
                  Revision:
                    Value: !GetAtt AppRevision.RevisionId
                  Role:
                    Value: !GetAtt AppRole.Arn
                """.formatted(name);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            client.createStack(request -> request.stackName(name).templateBody(template)
                    .capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_AUTO_EXPAND));
            try {
                Stack stack = CfnStackWaits.awaitStatus(client, name, "CREATE_COMPLETE");
                String functionName = "App-" + stack.stackId().split("/")[2].substring(0, 8);
                String domain = CfnStackWaits.output(stack, "Domain");
                assertTrue(domain.matches("[a-z0-9]{16}\\.001\\.lambda-web\\.us-east-1\\..+"), domain);
                String revision = CfnStackWaits.output(stack, "Revision");
                given().when().get("/2025-03-07/web-functions/" + functionName + "/endpoints/live")
                        .then().statusCode(200)
                        .body("domainName", equalTo(domain))
                        .body("revisionWeights[0].revisionId", equalTo(revision))
                        .body("revisionWeights[0].weight", equalTo(100));
                given().when().get("/2025-03-07/web-functions/" + functionName + "/revisions/" + revision)
                        .then().statusCode(200)
                        .body("serviceConfig.executionRoleArn", equalTo(CfnStackWaits.output(stack, "Role")));
            } finally {
                CfnStackWaits.deleteStack(client, name);
            }
        } finally {
            s3Service.deleteObject(name, "app.zip", version);
            s3Service.deleteBucket(name);
        }
    }

    @Test
    void stackProvisionsFunctionRevisionAndEndpoint() {
        LambdaWebRoles.trustLambda(iamService, "arn:aws:iam::000000000000:role/cfn-web");
        LambdaWebCodeBuckets.create(s3Service, BUCKET);
        s3Service.putObject(BUCKET, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        String suffix = Long.toString(System.nanoTime(), 36);
        String functionName = "cfn-web-" + suffix;
        String stackName = "cfn-web-stack-" + suffix;
        String functionArn = "arn:aws:lambda:us-east-1:000000000000:web-function/" + functionName;

        cloudFormation(stackName, "CreateStack", template(functionName, 30));
        Map<String, String> created = outputs(describeStacks(stackName, "CREATE_COMPLETE"));
        assertEquals(functionArn, created.get("FnRef"));
        assertEquals(functionArn, created.get("FnArn"));
        assertEquals("Active", created.get("FnState"));
        String revisionId = created.get("RevId");
        assertTrue(revisionId.matches("rev-[a-z0-9]{5}"), revisionId);
        assertEquals(functionArn + "/revision/" + revisionId, created.get("RevRef"));
        assertEquals(created.get("RevRef"), created.get("RevArn"));
        assertEquals("Active", created.get("RevState"));
        assertEquals(functionArn + "/endpoint/prod", created.get("EpRef"));
        assertEquals(created.get("EpRef"), created.get("EpArn"));
        assertTrue(created.get("EpDomain").matches("[a-z0-9]{16}\\.001\\.lambda-web\\.us-east-1\\..+"), created.get("EpDomain"));
        assertEquals("Active", created.get("EpState"));

        given().when().get("/2025-03-07/web-functions/" + functionName + "/endpoints/prod")
                .then().statusCode(200)
                .body("authType", equalTo("ApplicationManaged"))
                .body("revisionWeights[0].revisionId", equalTo(revisionId))
                .body("revisionWeights[0].weight", equalTo(100));
        given().when().get("/2025-03-07/tags/" + functionArn)
                .then().statusCode(200)
                .body("Tags.env", equalTo("probe"));

        // A changed timeout replaces the revision; the endpoint follows and the old revision is deleted.
        cloudFormation(stackName, "UpdateStack", template(functionName, 45));
        Map<String, String> updated = outputs(describeStacks(stackName, "UPDATE_COMPLETE"));
        String newRevisionId = updated.get("RevId");
        assertNotEquals(revisionId, newRevisionId);
        assertEquals(functionArn + "/endpoint/prod", updated.get("EpRef"), "the endpoint keeps its identity");
        await().untilAsserted(() -> given().contentType("application/json").body("{}")
                .when().post("/2025-03-07/web-functions/" + functionName + "/list-revisions")
                .then().statusCode(200)
                .body("revisions", hasSize(1))
                .body("revisions[0].revisionId", equalTo(newRevisionId)));
        given().when().get("/2025-03-07/web-functions/" + functionName + "/revisions/" + newRevisionId)
                .then().statusCode(200)
                .body("serviceConfig.timeoutSeconds", equalTo(45));

        // A failure after the next replacement rolls the endpoint back to this revision and deletes the replacement.
        cloudFormation(stackName, "UpdateStack", template(functionName, 60, BAD_REVISION));
        await().untilAsserted(() -> describeStacks(stackName, "UPDATE_ROLLBACK_COMPLETE"));
        given().when().get("/2025-03-07/web-functions/" + functionName + "/endpoints/prod")
                .then().statusCode(200)
                .body("revisionWeights[0].revisionId", equalTo(newRevisionId));
        await().untilAsserted(() -> given().contentType("application/json").body("{}")
                .when().post("/2025-03-07/web-functions/" + functionName + "/list-revisions")
                .then().statusCode(200)
                .body("revisions", hasSize(1))
                .body("revisions[0].revisionId", equalTo(newRevisionId)));

        cloudFormation(stackName, "DeleteStack", null);
        await().untilAsserted(() -> given().when().get("/2025-03-07/web-functions/" + functionName)
                .then().statusCode(404));
    }

    @Test
    void aRevisionOnCodeThatIsNotAZipFailsItsResource() {
        LambdaWebRoles.trustLambda(iamService, "arn:aws:iam::000000000000:role/cfn-web");
        LambdaWebCodeBuckets.create(s3Service, BUCKET);
        s3Service.putObject(BUCKET, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        s3Service.putObject(BUCKET, "notzip.zip", "this is not a zip\n".getBytes(StandardCharsets.UTF_8),
                "application/zip", Map.of());
        String suffix = Long.toString(System.nanoTime(), 36);
        String functionName = "cfn-web-bad-" + suffix;
        String stackName = "cfn-web-bad-stack-" + suffix;
        String notZip = template(functionName, 30).replace("\"app.zip\"", "\"notzip.zip\"");

        cloudFormation(stackName, "CreateStack", notZip);
        await().untilAsserted(() -> describeStacks(stackName, "ROLLBACK_COMPLETE"));
        stackEvents(stackName).body(containsString(
                "<ResourceStatusReason>Failed to read zip file: zip: not a valid zip file</ResourceStatusReason>"));
        given().when().get("/2025-03-07/web-functions/" + functionName).then().statusCode(404);
        cloudFormation(stackName, "DeleteStack", null);

        // A replacement on such code fails the update, and the rollback deletes it.
        String updatedStack = stackName + "-update";
        cloudFormation(updatedStack, "CreateStack", template(functionName, 30));
        String revisionId = outputs(describeStacks(updatedStack, "CREATE_COMPLETE")).get("RevId");
        cloudFormation(updatedStack, "UpdateStack", notZip);
        await().untilAsserted(() -> describeStacks(updatedStack, "UPDATE_ROLLBACK_COMPLETE"));
        given().contentType("application/json").body("{}")
                .when().post("/2025-03-07/web-functions/" + functionName + "/list-revisions")
                .then().statusCode(200)
                .body("revisions", hasSize(1))
                .body("revisions[0].revisionId", equalTo(revisionId));

        cloudFormation(updatedStack, "DeleteStack", null);
        await().untilAsserted(() -> given().when().get("/2025-03-07/web-functions/" + functionName)
                .then().statusCode(404));
    }

    @Test
    void aCustomResourceIsGivenRegionalEndpointsAsAnObject() {
        LambdaWebRoles.trustLambda(iamService, "arn:aws:iam::000000000000:role/cfn-web");
        LambdaWebCodeBuckets.create(s3Service, BUCKET);
        s3Service.putObject(BUCKET, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        String suffix = Long.toString(System.nanoTime(), 36);
        String functionName = "cfn-web-probe-" + suffix;
        String stackName = "cfn-web-probe-stack-" + suffix;
        CustomResourceProbe handler = CustomResourceProbe.stub(lambdaService, PROBE_TOKEN, "regional-probe");
        String probe = """
                "Probe": {
                  "Type": "Custom::Probe",
                  "Properties": {"ServiceToken": "%s", "Value": {"Fn::GetAtt": ["Ep", "RegionalEndpoints"]}}
                },
                """.formatted(PROBE_TOKEN);

        cloudFormation(stackName, "CreateStack", template(functionName, 30, probe));
        await().untilAsserted(() -> describeStacks(stackName, "CREATE_COMPLETE"));
        String revisionId = outputs(describeStacks(stackName, "CREATE_COMPLETE")).get("RevId");
        JsonNode value = handler.request("Create").path("ResourceProperties").path("Value");
        assertEquals(List.of("us-east-1"), value.properties().stream().map(Map.Entry::getKey).toList());
        JsonNode home = value.path("us-east-1");
        assertEquals(List.of("AuthType", "RevisionWeights", "State", "StateReason"),
                home.properties().stream().map(Map.Entry::getKey).toList());
        assertEquals("ApplicationManaged", home.path("AuthType").asString());
        assertEquals(revisionId, home.path("RevisionWeights").path(0).path("RevisionId").asString());
        // The custom resource stringifies every scalar it is given, so the weight is compared as text.
        assertEquals("100", home.path("RevisionWeights").path(0).path("Weight").asString());
        assertEquals("Active", home.path("State").asString());
        assertEquals("The endpoint is active in the region.", home.path("StateReason").asString());

        cloudFormation(stackName, "DeleteStack", null);
        await().untilAsserted(() -> given().when().get("/2025-03-07/web-functions/" + functionName)
                .then().statusCode(404));
    }

    @Test
    void regionalEndpointsIsAnObjectThatAnOutputCannotHold() {
        LambdaWebRoles.trustLambda(iamService, "arn:aws:iam::000000000000:role/cfn-web");
        LambdaWebCodeBuckets.create(s3Service, BUCKET);
        s3Service.putObject(BUCKET, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        String suffix = Long.toString(System.nanoTime(), 36);
        String functionName = "cfn-web-regional-" + suffix;
        String stackName = "cfn-web-regional-stack-" + suffix;
        String state = "\"EpState\": {\"Value\": {\"Fn::GetAtt\": [\"Ep\", \"State\"]}}";

        cloudFormation(stackName, "CreateStack", template(functionName, 30).replace(state,
                state + ", \"EpRegional\": {\"Value\": {\"Fn::GetAtt\": [\"Ep\", \"RegionalEndpoints\"]}}"));
        await().untilAsserted(() -> describeStacks(stackName, "ROLLBACK_COMPLETE"));
        stackEvents(stackName).body(containsString("Template format error: Every Value member must be a string."));
        given().when().get("/2025-03-07/web-functions/" + functionName).then().statusCode(404);
        cloudFormation(stackName, "DeleteStack", null);
    }

    private static ValidatableResponse stackEvents(String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200);
    }

    /** A revision whose code object does not exist, created after the endpoint, so the update fails there. */
    private static final String BAD_REVISION = """
            "Bad": {
              "Type": "AWS::Lambda::WebFunctionRevision",
              "DependsOn": ["Ep"],
              "Properties": {
                "FunctionName": {"Ref": "Fn"},
                "BuildConfig": {
                  "CodeConfig": {"S3Object": {"Bucket": "%s", "Key": "missing.zip"}},
                  "RuntimeConfig": {"Runtime": "nodejs24.x"}
                },
                "ServiceConfig": {"ExecutionRoleArn": "arn:aws:iam::000000000000:role/cfn-web"}
              }
            },
            """.formatted(BUCKET);

    private static String template(String functionName, int timeoutSeconds) {
        return template(functionName, timeoutSeconds, "");
    }

    private static String template(String functionName, int timeoutSeconds, String extraResources) {
        return """
                {
                  "Resources": {
                    "Fn": {
                      "Type": "AWS::Lambda::WebFunction",
                      "Properties": {"FunctionName": "%s", "Tags": [{"Key": "env", "Value": "probe"}]}
                    },
                    "Rev": {
                      "Type": "AWS::Lambda::WebFunctionRevision",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "Description": "cfn revision",
                        "BuildConfig": {
                          "CodeConfig": {"S3Object": {"Bucket": "%s", "Key": "app.zip"}},
                          "RuntimeConfig": {"Runtime": "nodejs24.x"}
                        },
                        "ServiceConfig": {
                          "ExecutionRoleArn": "arn:aws:iam::000000000000:role/cfn-web",
                          "TimeoutSeconds": %d
                        }
                      }
                    },
                    %s"Ep": {
                      "Type": "AWS::Lambda::WebFunctionEndpoint",
                      "Properties": {
                        "FunctionName": {"Ref": "Fn"},
                        "EndpointName": "prod",
                        "EndpointType": "HomeRegion",
                        "AuthType": "ApplicationManaged",
                        "RevisionWeights": [{"RevisionId": {"Fn::GetAtt": ["Rev", "RevisionId"]}, "Weight": 100}]
                      }
                    }
                  },
                  "Outputs": {
                    "FnRef": {"Value": {"Ref": "Fn"}},
                    "FnArn": {"Value": {"Fn::GetAtt": ["Fn", "FunctionArn"]}},
                    "FnState": {"Value": {"Fn::GetAtt": ["Fn", "State"]}},
                    "RevRef": {"Value": {"Ref": "Rev"}},
                    "RevArn": {"Value": {"Fn::GetAtt": ["Rev", "RevisionArn"]}},
                    "RevId": {"Value": {"Fn::GetAtt": ["Rev", "RevisionId"]}},
                    "RevState": {"Value": {"Fn::GetAtt": ["Rev", "State"]}},
                    "EpRef": {"Value": {"Ref": "Ep"}},
                    "EpArn": {"Value": {"Fn::GetAtt": ["Ep", "EndpointArn"]}},
                    "EpDomain": {"Value": {"Fn::GetAtt": ["Ep", "DomainName"]}},
                    "EpState": {"Value": {"Fn::GetAtt": ["Ep", "State"]}}
                  }
                }
                """.formatted(functionName, BUCKET, timeoutSeconds, extraResources);
    }

    private static void cloudFormation(String stackName, String action, String templateBody) {
        if (templateBody == null) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stackName)
            .when().post("/").then().statusCode(200);
            return;
        }
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", templateBody)
        .when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stackName, String expectedStatus) {
        assertEquals(expectedStatus, CfnStackWaits.awaitTerminal(stackName, CFN_AUTH).status());
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static Map<String, String> outputs(String describeStacksXml) {
        return XmlParser.extractPairs(describeStacksXml, "Outputs", "OutputKey", "OutputValue");
    }
}
