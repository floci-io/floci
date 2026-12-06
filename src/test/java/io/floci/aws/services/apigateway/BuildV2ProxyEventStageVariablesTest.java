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
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class BuildV2ProxyEventStageVariablesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uriInfo;

    @BeforeEach
    void setUp() throws Exception {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");

        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());

        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/echo"));

        controller = new ApiGatewayExecuteController(
                null, null, null, null,
                regionResolver, MAPPER, null,
                null, null, null, null, new ApiGatewayExecuteRouteContext(), null, null, null, null, null, null, new HttpProxyInvoker());
    }

    @Test
    void includesConfiguredStageVariables() throws Exception {
        JsonNode event = buildEvent(Map.of("mode", "production", "region", "local"));

        assertEquals("production", event.path("stageVariables").path("mode").asString());
        assertEquals("local", event.path("stageVariables").path("region").asString());
    }

    @Test
    void omitsStageVariablesWithoutConfiguredStageVariables() throws Exception {
        JsonNode event = buildEvent(Map.of());

        assertFalse(event.has("stageVariables"));
    }

    @Test
    void authorizerEventsIncludeConfiguredStageVariables() throws Exception {
        for (JsonNode event : buildAuthorizerEvents(Map.of("environment", "review"))) {
            assertEquals("review", event.path("stageVariables").path("environment").asString());
        }
    }

    @Test
    void authorizerEventsRenderNullWithoutConfiguredStageVariables() throws Exception {
        for (JsonNode event : buildAuthorizerEvents(Map.of())) {
            assertTrue(event.path("stageVariables").isNull());
        }
    }

    private JsonNode buildEvent(Map<String, String> stageVariables) throws Exception {
        return MAPPER.readTree(controller.buildV2ProxyEvent(
                "GET", "/echo", "GET /echo", "abc123", "us-east-1", "test",
                headers, uriInfo, null, "req-1", null, null, null, null, stageVariables));
    }

    private List<JsonNode> buildAuthorizerEvents(Map<String, String> stageVariables) throws Exception {
        return List.of(
                controller.buildRequestAuthorizerEventV1(
                        "GET", "/echo", "abc123", "test", "us-east-1",
                        headers, uriInfo, stageVariables),
                controller.buildRequestAuthorizerEventV2(
                        "GET", "/echo", "GET /echo", "abc123", "test", "us-east-1",
                        headers, uriInfo, stageVariables));
    }
}
