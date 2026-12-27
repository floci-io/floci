package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class ApiGatewayMethodCredentialsCfnRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {
              "Resources": {
                "RoleA": {"Type": "AWS::IAM::Role", "Properties": {
                  "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                    "Effect": "Allow", "Principal": {"Service": "apigateway.amazonaws.com"},
                    "Action": "sts:AssumeRole"}]}}},
                "RoleB": {"Type": "AWS::IAM::Role", "Properties": {
                  "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                    "Effect": "Allow", "Principal": {"Service": "apigateway.amazonaws.com"},
                    "Action": "sts:AssumeRole"}]}}},
                "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "cfn-method-rollback"}},
                "Method": {"Type": "AWS::ApiGateway::Method", "Properties": {
                  "RestApiId": {"Ref": "Api"},
                  "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]},
                  "HttpMethod": "POST", "AuthorizationType": "NONE",
                  "Integration": {"Type": "AWS", "IntegrationHttpMethod": "POST",
                    "Uri": "arn:aws:apigateway:us-east-1:sqs:action/SendMessage",
                    "Credentials": {"Fn::GetAtt": ["%s", "Arn"]}}}}%s
              },
              "Outputs": {
                "ApiId": {"Value": {"Ref": "Api"}},
                "RootId": {"Value": {"Fn::GetAtt": ["Api", "RootResourceId"]}},
                "RoleAArn": {"Value": {"Fn::GetAtt": ["RoleA", "Arn"]}},
                "RoleBArn": {"Value": {"Fn::GetAtt": ["RoleB", "Arn"]}}
              }
            }
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void failedUpdateRestoresThePreviousMethodIntegrationRole() {
        String stack = "cfn-method-rollback-" + UUID.randomUUID();
        try {
            stackAction(stack, "CreateStack", TEMPLATE.formatted("RoleA", ""));
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");
            Map<String, String> outputs = outputs(stack);
            String apiId = outputs.get("ApiId");
            String rootId = outputs.get("RootId");
            String previousRole = outputs.get("RoleAArn");
            assertEquals(previousRole, credentials(apiId, rootId));

            stackAction(stack, "UpdateStack", TEMPLATE.formatted("RoleB",
                    CfnStackWaits.failingResourceAfter("Method")));
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack);
            assertAll("method integration rollback",
                    () -> assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason()),
                    () -> assertEquals(previousRole, credentials(apiId, rootId)));
        } finally {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteStack")
                    .formParam("StackName", stack)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }

    private static void stackAction(String stack, String action, String template) {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("StackName", stack)
                .formParam("TemplateBody", template)
                .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                .when().post("/").then().statusCode(200);
    }

    private static Map<String, String> outputs(String stack) {
        String xml = given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stack)
                .when().post("/").then().statusCode(200)
                .extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private static String credentials(String apiId, String rootId) {
        return given().when().get("/restapis/" + apiId + "/resources/" + rootId + "/methods/POST/integration")
                .then().statusCode(200).extract().path("credentials");
    }
}
