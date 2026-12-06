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
import tools.jackson.databind.JsonNode;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@link ApiGatewayExecuteController#buildV2ProxyEvent} populates
 * {@code pathParameters} in the Lambda event payload for HTTP API (V2) integrations.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class BuildV2ProxyEventPathParametersTest {

    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uriInfo;

    @BeforeEach
    void setUp() throws Exception {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");

        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(headers.getHeaderString("User-Agent")).thenReturn(null);

        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/api/stage/trpc/health"));

        controller = new ApiGatewayExecuteController(
                null, null, null, null,
                regionResolver, JacksonConfig.jsonMapper(), null,
                null, null, null, null, new ApiGatewayExecuteRouteContext(), null, null, null
        , null, null, null, new HttpProxyInvoker());
    }

    @Test
    void greedyProxyRoutePopulatesPathParameters() throws Exception {
        String json = controller.buildV2ProxyEvent(
                "POST", "/trpc/health", "ANY /{proxy+}",
                "abc123", "us-west-2", "$default", headers, uriInfo, null, "req-1");
        JsonNode event = JacksonConfig.jsonMapper().readTree(json);
        assertTrue(event.has("pathParameters"), "pathParameters must be present");
        assertEquals("trpc/health", event.get("pathParameters").get("proxy").asString());
        assertEquals("abc123.execute-api.us-west-2.amazonaws.com",
                event.get("requestContext").get("domainName").asString());
    }

    @Test
    void namedParamRoutePopulatesPathParameters() throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/api/stage/users/42"));
        String json = controller.buildV2ProxyEvent(
                "GET", "/users/42", "GET /users/{id}",
                "abc123", "us-east-2", "$default", headers, uriInfo, null, "req-2");
        JsonNode event = JacksonConfig.jsonMapper().readTree(json);
        assertTrue(event.has("pathParameters"), "pathParameters must be present");
        assertEquals("42", event.get("pathParameters").get("id").asString());
    }

    @Test
    void underscoredParamNameIsPreservedInPathParameters() throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/api/stage/key-ids/key-42"));
        String json = controller.buildV2ProxyEvent(
                "GET", "/key-ids/key-42", "GET /key-ids/{key_id1}",
                "abc123", "us-east-2", "$default", headers, uriInfo, null, "req-underscore");
        JsonNode event = JacksonConfig.jsonMapper().readTree(json);
        assertEquals("key-42", event.get("pathParameters").get("key_id1").asString());
    }

    @Test
    void defaultRouteOmitsPathParameters() throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/api/stage/anything"));
        String json = controller.buildV2ProxyEvent(
                "GET", "/anything", "$default",
                "abc123", "us-east-1", "$default", headers, uriInfo, null, "req-3");
        JsonNode event = JacksonConfig.jsonMapper().readTree(json);
        assertFalse(event.has("pathParameters"), "pathParameters must be absent for $default route");
    }
}
