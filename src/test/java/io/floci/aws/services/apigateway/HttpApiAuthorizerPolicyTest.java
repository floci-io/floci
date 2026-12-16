package io.floci.aws.services.apigateway;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.AuthorizerPolicyFixtures;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HttpApiAuthorizerPolicyTest {

    private ObjectMapper mapper;
    private ApiGatewayV2Service gateway;
    private LambdaService lambda;
    private HttpHeaders headers;
    private UriInfo uri;
    private CurrentVertxRequest currentVertxRequest;
    private HttpServerRequest request;
    private SocketAddress remoteAddress;

    @BeforeEach
    void setUp() {
        mapper = JacksonConfig.jsonMapper();
        gateway = mock(ApiGatewayV2Service.class);
        lambda = mock(LambdaService.class);
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        currentVertxRequest = mock(CurrentVertxRequest.class);
        RoutingContext routingContext = mock(RoutingContext.class);
        request = mock(HttpServerRequest.class);
        HttpConnection connection = mock(HttpConnection.class);
        remoteAddress = mock(SocketAddress.class);
        when(currentVertxRequest.getCurrent()).thenReturn(routingContext);
        when(routingContext.request()).thenReturn(request);
        when(request.connection()).thenReturn(connection);
        when(connection.remoteAddress()).thenReturn(remoteAddress);
        when(request.remoteAddress()).thenReturn(remoteAddress);
        when(remoteAddress.host()).thenReturn("127.0.0.1");
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/test/items"));
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "backend"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    JsonNode event = mapper.readTree((byte[]) invocation.getArgument(2));
                    assertEquals(7, event.at("/requestContext/authorizer/lambda/tenant/id").asInt());
                    return result("{\"statusCode\":200,\"body\":\"allowed\"}");
                });
    }

    static Stream<Arguments> httpPolicies() {
        return Stream.of("1.0", "2.0").flatMap(version -> AuthorizerPolicyFixtures.policies().map(policy -> {
            Object[] arguments = policy.get();
            return Arguments.of(version, arguments[0], arguments[1], arguments[2]);
        }));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("httpPolicies")
    void evaluatesAllStatementsAgainstRequestArn(String version, String scenario, String statements, int expectedStatus) {
        assertPolicy(version, statements, expectedStatus);
    }

    private void assertPolicy(String version, String statements, int expectedStatus) {
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "authorizer"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    JsonNode event = mapper.readTree((byte[]) invocation.getArgument(2));
                    String arn = event.path("1.0".equals(version) ? "methodArn" : "routeArn").asString();
                    assertEquals("arn:aws:execute-api:us-east-1:000000000000:api/test/GET/items", arn);
                    String rendered = AuthorizerPolicyFixtures.renderStatements(statements, arn);
                    return result("{\"principalId\":\"user\",\"policyDocument\":{\"Version\":\"2012-10-17\","
                            + "\"Statement\":" + rendered + "},\"context\":{\"tenant\":{\"id\":7}}}");
                });
        ApiGatewayExecuteController controller = controller(version, false);
        try (Response response = controller.handleGet(headers, uri, "api", "test", "items")) {
            assertEquals(expectedStatus, response.getStatus(), "payload version " + version);
        }
        verify(lambda, times(expectedStatus == 200 ? 1 : 0))
                .invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "backend"), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.42", "2001:db8::42"})
    void sourceIpConditionsUseTransportAddress(String sourceIp) {
        when(remoteAddress.host()).thenReturn(sourceIp);
        when(headers.getHeaderString("X-Forwarded-For")).thenReturn("198.51.100.42");
        String statements = "[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"" + sourceIp + "\"}}}]";
        assertPolicy("2.0", statements, 403);
    }

    /** A request whose connection names no address has no {@code aws:SourceIp}: loopback does not stand in. */
    @ParameterizedTest
    @CsvSource({"1.0, true, 403", "2.0, true, 403", "1.0, false, 200", "2.0, false, 200"})
    void aRequestWithoutAnAddressMeetsNoSourceIpCondition(String version, boolean conditioned, int expectedStatus) {
        when(request.remoteAddress()).thenReturn(null);
        String condition = conditioned ? ",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.1\"}}" : "";
        assertPolicy(version, "[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"" + condition + "}]",
                expectedStatus);
    }

    @ParameterizedTest
    @CsvSource({
            "1.0, 203.0.113.42, /requestContext/identity/sourceIp",
            "1.0, 2001:db8::42, /requestContext/identity/sourceIp",
            "2.0, 203.0.113.42, /requestContext/http/sourceIp",
            "2.0, 2001:db8::42, /requestContext/http/sourceIp"
    })
    void authorizerAndProxyEventsCarryTransportAddress(String version, String sourceIp, String authorizerField) {
        when(remoteAddress.host()).thenReturn(sourceIp);
        when(headers.getHeaderString("X-Forwarded-For")).thenReturn("198.51.100.42");
        AtomicReference<JsonNode> authorizerEvent = new AtomicReference<>();
        AtomicReference<JsonNode> backendEvent = new AtomicReference<>();
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "authorizer"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    authorizerEvent.set(mapper.readTree((byte[]) invocation.getArgument(2)));
                    return result("{\"principalId\":\"user\",\"policyDocument\":{\"Version\":\"2012-10-17\","
                            + "\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}}");
                });
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "backend"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    backendEvent.set(mapper.readTree((byte[]) invocation.getArgument(2)));
                    return result("{\"statusCode\":200,\"body\":\"allowed\"}");
                });

        try (Response response = controller(version, false).handleGet(headers, uri, "api", "test", "items")) {
            assertEquals(200, response.getStatus(), "payload version " + version);
        }

        assertEquals(sourceIp, authorizerEvent.get().at(authorizerField).asString());
        assertEquals(sourceIp, backendEvent.get().at("/requestContext/http/sourceIp").asString());
    }

    @ParameterizedTest
    @CsvSource({
            "1.0, 2001:db8::42, 403",
            "2.0, 2001:db8::42, 403",
            "1.0, 2001:db9::42, 200",
            "2.0, 2001:db9::42, 200",
            "2.0, 203.0.113.42, 200"
    })
    void ipv6CidrDenyOverridesAllow(String version, String sourceIp, int expectedStatus) {
        when(remoteAddress.host()).thenReturn(sourceIp);
        String statements = """
                [{"Effect":"Allow","Action":"*","Resource":"*"},
                 {"Effect":"Deny","Action":"*","Resource":"*",
                  "Condition":{"IpAddress":{"aws:SourceIp":"2001:db8::/32"}}}]
                """;
        assertPolicy(version, statements, expectedStatus);
    }

    @ParameterizedTest
    @CsvSource({"https, 200", "http, 403"})
    void secureTransportConditionUsesRequestScheme(String scheme, int expectedStatus) {
        when(uri.getRequestUri()).thenReturn(URI.create(scheme + "://localhost/execute-api/api/test/items"));
        String statements = """
                [{"Effect":"Allow","Action":"*","Resource":"*",
                  "Condition":{"Bool":{"aws:SecureTransport":"true"}}}]
                """;
        assertPolicy("2.0", statements, expectedStatus);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void simpleResponsesUseIsAuthorized(boolean authorized) {
        when(lambda.invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "authorizer"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(result("{\"isAuthorized\":" + authorized + ",\"context\":{\"tenant\":{\"id\":7}}}"));
        try (Response response = controller("2.0", true).handleGet(headers, uri, "api", "test", "items")) {
            assertEquals(authorized ? 200 : 403, response.getStatus());
        }
        verify(lambda, times(authorized ? 1 : 0))
                .invokeTarget(eq("us-east-1"), eq("arn:aws:lambda:us-east-1:000000000000:function:" + "backend"), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    private ApiGatewayExecuteController controller(String version, boolean simpleResponses) {
        Authorizer authorizer = new Authorizer();
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri("arn:aws:lambda:us-east-1:000000000000:function:authorizer");
        authorizer.setAuthorizerPayloadFormatVersion(version);
        authorizer.setEnableSimpleResponses(simpleResponses);
        Route route = new Route();
        route.setRouteKey("GET /items");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        route.setTarget("integrations/backend");
        Integration integration = new Integration();
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("arn:aws:lambda:us-east-1:000000000000:function:backend");
        integration.setPayloadFormatVersion("2.0");
        when(gateway.getApi("us-east-1", "api")).thenReturn(new Api());
        when(gateway.findMatchingRoute("us-east-1", "api", "GET", "/items")).thenReturn(route);
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        when(gateway.getIntegration("us-east-1", "api", "backend")).thenReturn(integration);

        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext(currentVertxRequest,
                new ProxyPeerAddresses());
        routeContext.routeToHttpApi("us-east-1");
        return new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver("us-east-1", "000000000000"), mapper, null, null, null, null, null,
                routeContext, null, null, null, null, new AuthorizerPolicyEvaluator(new IamPolicyEvaluator(mapper)), null, new HttpProxyInvoker());
    }

    private InvokeResult result(String payload) {
        return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
    }
}
