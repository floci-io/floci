package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

/** Kinesis JSON 1.1 requests. Callers configure {@link RestAssuredJsonUtils#configureAwsContentTypes()}. */
public final class KinesisRequests {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private KinesisRequests() {}

    public static ValidatableResponse kinesis(String action, String body) {
        return send(given(), action, body);
    }

    /** As {@link #kinesis(String, String)}, to {@code port} with the {@code Authorization} header of its caller. */
    public static ValidatableResponse kinesis(int port, String authorization, String action, String body) {
        return send(given().port(port).header("Authorization", authorization), action, body);
    }

    private static ValidatableResponse send(RequestSpecification request, String action, String body) {
        return request
                .header("X-Amz-Target", "Kinesis_20131202." + action)
                .contentType(CONTENT_TYPE)
                .body(body)
                .when().post("/")
                .then();
    }
}
