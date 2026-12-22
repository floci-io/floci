package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REST (V1) pathParameters must contain exactly the parameters declared by the matched resource.
 * AWS only emits a "proxy" key when the matched resource itself is greedy ({proxy+}); for a plain
 * parameterised resource such as /datasets/{datasetId} it sends {"datasetId": "..."} and nothing
 * else. Integrations that validate the event against a strict schema
 * (additionalProperties: false) reject the request outright when an undeclared key appears.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ProxyEventPathParametersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uriInfo;

    @BeforeEach
    void setUp() throws Exception {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");

        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());

        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getRequestUri()).thenReturn(
                new URI("http://localhost:4566/execute-api/api1/v1/datasets/abc123"));

        controller = new ApiGatewayExecuteController(
                null, null, null, null,
                regionResolver, MAPPER, null,
                null, null, null, null, new ApiGatewayExecuteRouteContext(), null, null, null, null, null, null, new HttpProxyInvoker());
    }

    private JsonNode pathParametersFor(String path, String resourcePath) throws Exception {
        return MAPPER.readTree(controller.buildProxyEvent(
                        "us-east-1", "api1", "GET", path, resourcePath, "res1", "v1", null,
                        headers, uriInfo, null, "req-1", null, null, null, null))
                .get("pathParameters");
    }

    private static List<String> keysOf(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.propertyNames().iterator().forEachRemaining(keys::add);
        java.util.Collections.sort(keys);
        return keys;
    }

    @Test
    void cognitoClaimsRemainNestedInProxyRequestContext() throws Exception {
        JsonNode event = MAPPER.readTree(controller.buildProxyEvent(
                "us-east-1", "api1", "GET", "/datasets/abc123", "/datasets/{datasetId}",
                "res1", "v1", null, headers, uriInfo, null, "req-1", "subject-1",
                Map.of("claims", Map.of("sub", "subject-1", "token_use", "access")), null, null));

        JsonNode authorizer = event.path("requestContext").path("authorizer");
        assertEquals("subject-1", authorizer.path("claims").path("sub").asString());
        assertEquals("access", authorizer.path("claims").path("token_use").asString());
    }

    @Test
    void nonGreedyResourceEmitsOnlyItsDeclaredPathParameters() throws Exception {
        JsonNode pp = pathParametersFor("/datasets/abc123", "/datasets/{datasetId}");

        assertEquals(List.of("datasetId"), keysOf(pp),
                "a non-greedy resource must not receive an undeclared \"proxy\" key");
        assertEquals("abc123", pp.get("datasetId").asString());
    }

    @Test
    void greedyResourceReceivesTheRemainderAfterItsLiteralPrefix() throws Exception {
        JsonNode pp = pathParametersFor("/files/a/b/c", "/files/{proxy+}");

        assertEquals(List.of("proxy"), keysOf(pp));
        assertEquals("a/b/c", pp.get("proxy").asString(),
                "the greedy value is the remainder, not the whole request path");
    }

    @Test
    void rootGreedyResourceReceivesTheWholePath() throws Exception {
        JsonNode pp = pathParametersFor("/files/a/b", "/{proxy+}");

        assertEquals(List.of("proxy"), keysOf(pp));
        assertEquals("files/a/b", pp.get("proxy").asString());
    }

    @Test
    void greedyParameterIsNamedByTheTemplate() throws Exception {
        JsonNode pp = pathParametersFor("/assets/img/logo.png", "/assets/{rest+}");

        assertEquals(List.of("rest"), keysOf(pp));
        assertEquals("img/logo.png", pp.get("rest").asString());
    }

    /**
     * Measured in us-east-1: a REST API gives a proxy integration the path as the caller encoded it, in
     * {@code path}, {@code requestContext.path} and {@code pathParameters} alike, an encoded slash included.
     */
    @ParameterizedTest
    @CsvSource({
            "/files/a/b/c, /files/a%2Fb/c, /files/{proxy+}, proxy, a%2Fb/c",
            "/files/a/b, /files/a%2fb, /files/{proxy+}, proxy, a%2fb",
            "/files/a%2Fb, /files/a%252Fb, /files/{proxy+}, proxy, a%252Fb",
            "/files/café/x, /files/caf%C3%A9/x, /files/{proxy+}, proxy, caf%C3%A9/x",
            "/items/a b, /items/a%20b, /items/{id}, id, a%20b",
            "/items/a?b, /items/a%3Fb, /items/{id}, id, a%3Fb",
            "/items/a+b, /items/a+b, /items/{id}, id, a+b",
            "/café/a b, /caf%C3%A9/a%20b, /café/{id}, id, a%20b"})
    void theEventKeepsThePathAsTheCallerEncodedIt(String decoded, String received, String resourcePath,
                                                  String parameter, String value) throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/execute-api/api1/v1" + received));

        JsonNode event = MAPPER.readTree(controller.buildProxyEvent(
                "us-east-1", "api1", "GET", decoded, resourcePath, "res1", "v1", null,
                headers, uriInfo, null, "req-1", null, null, null, null));

        assertEquals(received, event.path("path").asString());
        assertTrue(event.path("requestContext").path("path").asString().endsWith(received));
        assertEquals(value, event.path("pathParameters").path(parameter).asString());
    }

    @Test
    void aTrailingSlashStaysOnThePathButNotOnTheParameter() throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/execute-api/api1/v1/files/a%2Fb/"));

        JsonNode event = MAPPER.readTree(controller.buildProxyEvent(
                "us-east-1", "api1", "GET", "/files/a/b", "/files/{proxy+}", "res1", "v1", null,
                headers, uriInfo, null, "req-1", null, null, null, null));

        assertEquals("/files/a%2Fb/", event.path("path").asString());
        assertEquals("a%2Fb", event.path("pathParameters").path("proxy").asString());
    }

    /**
     * Both paths decode to {@code /files/a/b/c}. {@code /files/a%2Fb/c} matches the resource as received, so its
     * captures are kept, as on AWS. In {@code /files%2Fa/b/c}, which AWS refuses, the encoded slash moves the literal
     * {@code files} out of place, so the parameters keep the values the decoded path was routed with.
     */
    @ParameterizedTest
    @CsvSource({
            "/files/a%2Fb/c, a%2Fb, c",
            "/files%2Fa/b/c, a, b/c"})
    void theReceivedCapturesAreKeptWhenTheReceivedPathMatchesTheResource(String received, String kind, String rest)
            throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/execute-api/api1/v1" + received));

        JsonNode pp = MAPPER.readTree(controller.buildProxyEvent(
                "us-east-1", "api1", "GET", "/files/a/b/c", "/files/{kind}/{rest+}", "res1", "v1", null,
                headers, uriInfo, null, "req-1", null, null, null, null)).get("pathParameters");

        assertEquals(kind, pp.path("kind").asString());
        assertEquals(rest, pp.path("rest").asString());
    }

    @Test
    void greedyResourceBelowAPathParameterReceivesBothParameters() throws Exception {
        JsonNode pp = pathParametersFor("/v1/admin/catalog/scopes/teos/sur-df",
                "/v1/admin/catalog/{kind}/{name+}");

        assertEquals(List.of("kind", "name"), keysOf(pp));
        assertEquals("scopes", pp.get("kind").asString());
        assertEquals("teos/sur-df", pp.get("name").asString());
    }
}
