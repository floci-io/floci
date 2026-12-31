package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.Cors;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code CorsConfiguration} of an {@code AWS::Serverless::HttpApi}, read back from the deployed API
 * and from its answer to a browser's preflight.
 */
@QuarkusTest
class SamHttpApiCorsIntegrationTest {

    private static final String ORIGIN = "https://app.example.com";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sam-http-api-cors");

    @Test
    void theObjectFormConfiguresTheApiWithResolvedValues() {
        String apiId = deploy("""
                CorsConfiguration:
                        AllowOrigins: [!Ref Origin]
                        AllowMethods: !If [Restricted, [GET, POST], ['*']]
                        AllowHeaders: !Ref Headers
                        ExposeHeaders: !If [Restricted, !Ref AWS::NoValue, [x-request-id]]
                        MaxAge: !Ref Age
                        AllowCredentials: true""");

        assertEquals(Cors.builder().allowOrigins(ORIGIN).allowMethods("GET", "POST")
                .allowHeaders("authorization", "content-type").maxAge(600).allowCredentials(true).build(), cors(apiId));
        preflight(apiId, ORIGIN)
                .header("Access-Control-Allow-Origin", equalTo(ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo("GET,POST"))
                .header("Access-Control-Max-Age", equalTo("600"))
                .header("Access-Control-Allow-Credentials", equalTo("true"));
        preflight(apiId, "https://other.example.com").header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void trueAllowsEveryOrigin() {
        String apiId = deploy("CorsConfiguration: true");

        assertEquals(List.of("*"), cors(apiId).allowOrigins());
    }

    private String deploy(String corsProperty) {
        return CfnStackWaits.output(stack.create("""
            Transform: AWS::Serverless-2016-10-31
            Parameters:
              Origin: {Type: String, Default: '%s'}
              Headers: {Type: CommaDelimitedList, Default: 'authorization,content-type'}
              Age: {Type: Number, Default: 600}
            Conditions:
              Restricted: !Equals [a, a]
            Resources:
              Api:
                Type: AWS::Serverless::HttpApi
                Properties:
                  %s
            Outputs:
              ApiId: {Value: !Ref Api}
            """.formatted(ORIGIN, corsProperty)), "ApiId");
    }

    private Cors cors(String apiId) {
        return stack.client(ApiGatewayV2Client.builder()).getApi(r -> r.apiId(apiId)).corsConfiguration();
    }

    private static ValidatableResponse preflight(String apiId, String origin) {
        return given().header("Host", apiId + ".execute-api.localhost.floci.io")
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "GET")
                .when().options("/hello").then().statusCode(204);
    }
}
