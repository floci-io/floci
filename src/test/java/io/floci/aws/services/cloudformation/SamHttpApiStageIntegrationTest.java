package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.Stage;

import java.net.URI;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The stage an {@code AWS::Serverless::HttpApi} is served from: the one its {@code StageName} names,
 * under that name in the path, and {@code $default}, at the root, without one. A stage the template
 * declares next to it is served until the template drops it. The API's one route
 * proxies to Floci's own health endpoint, so the test needs no backend.
 */
@QuarkusTest
class SamHttpApiStageIntegrationTest {

    /** A stage the template declares on the SAM API, next to the one SAM generates. */
    private static final String BETA_STAGE = """
              Beta:
                Type: AWS::ApiGatewayV2::Stage
                Properties: {ApiId: !Ref Api, StageName: beta, AutoDeploy: true}
            """;

    @TestHTTPResource("/_floci/health")
    URI backend;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sam-http-api-stage");

    @ParameterizedTest
    @ValueSource(strings = {"prod", "!Ref Name"})
    void stageNameIsTheStageTheApiIsServedUnder(String stageName) {
        String apiId = CfnStackWaits.output(stack.create(template("StageName: " + stageName, "")), "ApiId");

        assertOnlyStage(apiId, "prod");
        assertServed(apiId, "/prod/hello");
        invoke(apiId, "/hello").statusCode(404);
    }

    @Test
    void anApiWithoutAStageNameIsServedAtTheRoot() {
        String apiId = CfnStackWaits.output(stack.create(template("", "")), "ApiId");

        assertOnlyStage(apiId, "$default");
        assertServed(apiId, "/hello");
    }

    @Test
    void namingTheStageOfADeployedApiReplacesTheDefaultStage() {
        String apiId = CfnStackWaits.output(stack.create(template("", "")), "ApiId");

        assertEquals(apiId, CfnStackWaits.output(
                stack.update(template("StageName: prod", ""), "UPDATE_COMPLETE"), "ApiId"));

        assertOnlyStage(apiId, "prod");
        assertServed(apiId, "/prod/hello");
        invoke(apiId, "/hello").statusCode(404);
    }

    @Test
    void aFailedUpdateKeepsTheStageItWouldHaveReplaced() {
        String apiId = CfnStackWaits.output(stack.create(template("", "")), "ApiId");

        stack.update(template("StageName: prod", """
              Broken:
                Type: AWS::ApiGatewayV2::VpcLink
                DependsOn: ApiprodStage
                Properties: {Name: broken}
            """), "UPDATE_ROLLBACK_COMPLETE");

        assertOnlyStage(apiId, "$default");
        assertServed(apiId, "/hello");
    }

    @Test
    void aStageRemovedFromTheTemplateIsNoLongerServed() {
        String apiId = CfnStackWaits.output(stack.create(template("", BETA_STAGE)), "ApiId");
        assertServed(apiId, "/beta/hello");

        stack.update(template("", ""), "UPDATE_COMPLETE");

        assertOnlyStage(apiId, "$default");
        assertServed(apiId, "/hello");
        invoke(apiId, "/beta/hello").statusCode(404);
    }

    private void assertOnlyStage(String apiId, String stageName) {
        List<Stage> stages = stack.client(ApiGatewayV2Client.builder()).getStages(r -> r.apiId(apiId)).items();
        assertEquals(List.of(stageName), stages.stream().map(Stage::stageName).toList());
    }

    private static void assertServed(String apiId, String path) {
        invoke(apiId, path).statusCode(200).body(containsString("\"services\""));
    }

    private static ValidatableResponse invoke(String apiId, String path) {
        return given().header("Host", apiId + ".execute-api.localhost.floci.io").when().get(path).then();
    }

    private String template(String stageProperty, String extraResource) {
        return """
            Transform: AWS::Serverless-2016-10-31
            Parameters:
              Name: {Type: String, Default: prod}
            Resources:
              Api:
                Type: AWS::Serverless::HttpApi
                Properties:
                  %s
                  DefinitionBody:
                    openapi: 3.0.1
                    info: {title: stage, version: '1.0'}
                    paths:
                      /hello:
                        get:
                          x-amazon-apigateway-integration:
                            type: http_proxy
                            httpMethod: GET
                            uri: %s
                            payloadFormatVersion: '1.0'
            %sOutputs:
              ApiId: {Value: !Ref Api}
            """.formatted(stageProperty, backend, extraResource);
    }
}
