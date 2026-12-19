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
            given()
                    .contentType("application/json")
                    .body("{\"stageName\":\"" + stage + "\"}")
                    .when().post("/restapis/" + apiId + "/deployments")
                    .then().statusCode(201);
        }
        return apiId;
    }
}
