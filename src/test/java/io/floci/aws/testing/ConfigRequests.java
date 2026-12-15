package io.floci.aws.testing;

import io.restassured.response.Response;

import static io.restassured.RestAssured.given;

public final class ConfigRequests {

    private ConfigRequests() {}

    public static Response call(String action, String body) {
        return given()
                .header("X-Amz-Target", "StarlingDoveService." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/");
    }
}
