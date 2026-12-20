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
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@QuarkusTest
class ApiGatewayMethodCredentialsCfnIntegrationTest {

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Role": {"Type": "AWS::IAM::Role", "Properties": {
                  "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                    "Effect": "Allow", "Principal": {"Service": "apigateway.amazonaws.com"},
                    "Action": "sts:AssumeRole"}]}}},
                "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {
                  "Name": "cfn-method-credentials"}},
                "Method": {"Type": "AWS::ApiGateway::Method", "Properties": {
                  "RestApiId": {"Ref": "Api"},
                  "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]},
                  "HttpMethod": "POST", "AuthorizationType": "NONE",
                  "Integration": {"Type": "AWS", "IntegrationHttpMethod": "POST",
                    "Uri": "arn:aws:apigateway:us-east-1:sqs:action/SendMessage",
                    "Credentials": {"Fn::GetAtt": ["Role", "Arn"]}}}}
              },
              "Outputs": {
                "ApiId": {"Value": {"Ref": "Api"}},
                "RootId": {"Value": {"Fn::GetAtt": ["Api", "RootResourceId"]}},
                "RoleArn": {"Value": {"Fn::GetAtt": ["Role", "Arn"]}}
              }
            }
            """;
    private static final String NO_VALUE_TEMPLATE = TEMPLATE
            .replace("\"Resources\": {",
                    "\"Conditions\": {\"KeepCredentials\": {\"Fn::Equals\": [\"yes\", \"no\"]}}, \"Resources\": {")
            .replace("\"Credentials\": {\"Fn::GetAtt\": [\"Role\", \"Arn\"]}",
                    "\"Credentials\": {\"Fn::If\": [\"KeepCredentials\", "
                            + "{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}, {\"Ref\": \"AWS::NoValue\"}]}");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void methodIntegrationKeepsTheResolvedRoleCredentials() {
        String stack = "cfn-apigateway-method-credentials-" + UUID.randomUUID();
        try {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "CreateStack")
                    .formParam("StackName", stack)
                    .formParam("TemplateBody", TEMPLATE)
                    .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");

            String xml = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DescribeStacks")
                    .formParam("StackName", stack)
                    .when().post("/").then().statusCode(200)
                    .extract().asString();
            Map<String, String> outputs = XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
            assertNotNull(outputs.get("RoleArn"));

            given().when().get("/restapis/" + outputs.get("ApiId") + "/resources/"
                            + outputs.get("RootId") + "/methods/POST/integration")
                    .then().statusCode(200)
                    .body("credentials", equalTo(outputs.get("RoleArn")));
        } finally {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteStack")
                    .formParam("StackName", stack)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }

    @Test
    void conditionalNoValueOmitsIntegrationCredentials() {
        String stack = "cfn-method-no-value-" + UUID.randomUUID();
        try {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "CreateStack")
                    .formParam("StackName", stack)
                    .formParam("TemplateBody", NO_VALUE_TEMPLATE)
                    .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE");

            String xml = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DescribeStacks")
                    .formParam("StackName", stack)
                    .when().post("/").then().statusCode(200)
                    .extract().asString();
            Map<String, String> outputs = XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");

            given().when().get("/restapis/" + outputs.get("ApiId") + "/resources/"
                            + outputs.get("RootId") + "/methods/POST/integration")
                    .then().statusCode(200)
                    .body("credentials", nullValue());
        } finally {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteStack")
                    .formParam("StackName", stack)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }
}
