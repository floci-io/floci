package io.floci.aws.services.aps;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;

/** The SigV4-signed requests the AMP data-plane integration tests send to Floci, built in one place. */
final class ApsSignedRequests {

    /** An {@code Authorization} header signed for AMP in {@code us-east-1}. */
    static final String APS = authorization("aps", "us-east-1");

    private ApsSignedRequests() {
    }

    /** An {@code Authorization} header whose credential scope names {@code service} in {@code region}. */
    static String authorization(String service, String region) {
        return "AWS4-HMAC-SHA256 Credential=test/20261219/" + region + "/" + service + "/aws4_request, "
                + "SignedHeaders=host;x-amz-date, Signature=0000";
    }

    /**
     * Creates a workspace from the JSON body, in the Region the header names, and returns its id.
     *
     * @param authorization the request's {@code Authorization} header
     * @param body          the {@code CreateWorkspace} request body
     */
    static String createWorkspace(String authorization, String body) {
        return given().header("Authorization", authorization).contentType("application/json").body(body)
                .when().post("/workspaces")
                .then().statusCode(202)
                .extract().path("workspaceId");
    }

    /**
     * Deletes a workspace a test created, in the Region the header names, as an account's workspaces in a Region are
     * counted against AMP's quota; one that the test already deleted is left as it is.
     */
    static void deleteWorkspace(String authorization, String workspaceId) {
        given().header("Authorization", authorization)
                .when().delete("/workspaces/" + workspaceId)
                .then().statusCode(anyOf(equalTo(202), equalTo(404)));
    }
}
