package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;

/** A stack's Model and RequestValidator are created, and the Method that names them stores both. */
@QuarkusTest
class ApiGatewayCfnRequestValidationIntegrationTest {

    private static final String STACK = "apigw-cfn-request-validation-it";
    private static final String TEMPLATE = """
            {
              "Resources": {
                "Api": {"Type":"AWS::ApiGateway::RestApi", "Properties":{"Name":"cfn-request-validation"}},
                "Item": {"Type":"AWS::ApiGateway::Model", "Properties":{
                  "RestApiId":{"Ref":"Api"}, "Name":"Item", "ContentType":"application/json",
                  "Schema":{"type":"object"}}},
                "Check": {"Type":"AWS::ApiGateway::RequestValidator", "Properties":{
                  "RestApiId":{"Ref":"Api"}, "Name":"body-only", "ValidateRequestBody":true}},
                "Put": {"Type":"AWS::ApiGateway::Method", "Properties":{
                  "RestApiId":{"Ref":"Api"}, "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},
                  "HttpMethod":"PUT", "AuthorizationType":"NONE",
                  "RequestValidatorId":{"Ref":"Check"},
                  "RequestModels":{"application/json":{"Ref":"Item"}},
                  "Integration":{"Type":"MOCK"}}}
              },
              "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},
                         "RootId":{"Value":{"Fn::GetAtt":["Api","RootResourceId"]}},
                         "ModelRef":{"Value":{"Ref":"Item"}},
                         "ValidatorRef":{"Value":{"Ref":"Check"}},
                         "ValidatorAttr":{"Value":{"Fn::GetAtt":["Check","RequestValidatorId"]}}}
            }
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void methodStoresTheValidatorAndModelTheStackCreated() {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateStack")
                .formParam("StackName", STACK)
                .formParam("TemplateBody", TEMPLATE)
                .when().post("/").then().statusCode(200);
        try {
            CfnStackWaits.awaitStatus(STACK, "CREATE_COMPLETE");
            String xml = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DescribeStacks")
                    .formParam("StackName", STACK)
                    .when().post("/").then().statusCode(200)
                    .extract().asString();
            Map<String, String> outputs = XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
            String apiId = outputs.get("ApiId");
            String validatorId = outputs.get("ValidatorRef");

            given().when().get("/restapis/" + apiId + "/models")
                    .then().statusCode(200)
                    .body("item.name", hasItem("Item"));
            given().when().get("/restapis/" + apiId + "/requestvalidators")
                    .then().statusCode(200)
                    .body("item", hasSize(1))
                    .body("item[0].id", equalTo(validatorId))
                    .body("item[0].name", equalTo("body-only"))
                    .body("item[0].validateRequestBody", equalTo(true));
            given().when().get("/restapis/" + apiId + "/resources/" + outputs.get("RootId") + "/methods/PUT")
                    .then().statusCode(200)
                    .body("requestValidatorId", equalTo(validatorId))
                    .body("requestModels.'application/json'", equalTo("Item"));

            assertThat(outputs.get("ModelRef"), equalTo("Item"));
            assertThat(outputs.get("ValidatorAttr"), equalTo(validatorId));
        } finally {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteStack")
                    .formParam("StackName", STACK)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(STACK);
        }
    }
}
