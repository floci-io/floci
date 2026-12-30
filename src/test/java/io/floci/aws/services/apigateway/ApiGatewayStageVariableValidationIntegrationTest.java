package io.floci.aws.services.apigateway;

import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Names and values the CreateStage reference allows: {@code [A-Za-z0-9_]} and {@code [A-Za-z0-9-._~:/?#&=,]+}. */
@QuarkusTest
class ApiGatewayStageVariableValidationIntegrationTest {

    private static final Map<String, String> VALID = Map.of("host_1", "https://a-b.example.com:8080/x~y?q=1&r=2,3#z");

    @ParameterizedTest
    @CsvSource({"a b,1", "a-b,1", "a/b,1", "env,has space", "env,{json}", "env,''"})
    void aVariableTheReferenceDoesNotAllowIsRefusedAndStoresNothing(String name, String value) {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "730000000003",
                Region.US_EAST_1, Apache5HttpClient.builder())) {
            String apiId = client.createRestApi(r -> r.name("stage-variable-validation")).id();
            try {
                String deploymentId = client.createDeployment(r -> r.restApiId(apiId).stageName("live")
                        .variables(VALID)).id();
                Map<String, String> refused = Map.of(name, value);

                assertThrows(BadRequestException.class, () -> client.createStage(r -> r.restApiId(apiId)
                        .stageName("refused").deploymentId(deploymentId).variables(refused)));
                assertThrows(BadRequestException.class, () -> client.createDeployment(r -> r.restApiId(apiId)
                        .stageName("live").variables(refused)));
                assertThrows(BadRequestException.class, () -> client.updateStage(r -> r.restApiId(apiId)
                        .stageName("live").patchOperations(
                                PatchOperation.builder().op(Op.REPLACE).path("/variables/added").value("1").build(),
                                PatchOperation.builder().op(Op.REPLACE).path("/variables/" + name).value(value)
                                        .build())));

                assertEquals(1, client.getStages(r -> r.restApiId(apiId)).item().size());
                assertEquals(1, client.getDeployments(r -> r.restApiId(apiId)).items().size());
                assertEquals(VALID, client.getStage(r -> r.restApiId(apiId).stageName("live")).variables());
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"bad\""})
    void variablesThatAreNotAMapAreRefusedAndStoreNothing(String variables) {
        String apiId = ApiGatewayRequests.createRestApi("stage-variables-not-a-map");
        try {
            String deploymentId = ApiGatewayRequests.deploy(apiId, "live");
            for (String path : new String[] {"/stages", "/deployments"}) {
                given().contentType(ContentType.JSON)
                        .body("""
                                {"stageName": "refused", "deploymentId": "%s", "variables": %s}
                                """.formatted(deploymentId, variables))
                        .when().post("/restapis/" + apiId + path)
                        .then().statusCode(400).body("message", containsString("variables"));
            }
            given().when().get("/restapis/" + apiId + "/stages/refused").then().statusCode(404);
        } finally {
            given().when().delete("/restapis/" + apiId).then().statusCode(202);
        }
    }
}
