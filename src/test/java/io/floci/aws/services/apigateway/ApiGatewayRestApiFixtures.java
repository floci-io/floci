package io.floci.aws.services.apigateway;

import io.restassured.http.ContentType;

import static io.restassured.RestAssured.given;

/** REST APIs the API Gateway tests set up. */
final class ApiGatewayRestApiFixtures {

    private ApiGatewayRestApiFixtures() {
    }

    /** Creates a REST API named {@code name} and returns its id. */
    static String createRestApi(String name) {
        return given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\"}")
            .when()
                .post("/restapis")
            .then()
                .statusCode(201)
                .extract().path("id");
    }
}
