package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Exercises real HTTP routing and event construction, with the Lambda service mocked. */
@QuarkusTest
class LambdaUrlRoutingIntegrationTest {

    private static final String URL_ID = "encoded-path-url";
    private static final String HOST = URL_ID + ".lambda-url.us-east-1.localhost";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:encoded-path";
    private static final String RAW_QUERY = "q=a%2525";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    private LambdaFunction function;

    @BeforeEach
    void echoInvocationEvent() {
        function = new LambdaFunction();
        function.setFunctionName("encoded-path");
        function.setFunctionArn(FUNCTION_ARN);
        function.setAccountId("000000000000");
        when(lambdaService.getTargetByUrlId(URL_ID)).thenReturn(function);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(call -> {
                    String event = new String(call.getArgument(1, byte[].class), StandardCharsets.UTF_8);
                    byte[] payload = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                            .put("statusCode", 200).put("body", event));
                    return new InvokeResult(200, null, payload, null, "encoded-path-request");
                });
    }

    @ParameterizedTest
    @CsvSource({
            "/, /",
            "/plain, /plain",
            "/x%25y, /x%y",
            "/trailing%25, /trailing%",
            "/a%252Fb, /a%2Fb",
            "/a%2Fb, /a/b",
            "/a%20b, /a b",
            "/a%3Fb%23c, /a?b#c",
            "/a+b, /a+b",
            "/caf%C3%A9, /café"
    })
    void hostRewriteMatchesPathStyleEventPaths(String path, String expectedPath) throws Exception {
        Response hosted = given().urlEncodingEnabled(false).header("Host", HOST)
                .when().get(path + "?" + RAW_QUERY);
        assertEvent(hosted, expectedPath, "GET");

        Response pathStyle = given().urlEncodingEnabled(false)
                .when().get("/lambda-url/" + URL_ID + path + "?" + RAW_QUERY);
        assertEvent(pathStyle, expectedPath, "GET");
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "DELETE", "PATCH"})
    void hostRewritePreservesPercentPathsForBodyMethods(String method) throws Exception {
        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .contentType("text/plain").body("request body")
                .when().request(method, "/x%25y?" + RAW_QUERY);

        JsonNode event = assertEvent(response, "/x%y", method);
        assertEquals("request body", event.path("body").asString());
    }

    @Test
    void optionsWithoutCorsConfigurationInvokesFunction() throws Exception {
        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://web.example.test")
                .header("Access-Control-Request-Method", "POST")
                .when().request("OPTIONS", "/chats?" + RAW_QUERY);

        assertEvent(response, "/chats", "OPTIONS");
    }

    @Test
    void optionsWithoutCorsConfigurationForwardsPayload() throws Exception {
        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .contentType("text/plain").body("probe payload")
                .when().request("OPTIONS", "/chats?" + RAW_QUERY);

        JsonNode event = assertEvent(response, "/chats", "OPTIONS");
        assertEquals("probe payload", event.path("body").asString());
        assertEquals(false, event.path("isBase64Encoded").asBoolean());
    }

    @Test
    void pathStyleOptionsWithoutCorsConfigurationInvokesFunction() throws Exception {
        Response response = given().urlEncodingEnabled(false)
                .when().request("OPTIONS", "/lambda-url/" + URL_ID + "/chats?" + RAW_QUERY);

        assertEvent(response, "/chats", "OPTIONS");
    }

    @Test
    void optionsForUnknownFunctionUrlRemainsNotFound() {
        Response response = given().urlEncodingEnabled(false)
                .header("Origin", "https://web.example.test")
                .header("Access-Control-Request-Method", "POST")
                .when().request("OPTIONS", "/lambda-url/unknown/chats");

        assertEquals(404, response.statusCode());
    }

    @Test
    void configuredCorsAnswersPreflightWithoutInvokingFunction() {
        configureCors();

        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://web.example.test")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type")
                .when().request("OPTIONS", "/chats");

        assertEquals(200, response.statusCode());
        assertEquals("https://web.example.test", response.getHeader("Access-Control-Allow-Origin"));
        assertEquals("POST", response.getHeader("Access-Control-Allow-Methods"));
        assertEquals("content-type", response.getHeader("Access-Control-Allow-Headers"));
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"));
        assertEquals("300", response.getHeader("Access-Control-Max-Age"));
        verify(lambdaService, never()).invokeArn(eq(FUNCTION_ARN), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void configuredCorsAddsHeadersToFunctionResponse() throws Exception {
        configureCors();

        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://web.example.test")
                .when().get("/chats");

        assertEquals(200, response.statusCode());
        assertEquals("https://web.example.test", response.getHeader("Access-Control-Allow-Origin"));
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"));
        assertEquals("GET", MAPPER.readTree(response.asString())
                .path("requestContext").path("http").path("method").asString());
    }

    @Test
    void configuredCorsDoesNotGrantAnUnlistedOrigin() {
        configureCors();

        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://unlisted.example.test")
                .header("Access-Control-Request-Method", "POST")
                .when().request("OPTIONS", "/chats");

        assertEquals(200, response.statusCode());
        assertNull(response.getHeader("Access-Control-Allow-Origin"));
        assertEquals("Origin", response.getHeader("Vary"));
        verify(lambdaService, never()).invokeArn(eq(FUNCTION_ARN), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void configuredCorsVariesCachedResponsesByOrigin() {
        configureCors();
        function.getUrlConfig().getCors().setAllowOrigins(new String[] {
                "https://web.example.test", "https://other.example.test"});

        Response first = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://web.example.test")
                .when().get("/chats");
        Response second = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://other.example.test")
                .when().get("/chats");

        assertEquals("https://web.example.test", first.getHeader("Access-Control-Allow-Origin"));
        assertEquals("https://other.example.test", second.getHeader("Access-Control-Allow-Origin"));
        assertEquals("Origin", first.getHeader("Vary"));
        assertEquals("Origin", second.getHeader("Vary"));
    }

    @Test
    void configuredCorsVariesResponseWithoutOrigin() {
        configureCors();

        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .when().get("/chats");

        assertEquals(200, response.statusCode());
        assertNull(response.getHeader("Access-Control-Allow-Origin"));
        assertEquals("Origin", response.getHeader("Vary"));
    }

    @Test
    void configuredCorsIsAddedToInvocationErrorResponse() {
        configureCors();
        doThrow(new AwsException("TooManyRequestsException", "throttled", 429))
                .when(lambdaService).invokeArn(eq(FUNCTION_ARN), any(byte[].class),
                        eq(InvocationType.RequestResponse));

        Response response = given().urlEncodingEnabled(false).header("Host", HOST)
                .header("Origin", "https://web.example.test")
                .when().get("/chats");

        assertEquals(429, response.statusCode());
        assertEquals("https://web.example.test", response.getHeader("Access-Control-Allow-Origin"));
        assertEquals("throttled", response.asString());
    }

    private void configureCors() {
        LambdaUrlConfig.Cors cors = new LambdaUrlConfig.Cors();
        cors.setAllowOrigins(new String[] {"https://web.example.test"});
        cors.setAllowMethods(new String[] {"POST"});
        cors.setAllowHeaders(new String[] {"content-type"});
        cors.setAllowCredentials(true);
        cors.setMaxAge(300);
        LambdaUrlConfig config = new LambdaUrlConfig();
        config.setCors(cors);
        function.setUrlConfig(config);
    }

    private static JsonNode assertEvent(Response response, String expectedPath, String method) throws Exception {
        assertEquals(200, response.statusCode(), response::asString);
        JsonNode event = MAPPER.readTree(response.asString());
        assertEquals(expectedPath, event.path("rawPath").asString());
        assertEquals(expectedPath, event.path("requestContext").path("http").path("path").asString());
        assertEquals(method, event.path("requestContext").path("http").path("method").asString());
        assertEquals(RAW_QUERY, event.path("rawQueryString").asString());
        assertEquals("a%25", event.path("queryStringParameters").path("q").asString());
        return event;
    }
}
