package io.floci.aws.testing;

import io.restassured.response.Response;

import static io.restassured.RestAssured.given;

/**
 * Cloud Map JSON calls over the test's RestAssured port. The caller registers the AWS JSON content types first
 * ({@link RestAssuredJsonUtils#configureAwsContentTypes}).
 */
public final class CloudMapRequests {

    private CloudMapRequests() {
    }

    /** {@code Route53AutoNaming_v20170314.<action>} with {@code body}, signed for the default account in us-east-1. */
    public static Response call(String action, String body) {
        return send("test", "us-east-1", action, body);
    }

    /** The call signed for {@code account} in us-east-1. */
    public static Response callAs(String account, String action, String body) {
        return send(account, "us-east-1", action, body);
    }

    /** The call signed for the default account in {@code region}. */
    public static Response callIn(String region, String action, String body) {
        return send("test", region, action, body);
    }

    private static Response send(String accessKeyId, String region, String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Route53AutoNaming_v20170314." + action)
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, region, "servicediscovery"))
                .body(body).when().post("/");
    }
}
