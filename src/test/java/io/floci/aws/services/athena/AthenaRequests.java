package io.floci.aws.services.athena;

import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Athena requests as JSON 1.1 sends them, for what an SDK client does not show. */
final class AthenaRequests {

    private AthenaRequests() {
    }

    static ValidatableResponse json(String authorization, String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("Authorization", authorization)
                .header("X-Amz-Target", "AmazonAthena." + action)
                .body(body).when().post("/").then();
    }
}
