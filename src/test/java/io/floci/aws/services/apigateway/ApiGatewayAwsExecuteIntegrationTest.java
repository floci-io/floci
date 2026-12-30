package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Verifies that the LocalStack-compatible {@code /_aws/execute-api} URL prefix
 * correctly routes to the same execution logic as the standard execute-api path.
 *
 * <p>LocalStack URL: {@code /_aws/execute-api/{apiId}/{stageName}/{proxy+}}
 * <p>Standard URL:   {@code /execute-api/{apiId}/{stageName}/{proxy+}}
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayAwsExecuteIntegrationTest {

    private static String apiId;
    private static String rootId;
    private static String resourceId;
    private static String deploymentId;

    @Test @Order(1)
    void createRestApi() {
        apiId = given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"aws-execute-test-api\"}")
                .when().post("/restapis")
                .then()
                .statusCode(201)
                .body("id", notNullValue())
                .extract().path("id");
    }

    @Test @Order(2)
    void setupMockIntegration() {
        rootId = given()
                .when().get("/restapis/" + apiId + "/resources")
                .then()
                .statusCode(200)
                .extract().path("item[0].id");

        resourceId = given()
                .contentType(ContentType.JSON)
                .body("{\"pathPart\":\"hello\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then()
                .statusCode(201)
                .extract().path("id");

        given()
                .contentType(ContentType.JSON)
                .body("{\"authorizationType\":\"NONE\"}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"responseParameters\":{}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/responses/200")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\": 200}\"}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"selectionPattern\":\"\",\"responseTemplates\":{\"application/json\":\"{\\\"message\\\":\\\"ok\\\"}\"}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration/responses/200")
                .then()
                .statusCode(201);

        // A HEAD method whose mock answers 204 where the GET one answers 200, so the status a caller
        // gets back tells which method it was routed as. A HEAD response carries no body to compare.
        given()
                .contentType(ContentType.JSON)
                .body("{\"authorizationType\":\"NONE\"}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/HEAD")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"responseParameters\":{}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/HEAD/responses/204")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\": 204}\"}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/HEAD/integration")
                .then()
                .statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"selectionPattern\":\"\",\"responseTemplates\":{\"application/json\":\"{}\"}}")
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/HEAD/integration/responses/204")
                .then()
                .statusCode(201);
    }

    @Test @Order(3)
    void createDeploymentAndStage() {
        deploymentId = given()
                .contentType(ContentType.JSON)
                .body("{\"description\":\"v1\"}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then()
                .statusCode(201)
                .extract().path("id");

        given()
                .contentType(ContentType.JSON)
                .body("{\"stageName\":\"prod\",\"deploymentId\":\"" + deploymentId + "\"}")
                .when().post("/restapis/" + apiId + "/stages")
                .then()
                .statusCode(201);
    }

    @Test @Order(4)
    void executeViaAwsPrefix() {
        given()
                .when().get("/_aws/execute-api/" + apiId + "/prod/hello")
                .then()
                .statusCode(200)
                .body("message", equalTo("ok"));
    }

    @Test @Order(5)
    void executeViaStandardPath_stillWorks() {
        given()
                .when().get("/execute-api/" + apiId + "/prod/hello")
                .then()
                .statusCode(200)
                .body("message", equalTo("ok"));
    }

    @Test @Order(6)
    void headReachesTheIntegrationAsHeadOnEveryExecutePath() {
        given().when().head("/_aws/execute-api/" + apiId + "/prod/hello").then().statusCode(204);
        given().when().head("/execute-api/" + apiId + "/prod/hello").then().statusCode(204);
        given().when().head("/restapis/" + apiId + "/prod/_user_request_/hello").then().statusCode(204);

        // The GET method still answers a GET as before, so HEAD did not take its place in the match.
        given().when().get("/restapis/" + apiId + "/prod/_user_request_/hello")
                .then().statusCode(200).body("message", equalTo("ok"));
    }

    @Test @Order(7)
    void cleanup() {
        given().when().delete("/restapis/" + apiId).then().statusCode(202);
    }
}
