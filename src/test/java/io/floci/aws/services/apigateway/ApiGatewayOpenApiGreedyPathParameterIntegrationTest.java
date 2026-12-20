package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.GetIntegrationResponse;
import software.amazon.awssdk.services.apigateway.model.PutMode;
import software.amazon.awssdk.services.apigateway.model.Resource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An OpenAPI definition may declare the path parameter of a greedy path variable {@code {proxy+}}
 * by its template spelling, {@code name: proxy+}. AWS imports it, although {@code +} is outside the
 * characters a parameter name allows. The parameter is stored as {@code method.request.path.proxy},
 * the name the variable is filled under, for an operation and for an ANY method alike. A {@code +}
 * on the name of a variable that is not greedy, or not the last segment of the path, still fails the
 * parameter-name check. An integration names the parameter without its {@code +}: AWS refuses
 * {@code method.request.path.proxy+} as a mapping source or a cache key, measured against real AWS.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayOpenApiGreedyPathParameterIntegrationTest {

    private static final String DEFINITION = """
            openapi: 3.0.0
            info:
              title: greedy-path-parameter
              version: "1.0"
            paths:
              /api/{proxy+}:
                options:
                  security: []
                  parameters:
                    - in: path
                      name: proxy+
                      required: true
                      schema:
                        type: string
                  responses:
                    "200":
                      description: CORS preflight
                      headers:
                        Access-Control-Allow-Origin:
                          schema:
                            type: string
                  x-amazon-apigateway-integration:
                    type: mock
                    requestTemplates:
                      application/json: '{"statusCode" : 200}'
                    responses:
                      default:
                        statusCode: "200"
                        responseParameters:
                          method.response.header.Access-Control-Allow-Origin: "'*'"
                x-amazon-apigateway-any-method:
                  parameters:
                    - in: path
                      name: proxy+
                      required: true
                      schema:
                        type: string
                  responses:
                    "200":
                      description: ok
                  x-amazon-apigateway-integration:
                    type: mock
                    requestTemplates:
                      application/json: '{"statusCode" : 200}'
                    responses:
                      default:
                        statusCode: "200"
                        responseTemplates:
                          application/json: '{"matched": "any"}'
            """;

    private static final String NOT_GREEDY_DEFINITION = """
            openapi: 3.0.0
            info:
              title: not-greedy-path-parameter
              version: "1.0"
            paths:
              %s:
                get:
                  parameters:
                    - in: path
                      name: %s
                      required: true
                      schema:
                        type: string
                  responses:
                    "200":
                      description: ok
                  x-amazon-apigateway-integration:
                    type: mock
                    requestTemplates:
                      application/json: '{"statusCode" : 200}'
            """;

    private static final String INTEGRATION_DEFINITION = """
            openapi: 3.0.0
            info:
              title: greedy-path-parameter-integration
              version: "1.0"
            paths:
              /api/{proxy+}:
                x-amazon-apigateway-any-method:
                  parameters:
                    - in: path
                      name: proxy+
                      required: true
                      schema:
                        type: string
                  responses:
                    "200":
                      description: ok
                  x-amazon-apigateway-integration:
                    type: http_proxy
                    httpMethod: ANY
                    uri: http://example.com/{proxy}
                    requestParameters:
                      integration.request.path.proxy: %s
                    cacheKeyParameters:
                      - %s
            """;

    private static String apiId;
    private static String notGreedyApiId;
    private static String integrationApiId;

    @Test
    @Order(1)
    void putRestApiStoresAGreedyPathParameterDeclaredWithItsPlusUnderItsName() {
        try (ApiGatewayClient apigw = apigw()) {
            apiId = apigw.createRestApi(b -> b.name("greedy-path-parameter")).id();
            apigw.putRestApi(b -> b.restApiId(apiId).mode(PutMode.OVERWRITE)
                    .body(SdkBytes.fromUtf8String(DEFINITION)));

            String resourceId = apigw.getResources(b -> b.restApiId(apiId)).items().stream()
                    .filter(resource -> "/api/{proxy+}".equals(resource.path()))
                    .map(Resource::id)
                    .findFirst()
                    .orElseThrow();
            for (String httpMethod : new String[] {"OPTIONS", "ANY"}) {
                assertEquals(Map.of("method.request.path.proxy", true),
                        apigw.getMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod(httpMethod))
                                .requestParameters(),
                        httpMethod);
            }

            apigw.createDeployment(b -> b.restApiId(apiId).stageName("test"));
        }
    }

    @Test
    @Order(2)
    void theImportedMethodsAnswerUnderTheGreedyPath() {
        given()
                .when().options("/execute-api/" + apiId + "/test/api/any/depth")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo("*"));

        given()
                .contentType("application/json")
                .when().get("/execute-api/" + apiId + "/test/api/orders/42")
                .then()
                .statusCode(200)
                .body("matched", equalTo("any"));
    }

    @Test
    @Order(3)
    void aPlusOnANameThatIsNotAGreedyVariableIsStillRejected() {
        try (ApiGatewayClient apigw = apigw()) {
            notGreedyApiId = apigw.createRestApi(b -> b.name("not-greedy-path-parameter")).id();
            String[][] declarations = {
                {"/items/{id}", "id+"},
                {"/api/{proxy+}/child", "proxy+"},
                {"/api/{proxy+}suffix", "proxy+"},
            };
            for (String[] declaration : declarations) {
                String definition = NOT_GREEDY_DEFINITION.formatted(declaration[0], declaration[1]);
                BadRequestException error = assertThrows(BadRequestException.class,
                        () -> apigw.putRestApi(b -> b.restApiId(notGreedyApiId).mode(PutMode.OVERWRITE)
                                .body(SdkBytes.fromUtf8String(definition))),
                        declaration[0]);
                assertThat(declaration[0], error.getMessage(), containsString("Parameter name should match"));
            }
        }
    }

    @Test
    @Order(4)
    void anIntegrationNamesTheGreedyParameterWithoutItsPlus() {
        try (ApiGatewayClient apigw = apigw()) {
            integrationApiId = apigw.createRestApi(b -> b.name("greedy-path-parameter-integration")).id();
            apigw.putRestApi(b -> b.restApiId(integrationApiId).mode(PutMode.OVERWRITE)
                    .body(SdkBytes.fromUtf8String(INTEGRATION_DEFINITION.formatted(
                            "method.request.path.proxy", "method.request.path.proxy"))));
            String resourceId = apigw.getResources(b -> b.restApiId(integrationApiId)).items().stream()
                    .filter(resource -> "/api/{proxy+}".equals(resource.path()))
                    .map(Resource::id)
                    .findFirst()
                    .orElseThrow();
            GetIntegrationResponse integration = apigw.getIntegration(
                    b -> b.restApiId(integrationApiId).resourceId(resourceId).httpMethod("ANY"));
            assertEquals(Map.of("integration.request.path.proxy", "method.request.path.proxy"),
                    integration.requestParameters());
            assertEquals(List.of("method.request.path.proxy"), integration.cacheKeyParameters());

            BadRequestException source = assertThrows(BadRequestException.class,
                    () -> apigw.putRestApi(b -> b.restApiId(integrationApiId).mode(PutMode.OVERWRITE)
                            .body(SdkBytes.fromUtf8String(INTEGRATION_DEFINITION.formatted(
                                    "method.request.path.proxy+", "method.request.path.proxy")))));
            assertThat(source.awsErrorDetails().errorMessage(), equalTo("Errors found during import:\n\t"
                    + "Unable to put integration on 'ANY' for resource at path '/api/{proxy+}': "
                    + "Invalid mapping expression specified: Validation Result: warnings : [], errors : "
                    + "[Invalid mapping expression parameter specified: method.request.path.proxy+]"));

            BadRequestException cacheKey = assertThrows(BadRequestException.class,
                    () -> apigw.putRestApi(b -> b.restApiId(integrationApiId).mode(PutMode.OVERWRITE)
                            .body(SdkBytes.fromUtf8String(INTEGRATION_DEFINITION.formatted(
                                    "method.request.path.proxy", "method.request.path.proxy+")))));
            assertThat(cacheKey.awsErrorDetails().errorMessage(), equalTo("Errors found during import:\n\t"
                    + "Unable to put integration on 'ANY' for resource at path '/api/{proxy+}': "
                    + "Invalid cache key parameter specified"));
        }
    }

    @Test
    @Order(999)
    void cleanup() {
        try (ApiGatewayClient apigw = apigw()) {
            for (String id : new String[] {apiId, notGreedyApiId, integrationApiId}) {
                if (id != null) {
                    apigw.deleteRestApi(b -> b.restApiId(id));
                }
            }
        }
    }

    private static ApiGatewayClient apigw() {
        return AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1);
    }
}
