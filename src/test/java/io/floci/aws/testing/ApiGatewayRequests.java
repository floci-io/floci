package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/** API Gateway requests the tests share, which must succeed unless their own description says otherwise. */
public final class ApiGatewayRequests {

    private ApiGatewayRequests() {
    }

    /** Creates a REST API named {@code name} and returns its id. */
    public static String createRestApi(String name) {
        return given()
                .contentType("application/json")
                .body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis")
                .then().statusCode(201)
                .extract().path("id");
    }

    /** Creates a REST API from the CreateRestApi request {@code body} and returns its id. */
    public static String createRestApi(Map<String, Object> body) {
        return given()
                .contentType("application/json")
                .body(body)
                .when().post("/restapis")
                .then().statusCode(201)
                .extract().path("id");
    }

    /** Creates a REST API named {@code name}, deployed to each of {@code stages}, and returns its id. */
    public static String createRestApi(String name, String... stages) {
        String apiId = createRestApi(name);
        for (String stage : stages) {
            deploy(apiId, stage);
        }
        return apiId;
    }

    /** Reads the REST API. */
    public static ValidatableResponse getRestApi(String apiId) {
        return given()
                .when().get("/restapis/" + apiId)
                .then().statusCode(200);
    }

    /** Sends the patch {@code operations} in one UpdateRestApi, for the caller to check its status. */
    @SafeVarargs
    public static ValidatableResponse patchRestApi(String apiId, Map<String, String>... operations) {
        return given()
                .contentType("application/json")
                .body(Map.of("patchOperations", List.of(operations)))
                .when().patch("/restapis/" + apiId)
                .then();
    }

    /** Deletes each of the REST APIs {@code apiIds} and empties the list. */
    public static void deleteRestApis(List<String> apiIds) {
        apiIds.forEach(id -> given().when().delete("/restapis/" + id).then().statusCode(202));
        apiIds.clear();
    }

    /** Returns the id of the REST API's root resource, {@code /}. */
    public static String rootResourceId(String apiId) {
        return given()
                .when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200)
                .extract().path("item.find { it.path == '/' }.id");
    }

    /** Deploys the REST API to the stage {@code stageName}, created if needed, and returns the deployment id. */
    public static String deploy(String apiId, String stageName) {
        return given()
                .contentType("application/json")
                .body("{\"stageName\":\"" + stageName + "\"}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201)
                .extract().path("id");
    }
}
