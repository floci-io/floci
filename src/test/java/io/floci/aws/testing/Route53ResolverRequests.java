package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

/** Shared Route 53 Resolver JSON 1.1 requests for integration tests. */
public final class Route53ResolverRequests {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private Route53ResolverRequests() {}

    public static ValidatableResponse call(String action, String body, String authorization) {
        return send(given(), action, body, authorization);
    }

    /**
     * The same request on {@code port}, for a call made after the test method, as a cleanup is, once Quarkus has reset
     * RestAssured's port.
     */
    public static ValidatableResponse call(int port, String action, String body, String authorization) {
        return send(given().port(port), action, body, authorization);
    }

    private static ValidatableResponse send(RequestSpecification request, String action, String body,
                                            String authorization) {
        return request.contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "Route53Resolver." + action)
                .header("Authorization", authorization)
                .body(body)
        .when().post("/")
        .then();
    }
}
