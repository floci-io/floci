package io.floci.aws.services.codebuild;

import io.floci.aws.testing.EnforcementFixtures;
import io.restassured.response.ValidatableResponse;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** CodeBuild requests over HTTP, signed for one account. */
public record CodeBuildRequests(String authorization) {

    static final String REGION = "us-east-1";

    public static CodeBuildRequests of(String account) {
        return new CodeBuildRequests(EnforcementFixtures.auth(account, REGION, "codebuild"));
    }

    public ValidatableResponse call(String action, String body) {
        return given().header("Authorization", authorization)
                .header("X-Amz-Target", "CodeBuild_20161006." + action)
                .contentType("application/x-amz-json-1.1").body(body.getBytes(StandardCharsets.UTF_8)).post("/").then();
    }

    void refused(String code, String message, String action, String body) {
        ValidatableResponse response = call(action, body).statusCode(400).body("__type", equalTo(code));
        assertEquals(message, response.extract().path("message"), action);
    }
}
