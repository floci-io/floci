package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static io.floci.aws.services.apigateway.ApiGatewayMockMethodFixtures.createMockMethod;
import static io.floci.aws.services.apigateway.ApiGatewayMockMethodFixtures.putMockMethod;
import static io.floci.aws.testing.ApiGatewayRequests.createRestApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A root {@code /{proxy+}} serves every path below the root, not {@code /} itself: AWS answers {@code /} from the
 * root resource's own methods, and with none refuses it (measured, us-east-1).
 */
@QuarkusTest
class ApiGatewayRootGreedyIntegrationTest {

    private static final Supplier<RequestSpecification> JSON = () -> given().contentType("application/json");

    @Test
    void theRootIsServedOnlyByARootMethodNotByARootProxy() {
        String apiId = createRestApi("root-greedy");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        createMockMethod(JSON, apiId, rootId, "{proxy+}", "GET", "NONE");
        deploy(apiId);

        given().when().get("/execute-api/" + apiId + "/probe/a/b").then().statusCode(200);
        given().when().get("/execute-api/" + apiId + "/probe/").then().statusCode(403)
                .body("message", equalTo("Missing Authentication Token"));

        putMockMethod(JSON, apiId, rootId, "GET", "{\"authorizationType\":\"NONE\"}");
        deploy(apiId);
        given().when().get("/execute-api/" + apiId + "/probe/").then().statusCode(200);
    }

    private static void deploy(String apiId) {
        given().contentType("application/json").body("{\"stageName\":\"probe\"}")
                .when().post("/restapis/" + apiId + "/deployments").then().statusCode(201);
    }
}
