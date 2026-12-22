package io.floci.aws.testing;

import static io.restassured.RestAssured.given;

/** API Gateway requests the tests share, which must succeed. */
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

    /** Creates a REST API named {@code name}, deployed to each of {@code stages}, and returns its id. */
    public static String createRestApi(String name, String... stages) {
        String apiId = createRestApi(name);
        for (String stage : stages) {
            deploy(apiId, stage);
        }
        return apiId;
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
