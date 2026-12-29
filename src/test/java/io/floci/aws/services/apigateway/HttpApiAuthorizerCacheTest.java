package io.floci.aws.services.apigateway;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How long and for whom an HTTP API keeps what a Lambda authorizer returned. */
class HttpApiAuthorizerCacheTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:";
    private static final String STAGE = "test";
    private static final String ALLOW = "{\"isAuthorized\":true,\"context\":{\"tenant\":{\"id\":7}}}";
    private static final String DENY = "{\"isAuthorized\":false}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ApiGatewayV2Service apis =
            ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);
    private final LambdaService lambda = mock(LambdaService.class);
    private String apiId;
    private ApiGatewayExecuteController controller;

    @BeforeEach
    void setUp() {
        apiId = apis.createApi(REGION, Map.of("name", "cache", "protocolType", "HTTP")).getApiId();
        apis.createStage(REGION, apiId, Map.of("stageName", STAGE));
        when(lambda.invokeTarget(eq(REGION), contains("backend"), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(result("{\"statusCode\":200,\"body\":\"ok\"}", null));
        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext(
                mock(CurrentVertxRequest.class), new ProxyPeerAddresses());
        routeContext.routeToHttpApi(REGION);
        controller = new ApiGatewayExecuteController(null, null, apis, lambda, new RegionResolver(REGION, ACCOUNT),
                mapper, null, null, null, null, null, routeContext, null, new RequestContext(), null, null,
                new AuthorizerPolicyEvaluator(new IamPolicyEvaluator(mapper)), null, new HttpProxyInvoker());
    }

    @Test
    void aDecisionIsKeptForItsIdentityUntilTheStageIsReset() {
        guard(300, true, List.of("$request.header.Authorization"));
        authorizerReturns(DENY);
        assertEquals(403, call("/items", "alpha"));

        authorizerReturns(ALLOW);
        assertEquals(403, call("/items", "alpha"), "the denial is kept");
        assertEquals(200, call("/items", "bravo"));
        assertEquals(200, call("/other", "bravo"), "a simple response holds for every route");
        verifyAuthorizerCalls(2);

        apis.resetAuthorizersCache(REGION, apiId, STAGE);
        assertEquals(200, call("/items", "alpha"));
        verifyAuthorizerCalls(3);
    }

    @Test
    void deletingTheApiDropsItsKeptAndPendingResults() {
        HttpApiAuthorizerKey kept = key(apiId, "alpha");
        HttpApiAuthorizerKey pending = key(apiId, "bravo");
        HttpApiAuthorizerKey other = key("other", "alpha");
        AuthorizerResultCache<HttpApiAuthorizerKey, JsonNode> results = apis.authorizerResults();
        keep(results, kept);
        keep(results, other);
        try (AuthorizerResultCache.Invocation<JsonNode> running = results.beginInvocation(pending)) {
            apis.deleteApi(REGION, apiId);
            running.cache(mapper.createObjectNode());
        }

        assertNull(results.get(kept));
        assertNull(results.get(pending));
        assertNotNull(results.get(other));
    }

    private void keep(AuthorizerResultCache<HttpApiAuthorizerKey, JsonNode> results, HttpApiAuthorizerKey key) {
        try (AuthorizerResultCache.Invocation<JsonNode> invocation = results.beginInvocation(key)) {
            invocation.cache(mapper.createObjectNode());
        }
    }

    private static HttpApiAuthorizerKey key(String api, String identity) {
        return new HttpApiAuthorizerKey(new StageScope(ACCOUNT, REGION, api, STAGE), "auth", FUNCTION, "2.0", true,
                List.of("$request.header.Authorization"), 300, List.of(identity));
    }

    @Test
    void aKeptPolicyIsEvaluatedOnEachRequestedRoute() {
        guard(300, false, List.of("$request.header.Authorization"));
        authorizerReturns("""
                {"principalId":"p","policyDocument":{"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":"execute-api:Invoke",
                 "Resource":"arn:aws:execute-api:us-east-1:000000000000:%s/%s/GET/items"}]}}
                """.formatted(apiId, STAGE));

        assertEquals(200, call("/items", "alpha"));
        assertEquals(403, call("/other", "alpha"));
        assertEquals(200, call("/items", "alpha"));
        verifyAuthorizerCalls(1);
    }

    @Test
    void theRouteKeyAsAnIdentitySourceKeepsAResultPerRoute() {
        guard(300, true, List.of("$request.header.Authorization", "$context.routeKey"));
        authorizerReturns(ALLOW);

        call("/items", "alpha");
        call("/other", "alpha");
        call("/items", "alpha");

        verifyAuthorizerCalls(2);
    }

    @Test
    void nothingIsKeptWithoutATtlOrAnIdentitySource() {
        authorizerReturns(ALLOW);
        guard(0, true, List.of("$request.header.Authorization"));
        call("/items", "alpha");
        call("/items", "alpha");
        verifyAuthorizerCalls(2);

        apis.getRoutes(REGION, apiId).forEach(route -> apis.deleteRoute(REGION, apiId, route.getRouteId()));
        guard(300, true, List.of());
        call("/items", "alpha");
        call("/items", "alpha");
        verifyAuthorizerCalls(4);
    }

    @Test
    void aFailedAuthorizerIsAskedAgain() {
        guard(300, true, List.of("$request.header.Authorization"));
        when(lambda.invokeTarget(eq(REGION), contains("authorizer"), any(byte[].class),
                eq(InvocationType.RequestResponse)))
                .thenReturn(result("{}", "Unhandled"), result("{\"other\":1}", null), result(ALLOW, null));

        assertEquals(500, call("/items", "alpha"));
        assertEquals(500, call("/items", "alpha"));
        assertEquals(200, call("/items", "alpha"));
        assertEquals(200, call("/items", "alpha"));
        verifyAuthorizerCalls(3);
    }

    @Test
    void aStageMadeAgainStartsWithNothingKept() {
        guard(300, true, List.of("$request.header.Authorization"));
        authorizerReturns(ALLOW);
        call("/items", "alpha");

        apis.deleteStage(REGION, apiId, STAGE);
        apis.createStage(REGION, apiId, Map.of("stageName", STAGE));

        call("/items", "alpha");
        verifyAuthorizerCalls(2);
    }

    /** Puts one Lambda authorizer in front of GET /items and GET /other. */
    private void guard(int ttlSeconds, boolean simpleResponses, List<String> identitySources) {
        String authorizerId = apis.createAuthorizer(REGION, apiId, Map.of("name", "guard",
                "authorizerType", "REQUEST", "authorizerUri", FUNCTION + "authorizer",
                "authorizerPayloadFormatVersion", "2.0", "enableSimpleResponses", simpleResponses,
                "identitySource", identitySources, "authorizerResultTtlInSeconds", ttlSeconds)).getAuthorizerId();
        String integrationId = apis.createIntegration(REGION, apiId, Map.of("integrationType", "AWS_PROXY",
                "integrationUri", FUNCTION + "backend", "payloadFormatVersion", "2.0")).getIntegrationId();
        for (String path : List.of("/items", "/other")) {
            apis.createRoute(REGION, apiId, Map.of("routeKey", "GET " + path, "authorizationType", "CUSTOM",
                    "authorizerId", authorizerId, "target", "integrations/" + integrationId));
        }
    }

    private void authorizerReturns(String payload) {
        when(lambda.invokeTarget(eq(REGION), contains("authorizer"), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(result(payload, null));
    }

    private void verifyAuthorizerCalls(int calls) {
        verify(lambda, times(calls)).invokeTarget(eq(REGION), contains("authorizer"), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    private int call(String path, String token) {
        MultivaluedHashMap<String, String> sent = new MultivaluedHashMap<>();
        sent.add("Authorization", token);
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(sent);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/" + apiId + "/" + STAGE + path));
        try (Response response = controller.handleGet(headers, uri, apiId, STAGE, path.substring(1))) {
            return response.getStatus();
        }
    }

    private static InvokeResult result(String payload, String functionError) {
        return new InvokeResult(200, functionError, payload.getBytes(StandardCharsets.UTF_8), null, "request");
    }
}
