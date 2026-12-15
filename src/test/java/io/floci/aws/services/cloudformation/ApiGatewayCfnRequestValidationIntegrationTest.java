package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ConflictException;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A stack's Model and RequestValidator are created, and the Method that names them stores both. A model
 * name the API already has is refused.
 */
@QuarkusTest
class ApiGatewayCfnRequestValidationIntegrationTest {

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

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("apigw-cfn-request-validation-it");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void methodStoresTheValidatorAndModelTheStackCreated() {
        Stack created = stack.create(TEMPLATE);
        String apiId = output(created, "ApiId");
        String validatorId = output(created, "ValidatorRef");

        given().when().get("/restapis/" + apiId + "/models")
                .then().statusCode(200)
                .body("item.name", hasItem("Item"));
        given().when().get("/restapis/" + apiId + "/requestvalidators")
                .then().statusCode(200)
                .body("item", hasSize(1))
                .body("item[0].id", equalTo(validatorId))
                .body("item[0].name", equalTo("body-only"))
                .body("item[0].validateRequestBody", equalTo(true));
        given().when().get("/restapis/" + apiId + "/resources/" + output(created, "RootId") + "/methods/PUT")
                .then().statusCode(200)
                .body("requestValidatorId", equalTo(validatorId))
                .body("requestModels.'application/json'", equalTo("Item"));

        assertThat(output(created, "ModelRef"), equalTo("Item"));
        assertThat(output(created, "ValidatorAttr"), equalTo(validatorId));
    }

    @Test
    void aModelNameTheApiAlreadyHasIsRefused() {
        String apiId = output(stack.create(TEMPLATE), "ApiId");

        assertThrows(ConflictException.class, () -> stack.client(ApiGatewayClient.builder())
                .createModel(request -> request.restApiId(apiId).name("Item").contentType("application/json")));
    }
}
