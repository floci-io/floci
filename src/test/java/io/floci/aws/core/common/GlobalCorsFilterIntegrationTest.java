package io.floci.aws.core.common;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class GlobalCorsFilterIntegrationTest {

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void preflightFromExtraAllowedOriginReturnsCorsHeaders() {
        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "POST")
            .header("Access-Control-Request-Headers", "x-custom-header, x-amz-target")
        .when()
            .options("/")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Origin", equalTo("http://localhost:3000"))
            .header("Access-Control-Allow-Methods", containsString("POST"))
            .header("Access-Control-Allow-Headers", containsString("x-custom-header"))
            .header("Access-Control-Allow-Headers", containsString("x-added-header"))
            .header("Access-Control-Expose-Headers", containsString("x-visible-header"))
            .header("Vary", containsString("Origin"));
    }

    @Test
    void lambdaUrlPreflightBypassesGlobalCorsFilter() {
        String functionArn = "arn:aws:lambda:us-east-1:000000000000:function:cors-route";
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("cors-route");
        function.setFunctionArn(functionArn);
        function.setAccountId("000000000000");
        when(lambdaService.getTargetByUrlId("cors-route-url")).thenReturn(function);
        byte[] payload = "{\"statusCode\":200,\"body\":\"invoked\"}".getBytes(StandardCharsets.UTF_8);
        when(lambdaService.invokeArn(eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, payload, null, "cors-route-request"));

        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "POST")
        .when()
            .options("/lambda-url/cors-route-url/chats")
        .then()
            .statusCode(200)
            .body(equalTo("invoked"))
            .header("Access-Control-Allow-Origin", nullValue());
        verify(lambdaService).invokeArn(eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void preflightS3ObjectReturnsCorsHeaders() {
        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "PUT")
        .when()
            .options("/my-bucket/some-key")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Origin", equalTo("http://localhost:3000"));
    }

    @Test
    void preflightS3ObjectVirtualHostReturnsCorsHeaders() {
        given()
            .header("Host", "my-bucket.s3.localhost.floci.io:4566")
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "PUT")
        .when()
            .options("/some-key")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Origin", equalTo("http://localhost:3000"));
    }



    @Test
    void preflightRequestingPrivateNetworkAccessIsGranted() {
        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "POST")
            .header("Access-Control-Request-Private-Network", "true")
        .when()
            .options("/")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Origin", equalTo("http://localhost:3000"))
            .header("Access-Control-Allow-Private-Network", equalTo("true"));
    }

    @Test
    void preflightWithoutPrivateNetworkRequestOmitsAllowHeader() {
        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "POST")
        .when()
            .options("/")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Private-Network", nullValue());
    }

    @Test
    void cognitoTokenPreflightKeepsThePrivateNetworkGrant() {
        given()
            .header("Origin", "http://localhost:3000")
            .header("Access-Control-Request-Method", "POST")
            .header("Access-Control-Request-Private-Network", "true")
        .when()
            .options("/cognito-idp/oauth2/token")
        .then()
            .statusCode(204)
            .header("Access-Control-Allow-Private-Network", equalTo("true"))
            .header("Access-Control-Allow-Origin", equalTo("http://localhost:3000"))
            .header("Access-Control-Allow-Credentials", equalTo("true"));
    }

    @Test
    void actualRequestFromExtraAllowedOriginGetsCorsHeaders() {
        given()
            .header("Origin", "https://ui.example.test")
            .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
            .contentType("application/x-amz-json-1.0")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", equalTo("https://ui.example.test"))
            .header("Access-Control-Expose-Headers", containsString("x-visible-header"))
            .header("Vary", containsString("Origin"));
    }

    @ParameterizedTest
    @CsvSource(value = {"ListUserPools|200|{\"MaxResults\":1}", "InitiateAuth|400|{}"}, delimiter = '|')
    void cognitoResponsesKeepDefaultAndConfiguredExposedHeaders(String action, int status, String body) {
        given()
            .header("Origin", "https://ui.example.test")
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(status)
            .header("Access-Control-Allow-Origin", equalTo("https://ui.example.test"))
            .header("Access-Control-Expose-Headers", containsString("x-visible-header"))
            .header("Access-Control-Expose-Headers", containsString("x-amzn-RequestId"))
            .header("Access-Control-Expose-Headers", containsString("x-amzn-ErrorType"))
            .header("Access-Control-Expose-Headers", containsString("x-amzn-ErrorMessage"))
            .header("Access-Control-Expose-Headers", containsString("Date"));
    }

    @Test
    void cognitoResponsesFromUnlistedOriginsGetNoCorsHeaders() {
        given()
            .header("Origin", "https://not-allowed.example.test")
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService.ListUserPools")
            .contentType("application/x-amz-json-1.1")
            .body("{\"MaxResults\":1}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", nullValue())
            .header("Access-Control-Expose-Headers", nullValue());
    }

    @Test
    void requestFromUnlistedOriginGetsNoGlobalCorsHeaders() {
        given()
            .header("Origin", "https://not-allowed.example.test")
            .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
            .contentType("application/x-amz-json-1.0")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void preflightFromUnlistedOriginGetsNoGlobalCorsHeaders() {
        given()
            .header("Origin", "https://not-allowed.example.test")
            .header("Access-Control-Request-Method", "PUT")
        .when()
            .options("/my-bucket/some-key")
        .then()
            .statusCode(403)
            .header("Access-Control-Allow-Origin", nullValue());
    }
}
