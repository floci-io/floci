package io.floci.aws.services.lambda;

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
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Function URL with {@code AuthType} {@code AWS_IAM} over real HTTP, with the Lambda service mocked. */
@QuarkusTest
class LambdaUrlIamAuthIntegrationTest {

    private static final String URL_ID = "iam-auth-url";
    private static final String HOST = URL_ID + ".lambda-url.us-east-1.localhost";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:iam-auth";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    @BeforeEach
    void echoInvocationEvent() {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("iam-auth");
        function.setFunctionArn(FUNCTION_ARN);
        function.setAccountId("000000000000");
        LambdaUrlConfig config = new LambdaUrlConfig();
        config.setAuthType("AWS_IAM");
        function.setUrlConfig(config);
        when(lambdaService.getTargetByUrlId(URL_ID)).thenReturn(function);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(call -> {
                    String event = new String(call.getArgument(1, byte[].class), StandardCharsets.UTF_8);
                    byte[] payload = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                            .put("statusCode", 200).put("body", event));
                    return new InvokeResult(200, null, payload, null, "iam-auth-request");
                });
    }

    private static Map<String, String> sign(String secretKey, String service, Instant at) {
        SdkHttpFullRequest request = SdkHttpFullRequest.builder()
                .method(SdkHttpMethod.GET)
                .uri(URI.create("http://" + HOST + "/hello?a=1"))
                .putHeader("X-Amz-Content-SHA256", "UNSIGNED-PAYLOAD")
                .build();
        SdkHttpRequest signed = AwsV4HttpSigner.create().sign(sign -> sign
                .identity(AwsCredentialsIdentity.create("test", secretKey))
                .request(request)
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, service)
                .putProperty(AwsV4HttpSigner.REGION_NAME, "us-east-1")
                .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(at, ZoneOffset.UTC))).request();
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> header : signed.headers().entrySet()) {
            if (!"Host".equalsIgnoreCase(header.getKey())) {
                headers.put(header.getKey(), String.join(",", header.getValue()));
            }
        }
        return headers;
    }

    private static Response get(Map<String, String> headers) {
        return given().header("Host", HOST).headers(headers).when().get("/hello?a=1");
    }

    @Test
    void unsignedRequestIsForbidden() {
        assertEquals(403, get(Map.of()).statusCode());
        verify(lambdaService, never()).invokeArn(any(), any(byte[].class), any());
    }

    @Test
    void wrongSecretIsForbidden() {
        assertEquals(403, get(sign("not-test", "lambda", Instant.now())).statusCode());
    }

    @Test
    void wrongServiceIsForbidden() {
        assertEquals(403, get(sign("test", "s3", Instant.now())).statusCode());
    }

    @Test
    void signedRequestInvokesWithTheCallerInTheEvent() throws Exception {
        Response response = get(sign("test", "lambda", Instant.now()));
        assertEquals(200, response.statusCode(), response::asString);
        JsonNode iam = MAPPER.readTree(response.asString()).path("requestContext").path("authorizer").path("iam");
        assertEquals("test", iam.path("accessKey").asString());
        assertEquals("000000000000", iam.path("accountId").asString());
        assertEquals("arn:aws:iam::000000000000:root", iam.path("userArn").asString());
    }
}
