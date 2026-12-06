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

    /**
     * A rule named {@code name} of {@code type} covering {@code domain}, as the listings that page or filter rules
     * need one in hand. Returns the id of the rule the create answers with.
     */
    public static String createRule(String name, String type, String domain, String authorization) {
        return call("CreateResolverRule", "{\"CreatorRequestId\":\"" + name + "\",\"Name\":\"" + name
                + "\",\"RuleType\":\"" + type + "\",\"DomainName\":\"" + domain + "\"}", authorization)
                .statusCode(200).extract().path("ResolverRule.Id");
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
