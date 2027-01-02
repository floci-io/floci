package io.floci.aws.testing;

import io.restassured.response.Response;

import static io.restassured.RestAssured.given;

/** SageMaker JSON requests, whose answers the caller checks. */
public final class SageMakerRequests {

    private SageMakerRequests() {
    }

    /** A request of the default account in us-east-1. */
    public static Response post(String action, String body) {
        return post(action, body, EnforcementFixtures.auth("test", "sagemaker"));
    }

    /** A request with the {@code Authorization} header of a caller, which names its account and Region. */
    public static Response post(String action, String body, String authorization) {
        return given().header("X-Amz-Target", "SageMaker." + action)
                .header("Authorization", authorization)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/");
    }
}
