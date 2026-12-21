package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Kinesis JSON 1.1 requests. Callers configure {@link RestAssuredJsonUtils#configureAwsContentTypes()}. */
public final class KinesisRequests {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private KinesisRequests() {}

    public static ValidatableResponse kinesis(String action, String body) {
        return given()
                .header("X-Amz-Target", "Kinesis_20131202." + action)
                .contentType(CONTENT_TYPE)
                .body(body)
                .when().post("/")
                .then();
    }
}
