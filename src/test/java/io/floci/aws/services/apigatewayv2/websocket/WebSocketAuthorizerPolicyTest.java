package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.AuthorizerPolicyEvaluator;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.AuthorizerPolicyFixtures;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebSocketAuthorizerPolicyTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.apigatewayv2.AuthorizerPolicyFixtures#policies")
    void evaluatesAllStatementsAgainstConnectArn(String scenario, String statements, int expectedStatus) throws Exception {
        assertPolicy(statements, expectedStatus, "127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.42", "2001:db8::42"})
    void sourceIpConditionsUseConnectionAddress(String sourceIp) throws Exception {
        String statements = "[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"" + sourceIp + "\"}}}]";
        assertPolicy(statements, 403, sourceIp);
    }

    @ParameterizedTest
    @CsvSource({
            "2001:db8::42, 403",
            "2001:db9::42, 200",
            "203.0.113.42, 200"
    })
    void ipv6CidrDenyOverridesAllow(String sourceIp, int expectedStatus) throws Exception {
        String statements = """
                [{"Effect":"Allow","Action":"*","Resource":"*"},
                 {"Effect":"Deny","Action":"*","Resource":"*",
                  "Condition":{"IpAddress":{"aws:SourceIp":"2001:db8::/32"}}}]
                """;
        assertPolicy(statements, expectedStatus, sourceIp);
    }

    @ParameterizedTest
    @CsvSource({"true, 200", "false, 403"})
    void secureTransportConditionUsesHandshakeScheme(boolean secureTransport, int expectedStatus) throws Exception {
        String statements = """
                [{"Effect":"Allow","Action":"*","Resource":"*",
                  "Condition":{"Bool":{"aws:SecureTransport":"true"}}}]
                """;
        assertPolicy(statements, expectedStatus, "127.0.0.1", secureTransport);
    }

    private void assertPolicy(String statements, int expectedStatus, String sourceIp) throws Exception {
        assertPolicy(statements, expectedStatus, sourceIp, false);
    }

    private void assertPolicy(String statements, int expectedStatus, String sourceIp, boolean secureTransport)
            throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        LambdaService lambda = mock(LambdaService.class);
        Authorizer authorizer = new Authorizer();
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri("arn:aws:lambda:us-east-1:000000000000:function:authorizer");
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        WebSocketProxyEventBuilder builder =
                new WebSocketProxyEventBuilder(mapper, new RegionResolver("us-east-1", "000000000000"));
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "authorizer"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    JsonNode event = mapper.readTree((byte[]) invocation.getArgument(2));
                    String arn = event.path("methodArn").asString();
                    assertEquals("arn:aws:execute-api:us-east-1:000000000000:api/test/$connect", arn);
                    String rendered = AuthorizerPolicyFixtures.renderStatements(statements, arn);
                    String payload = "{\"principalId\":\"user\",\"policyDocument\":{\"Version\":\"2012-10-17\","
                            + "\"Statement\":" + rendered + "},\"context\":{\"principalId\":\"other\",\"tenant\":7}}";
                    return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
                });
        WebSocketAuthorizerService service = new WebSocketAuthorizerService(gateway, lambda, builder, mapper,
                new AuthorizerPolicyEvaluator(new IamPolicyEvaluator(mapper)));
        WebSocketAuthorizerService.AuthorizerResult result = service.invokeAndEvaluate(
                new ConnectionInfo("connection", "api", "test", "us-east-1", 0, 0, sourceIp, "agent"), "auth",
                Map.of(), Map.of(), new RequestConnection(sourceIp, secureTransport, Map.of()), Map.of());
        assertEquals(expectedStatus, result.statusCode());
        assertEquals(expectedStatus == 200, result.allowed());
        if (result.allowed()) {
            // AWS gives the connection's events the principal, which a context key of that name does not replace,
            // and each context value as a string
            assertEquals(Map.of("principalId", "user", "tenant", "7"), result.authorizer());
        } else {
            assertNull(result.authorizer());
        }
    }
}
