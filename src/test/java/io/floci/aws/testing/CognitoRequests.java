package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Requests to Cognito signed by an account, each action with its JSON body. */
public final class CognitoRequests {

    private CognitoRequests() {
    }

    public static ValidatableResponse userPools(String account, String action, String body) {
        return send(account, "cognito-idp", "AWSCognitoIdentityProviderService." + action, body);
    }

    public static ValidatableResponse identityPools(String account, String action, String body) {
        return send(account, "cognito-identity", "AWSCognitoIdentityService." + action, body);
    }

    private static ValidatableResponse send(String account, String service, String target, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(account, service))
                .header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }
}
