package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.EndpointType;
import software.amazon.awssdk.services.apigateway.model.GetRestApiResponse;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ApiGatewayEndpointConfigurationIntegrationTest {

    @Test
    void createRestApi_withEndpointConfiguration_Private() {
        String body = """
                {
                  "name": "private-api",
                  "endpointConfiguration": {
                    "types": ["PRIVATE"],
                    "vpcEndpointIds": ["vpce-123"]
                  }
                }
                """;

        String apiId = given()
                .contentType(ContentType.JSON)
                .body(body)
                .when().post("/restapis")
                .then()
                .statusCode(201)
                .body("endpointConfiguration.types", contains("PRIVATE"))
                .body("endpointConfiguration.vpcEndpointIds", contains("vpce-123"))
                .extract().path("id");

        // Verify preservation during OpenAPI update (putRestApi)
        String openApiSpec = """
                openapi: 3.0.0
                info:
                  title: Updated API
                  version: 1.0.0
                paths:
                  /:
                    get:
                      responses:
                        '200':
                          description: OK
                """;

        given()
                .contentType(ContentType.JSON)
                .body(openApiSpec)
                .when().put("/restapis/" + apiId)
                .then()
                .statusCode(200)
                .body("name", equalTo("Updated API"))
                .body("endpointConfiguration.types", contains("PRIVATE"))
                .body("endpointConfiguration.vpcEndpointIds", contains("vpce-123"));
    }

    @Test
    void createRestApi_withDefaultEndpointConfiguration() {
        String body = """
                {"name": "default-api"}
                """;

        given()
                .contentType(ContentType.JSON)
                .body(body)
                .when().post("/restapis")
                .then()
                .statusCode(201)
                .body("endpointConfiguration.types", contains("REGIONAL"))
                .body("endpointConfiguration.vpcEndpointIds", empty());
    }

    @Test
    void createRestApi_PrivateWithoutVpcEndpointIds() {
        String body = """
                {"name":"private-api-without-vpc-endpoints", "endpointConfiguration":{"types":["PRIVATE"]}}
                """;

        String apiId = given()
                .contentType(ContentType.JSON)
                .body(body)
                .when().post("/restapis")
                .then()
                .statusCode(201)
                .body("endpointConfiguration.types", contains("PRIVATE"))
                .body("endpointConfiguration.vpcEndpointIds", empty())
                .extract().path("id");

        given()
                .when().get("/restapis/" + apiId)
                .then()
                .statusCode(200)
                .body("endpointConfiguration.types", contains("PRIVATE"))
                .body("endpointConfiguration.vpcEndpointIds", empty());
    }

    @Test
    void sdkCreateRestApi_PrivateWithoutVpcEndpointIds() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(),
                "000000000000", Region.US_EAST_1)) {
            String apiId = client.createRestApi(request -> request.name("sdk-private-api-without-vpc-endpoints")
                    .endpointConfiguration(configuration -> configuration.types(EndpointType.PRIVATE))).id();
            try {
                GetRestApiResponse api = client.getRestApi(request -> request.restApiId(apiId));
                assertEquals(List.of(EndpointType.PRIVATE), api.endpointConfiguration().types());
                assertTrue(api.endpointConfiguration().vpcEndpointIds().isEmpty());
            } finally {
                client.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }

    @Test
    void createRestApi_ValidationFailures() {
        // Multiple types
        given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"bad-api\", \"endpointConfiguration\":{\"types\":[\"REGIONAL\", \"EDGE\"]}}")
                .when().post("/restapis")
                .then()
                .statusCode(400)
                .body("message", containsString("exactly one value"));

        // Invalid type
        given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"bad-api\", \"endpointConfiguration\":{\"types\":[\"INVALID\"]}}")
                .when().post("/restapis")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '[INVALID]' at "
                        + "'createRestApiInput.endpointConfiguration.types' failed to satisfy constraint: "
                        + "Member must satisfy constraint: [Member must satisfy enum value set: "
                        + "[PRIVATE, EDGE, REGIONAL]]"));
    }

    @Test
    void createRestApi_RegionalIgnoresVpcIds() {
        String body = """
                {
                  "name": "regional-api",
                  "endpointConfiguration": {
                    "types": ["REGIONAL"],
                    "vpcEndpointIds": ["vpce-123"]
                  }
                }
                """;

        given()
                .contentType(ContentType.JSON)
                .body(body)
                .when().post("/restapis")
                .then()
                .statusCode(201)
                .body("endpointConfiguration.types", contains("REGIONAL"))
                .body("endpointConfiguration.vpcEndpointIds", empty());
    }
}
