package io.floci.aws.services.cloudcontrol;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import tools.jackson.databind.node.ObjectNode;

import static io.restassured.RestAssured.given;
import static io.restassured.config.EncoderConfig.encoderConfig;
import static io.restassured.config.RestAssuredConfig.config;
import static io.restassured.http.ContentType.TEXT;

/** Requests to Cloud Control, for the tests. */
final class CloudControlRequests {

    static final String JSON = "application/x-amz-json-1.0";

    private CloudControlRequests() {
    }

    /** One call of {@code operation}, unsigned when {@code authorization} is null. */
    static ValidatableResponse cloudControl(String operation, ObjectNode request, String authorization) {
        RequestSpecification call = given()
                .config(config().encoderConfig(encoderConfig().encodeContentTypeAs(JSON, TEXT)))
                .contentType(JSON)
                .header("X-Amz-Target", "CloudApiService." + operation);
        if (authorization != null) {
            call.header("Authorization", authorization);
        }
        return call.body(request.toString()).when().post("/").then();
    }
}
