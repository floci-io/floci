package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.AccessLogSettings;
import software.amazon.awssdk.services.apigateway.model.MethodSetting;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An AWS::ApiGateway::Stage updated through a stack: in place, rolled back, moved by a new name or API, deleted. */
@QuarkusTest
class ApiGatewayStageCfnUpdateIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }
    @Test
    void anInPlaceUpdateKeepsOutOfBandVariablesAndRollsBackAndDropsDescription() {
        String stack = "apigw-cfn-stage-inplace-it";
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        try {
            CfnStackWaits.createStack(cf, stack, inStack("D1", "\"Description\":\"a\"", ""), "CREATE_COMPLETE");
            String apiId = physicalId(cf, stack, "Api");
            String d2 = physicalId(cf, stack, "D2");
            given().contentType("application/json")
                    .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/variables/k\",\"value\":\"v\"}]}")
                    .when().patch("/restapis/" + apiId + "/stages/prod").then().statusCode(200);

            CfnStackWaits.updateStack(cf, stack, inStack("D2", "\"Description\":\"b\"", ""), "UPDATE_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("deploymentId", equalTo(d2)).body("description", equalTo("b"))
                    .body("variables.k", equalTo("v"));

            CfnStackWaits.updateStack(cf, stack, inStack("D1", "\"Description\":\"c\"",
                    CfnStackWaits.failingResourceAfter("Stage")), "UPDATE_ROLLBACK_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("deploymentId", equalTo(d2)).body("description", equalTo("b"));

            CfnStackWaits.updateStack(cf, stack, inStack("D2", "", ""), "UPDATE_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("deploymentId", equalTo(d2)).body("description", nullValue());
        } finally {
            CfnStackWaits.deleteStack(cf, stack);
            cf.close();
        }
    }

    @Test
    void aChangedStageNameOrRestApiIdMovesTheStageAndDeleteRemovesIt() {
        String stack = "apigw-cfn-stage-replace-it";
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        String stackId = stack;
        try {
            String[] a = outsideApi("stage-a");
            String[] b = outsideApi("stage-b");
            stackId = CfnStackWaits.createStack(cf, stack, outside(a, "prod"), "CREATE_COMPLETE").stackId();

            CfnStackWaits.updateStack(cf, stack, outside(a, "beta"), "UPDATE_COMPLETE");
            given().when().get("/restapis/" + a[0] + "/stages/beta").then().statusCode(200);
            given().when().get("/restapis/" + a[0] + "/stages/prod").then().statusCode(404);
            String oldId = physicalId(cf, stack, "Stage");
            CfnStackWaits.updateStack(cf, stack, outside(b, "beta"), "UPDATE_COMPLETE");
            given().when().get("/restapis/" + b[0] + "/stages/beta").then().statusCode(200);
            given().when().get("/restapis/" + a[0] + "/stages/beta").then().statusCode(404);
            List<StackEvent> stageEvents = cf.describeStackEvents(r -> r.stackName(stack)).stackEvents().reversed()
                    .stream().filter(e -> "Stage".equals(e.logicalResourceId())).toList();
            List<StackEvent> tail = stageEvents.subList(stageEvents.size() - 3, stageEvents.size());
            assertEquals(List.of("UPDATE_COMPLETE", "DELETE_IN_PROGRESS", "DELETE_COMPLETE"),
                    tail.stream().map(StackEvent::resourceStatusAsString).toList());
            assertEquals(oldId, tail.get(2).physicalResourceId());

            CfnStackWaits.deleteStack(cf, stackId);
            given().when().get("/restapis/" + b[0] + "/stages/beta").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(cf, stackId);
            cf.close();
        }
    }

    @Test
    void aMovedStageIsRetainedByUpdateReplacePolicyAndRolledBackWhenTheUpdateFails() {
        String stack = "apigw-cfn-stage-retain-it";
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        String retain = "\"UpdateReplacePolicy\":\"Retain\",";
        try {
            String[] a = outsideApi("stage-ra");
            String[] b = outsideApi("stage-rb");
            CfnStackWaits.createStack(cf, stack, outside(a, "prod", retain, "\"Description\":\"old\",", ""),
                    "CREATE_COMPLETE");
            CfnStackWaits.updateStack(cf, stack, outside(b, "prod", retain, "\"Description\":\"old\",", ""),
                    "UPDATE_COMPLETE");
            given().when().get("/restapis/" + a[0] + "/stages/prod").then().statusCode(200);
            given().when().get("/restapis/" + b[0] + "/stages/prod").then().statusCode(200);

            CfnStackWaits.updateStack(cf, stack, outside(a, "prod", retain, "", ""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("Resource of type 'AWS::ApiGateway::Stage' with identifier 'RestApiId: " + a[0]
                    + " StageName: prod' already exists.", CfnStackWaits.failedResourceReason(stack));

            given().when().delete("/restapis/" + a[0] + "/stages/prod").then().statusCode(202);
            CfnStackWaits.updateStack(cf, stack, outside(a, "prod", "", "", CfnStackWaits.failingResourceAfter("Stage")),
                    "UPDATE_ROLLBACK_COMPLETE");
            given().when().get("/restapis/" + b[0] + "/stages/prod").then().statusCode(200)
                    .body("description", equalTo("old"));
            given().when().get("/restapis/" + a[0] + "/stages/prod").then().statusCode(404);
        } finally {
            CfnStackWaits.deleteStack(cf, stack);
            cf.close();
        }
    }

    @Test
    void stackAccessLogsUpdateDropAndRollBackThroughTheSdk() {
        String stack = "stage-logs";
        String arn = "arn:aws:logs:us-east-1:000000000000:log-group:stage-logs";
        String format = "$context.requestId";
        String updated = format + " $context.status";
        String logs = "\"AccessLogSetting\":{\"DestinationArn\":\"" + arn + "\",\"Format\":\"" + format + "\"}";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, inStack("D1", logs, ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                assertEquals(AccessLogSettings.builder().destinationArn(arn).format(format).build(), logs(api, apiId));
                String formatOnly = """
                        "AccessLogSetting":{"Format":"%s","DestinationArn":{"Fn::If":["Never","%s",
                        {"Ref":"AWS::NoValue"}]}}
                        """.formatted(updated, arn);
                String conditional = inStack("D1", formatOnly, "").replace("\"Resources\":",
                        "\"Conditions\":{\"Never\":{\"Fn::Equals\":[\"yes\",\"no\"]}},\"Resources\":");
                CfnStackWaits.updateStack(cf, stack, conditional, "UPDATE_COMPLETE");
                assertEquals(AccessLogSettings.builder().format(updated).build(), logs(api, apiId));
                api.updateStage(r -> r.restApiId(apiId).stageName("prod").patchOperations(PatchOperation.builder()
                        .op(Op.REPLACE).path("/accessLogSettings/destinationArn").value(arn).build()));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", "", CfnStackWaits.failingResourceAfter("Stage")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(AccessLogSettings.builder().destinationArn(arn).format(updated).build(), logs(api, apiId));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", "", ""), "UPDATE_COMPLETE");
                assertEquals(AccessLogSettings.builder().destinationArn(arn).build(), logs(api, apiId));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", logs, CfnStackWaits.failingResourceAfter("Stage")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(AccessLogSettings.builder().destinationArn(arn).build(), logs(api, apiId));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", logs, ""), "UPDATE_COMPLETE");
                CfnStackWaits.updateStack(cf, stack, inStack("D1", "", ""), "UPDATE_COMPLETE");
                assertNull(logs(api, apiId));
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void stackVariablesAreAppliedDroppedAndRolledBack() {
        String stack = "apigw-cfn-stage-variables-it";
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        try {
            CfnStackWaits.createStack(cf, stack,
                    inStack("D1", "\"Variables\":{\"env\":\"dev\",\"old\":\"1\"}", ""), "CREATE_COMPLETE");
            String apiId = physicalId(cf, stack, "Api");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("variables.env", equalTo("dev")).body("variables.old", equalTo("1"));
            given().contentType("application/json")
                    .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/variables/k\",\"value\":\"v\"}]}")
                    .when().patch("/restapis/" + apiId + "/stages/prod").then().statusCode(200);

            CfnStackWaits.updateStack(cf, stack, inStack("D1", "\"Variables\":{\"env\":\"prod\"}", ""),
                    "UPDATE_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("variables.env", equalTo("prod")).body("variables.old", nullValue())
                    .body("variables.k", equalTo("v"));

            CfnStackWaits.updateStack(cf, stack, inStack("D1", "\"Variables\":{\"env\":\"next\",\"added\":\"2\"}",
                    CfnStackWaits.failingResourceAfter("Stage")), "UPDATE_ROLLBACK_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("variables.env", equalTo("prod")).body("variables.added", nullValue());

            CfnStackWaits.updateStack(cf, stack, inStack("D1", "", ""), "UPDATE_COMPLETE");
            given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200)
                    .body("variables.env", nullValue()).body("variables.k", equalTo("v"));
        } finally {
            try {
                CfnStackWaits.deleteStack(cf, stack);
            } finally {
                cf.close();
            }
        }
    }

    @Test
    void aDeploymentsStageDescriptionSetsTheVariablesOfItsStage() {
        String stack = "apigw-cfn-stage-inline-variables-it";
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        String inline = """
                ,"Inline":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"M","Properties":{"RestApiId":{"Ref":"Api"},
                  "StageName":"inline","StageDescription":{"Variables":{"env":"dev"}}}}""";
        try {
            CfnStackWaits.createStack(cf, stack, inStack("D1", "", inline), "CREATE_COMPLETE");
            given().when().get("/restapis/" + physicalId(cf, stack, "Api") + "/stages/inline").then().statusCode(200)
                    .body("variables.env", equalTo("dev"));
        } finally {
            try {
                CfnStackWaits.deleteStack(cf, stack);
            } finally {
                cf.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"a/b\":\"dev\"", "\"env\":\"two words\"", "\"env\":\"\""})
    void aVariableApiGatewayRefusesFailsTheDeploymentAndLeavesNone(String variable) {
        String stack = "apigw-cfn-stage-refused-variable-" + Long.toString(System.nanoTime(), 36);
        CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        try {
            String apiId = outsideApi("stage-refused")[0];
            int deployments = deploymentCount(apiId);
            CfnStackWaits.createStack(cf, stack, """
                    {"Resources":{"D":{"Type":"AWS::ApiGateway::Deployment","Properties":{"RestApiId":"%s",
                      "StageName":"inline","StageDescription":{"Variables":{%s}}}}}}
                    """.formatted(apiId, variable), "ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack).startsWith("Invalid stage variable "));
            assertEquals(deployments, deploymentCount(apiId));
        } finally {
            try {
                CfnStackWaits.deleteStack(cf, stack);
            } finally {
                cf.close();
            }
        }
    }

    private static int deploymentCount(String apiId) {
        return given().when().get("/restapis/" + apiId + "/deployments").then().statusCode(200)
                .extract().path("item.size()");
    }

    private static AccessLogSettings logs(ApiGatewayClient api, String apiId) {
        return api.getStage(r -> r.restApiId(apiId).stageName("prod")).accessLogSettings();
    }

    @Test
    void stackUpdatesAndRollsBackStageMethodSettingsThroughTheSdk() {
        String stack = "stage-method-settings";
        String settings = """
                "MethodSettings":[{"ResourcePath":"/*","HttpMethod":"*",
                    "MetricsEnabled":true,"LoggingLevel":"INFO","ThrottlingBurstLimit":999,"ThrottlingRateLimit":4.5},
                    {"ResourcePath":"/","HttpMethod":"GET","CachingEnabled":true},
                    {"ResourcePath":"/~1pets~1owners","HttpMethod":"GET","CacheTtlInSeconds":30}]
                """;
        String updated = """
                "MethodSettings":[{"ResourcePath":"/*","HttpMethod":"*","MetricsEnabled":false}]
                """;
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, inStack("D1", settings, ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                Map<String, MethodSetting> created = methodSettings(api, apiId);
                MethodSetting setting = created.get("*/*");
                assertNotNull(setting);
                assertTrue(setting.metricsEnabled());
                assertEquals("INFO", setting.loggingLevel());
                assertEquals(999, setting.throttlingBurstLimit());
                assertEquals(4.5, setting.throttlingRateLimit());
                assertTrue(created.get("~1/GET").cachingEnabled());
                assertEquals(30, created.get("~1pets~1owners/GET").cacheTtlInSeconds());

                api.updateStage(r -> r.restApiId(apiId).stageName("prod").patchOperations(
                        PatchOperation.builder().op(Op.REPLACE).path("/*/*/logging/dataTrace").value("true").build(),
                        PatchOperation.builder().op(Op.REPLACE).path("/~1external/POST/metrics/enabled").value("true").build()));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", updated, ""), "UPDATE_COMPLETE");
                Map<String, MethodSetting> changed = methodSettings(api, apiId);
                assertEquals(2, changed.size());
                assertFalse(changed.get("*/*").metricsEnabled());
                // The fields the update drops keep their values, as AWS keeps them.
                assertEquals("INFO", changed.get("*/*").loggingLevel());
                assertEquals(999, changed.get("*/*").throttlingBurstLimit());
                assertEquals(4.5, changed.get("*/*").throttlingRateLimit());
                assertTrue(changed.get("*/*").dataTraceEnabled());
                assertTrue(changed.get("~1external/POST").metricsEnabled());

                CfnStackWaits.updateStack(cf, stack,
                        inStack("D1", settings, CfnStackWaits.failingResourceAfter("Stage")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(changed, methodSettings(api, apiId));
                CfnStackWaits.updateStack(cf, stack, inStack("D1", "", ""), "UPDATE_COMPLETE");
                assertEquals(Map.of("~1external/POST", changed.get("~1external/POST")), methodSettings(api, apiId));
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    private static Map<String, MethodSetting> methodSettings(ApiGatewayClient api, String apiId) {
        return api.getStage(r -> r.restApiId(apiId).stageName("prod")).methodSettings();
    }

    /** An API made outside any stack with a method and a deployment: its id and the deployment id. */
    private static String[] outsideApi(String name) {
        String apiId = given().contentType("application/json").body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources").then().extract().path("item[0].id");
        String method = "/restapis/" + apiId + "/resources/" + rootId + "/methods/GET";
        given().contentType("application/json").body("{\"authorizationType\":\"NONE\"}")
                .when().put(method).then().statusCode(201);
        given().contentType("application/json").body("{\"type\":\"MOCK\"}")
                .when().put(method + "/integration").then().statusCode(201);
        String deploymentId = given().contentType("application/json").body("{}")
                .when().post("/restapis/" + apiId + "/deployments").then().statusCode(201).extract().path("id");
        return new String[] {apiId, deploymentId};
    }

    private static String outside(String[] api, String stageName) {
        return outside(api, stageName, "", "", "");
    }

    /** {@code attributes} sit on the stage resource itself, {@code properties} (each ending in a comma) lead its properties. */
    private static String outside(String[] api, String stageName, String attributes, String properties,
            String later) {
        return """
                {"Resources":{"Stage":{"Type":"AWS::ApiGateway::Stage",%s"Properties":{%s
                  "RestApiId":"%s","StageName":"%s","DeploymentId":"%s"}}%s}}
                """.formatted(attributes, properties, api[0], stageName, api[1], later);
    }

    /** One API with a method, deployments D1 and D2 and a stage prod on {@code deployment}; {@code extra} are its properties. */
    private static String inStack(String deployment, String extra, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-stage"}},
                  "M":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"NONE","Integration":{"Type":"MOCK"}}},
                  "D1":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"M","Properties":{"RestApiId":{"Ref":"Api"}}},
                  "D2":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"M","Properties":{"RestApiId":{"Ref":"Api"}}},
                  "Stage":{"Type":"AWS::ApiGateway::Stage","Properties":{"RestApiId":{"Ref":"Api"},
                    "StageName":"prod","DeploymentId":{"Ref":"%s"}%s}}%s}}
                """.formatted(deployment, extra.isEmpty() ? "" : "," + extra, later);
    }
}
