package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.proxy.ContextValueResolver;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class WebSocketRequestParametersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ContextValueResolver RESOLVER = new ContextValueResolver(MAPPER);

    private static final JsonNode MESSAGE = MAPPER.readTree("""
            {"requestContext":{"connectionId":"conn-1","routeKey":"SendEvent","eventType":"MESSAGE",
                               "connectedAt":1000,"identity":{"sourceIp":"203.0.113.9"}},
             "body":"{\\"action\\":\\"SendEvent\\",\\"payload\\":{\\"a\\":1,\\"id\\":\\"i-1\\",\\"tags\\":[\\"t-1\\"]}}"}
            """);

    private static final JsonNode CONNECT = MAPPER.readTree("""
            {"requestContext":{"connectionId":"conn-2","routeKey":"$connect","eventType":"CONNECT"},
             "headers":{"X-Client":"cli-1","Host":"example"},
             "queryStringParameters":{"token":"abc","n":"1"}}
            """);

    @Test
    void staticValueMapsToAHeader() {
        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                Map.of("integration.request.header.Content-Type", "'application/x-www-form-urlencoded'"),
                MESSAGE, Map.of(), RESOLVER);

        assertEquals("application/x-www-form-urlencoded", mapped.headers().get("content-type"));
    }

    @Test
    void contextStageVariableAndBodySourcesResolve() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.X-Connection", "context.connectionId");
        parameters.put("integration.request.header.X-Source", "context.identity.sourceIp");
        parameters.put("integration.request.header.X-Connected", "context.connectedAt");
        parameters.put("integration.request.querystring.env", "stageVariables.env");
        parameters.put("integration.request.querystring.item", "route.request.body.payload.id");
        parameters.put("integration.request.querystring.count", "route.request.body.payload.a");
        parameters.put("integration.request.querystring.first", "route.request.body.payload.tags[0]");

        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                parameters, MESSAGE, Map.of("env", "dev"), RESOLVER);

        assertEquals("conn-1", mapped.headers().get("X-Connection"));
        assertEquals("203.0.113.9", mapped.headers().get("X-Source"));
        assertEquals("1000", mapped.headers().get("X-Connected"));
        assertEquals(Map.of("env", "dev", "item", "i-1", "count", "1", "first", "t-1"), mapped.querystring());
    }

    @Test
    void aConnectRouteMapsItsContextWithoutAMessage() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.querystring.connection", "context.connectionId");
        parameters.put("integration.request.querystring.event", "context.eventType");
        parameters.put("integration.request.querystring.item", "route.request.body.payload.id");

        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                parameters, CONNECT, Map.of(), RESOLVER);

        assertEquals(Map.of("connection", "conn-2", "event", "CONNECT"), mapped.querystring());
    }

    @Test
    void aConnectRouteMapsTheHandshakesHeadersCaseInsensitivelyAndItsQueryString() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.X-Client", "route.request.header.x-client");
        parameters.put("integration.request.querystring.token", "route.request.querystring.token");
        parameters.put("integration.request.querystring.missing", "route.request.querystring.Token");
        parameters.put("integration.request.querystring.absent", "route.request.header.Authorization");

        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                parameters, CONNECT, Map.of(), RESOLVER);

        assertEquals("cli-1", mapped.headers().get("X-Client"));
        assertEquals(Map.of("token", "abc"), mapped.querystring());
    }

    @Test
    void aSourceThatResolvesToNothingLeavesTheParameterUnset() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.X-Missing", "context.authorizer.tenant");
        parameters.put("integration.request.header.X-Object", "context.identity");
        // A message event carries no handshake headers or query string: only the $connect event does.
        parameters.put("integration.request.header.X-Handshake", "route.request.header.Authorization");
        parameters.put("integration.request.header.X-Query", "route.request.querystring.token");
        parameters.put("integration.request.header.X-Body", "route.request.body.nothing");
        parameters.put("integration.request.header.X-Stage", "stageVariables.unset");

        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                parameters, MESSAGE, Map.of(), RESOLVER);

        assertFalse(mapped.headers().containsKey("X-Missing"));
        assertFalse(mapped.headers().containsKey("X-Object"));
        assertFalse(mapped.headers().containsKey("X-Handshake"));
        assertFalse(mapped.headers().containsKey("X-Query"));
        assertFalse(mapped.headers().containsKey("X-Body"));
        assertFalse(mapped.headers().containsKey("X-Stage"));
    }

    @Test
    void withoutAnEventOnlyStaticValuesAndStageVariablesResolve() {
        assertEquals("v", WebSocketRequestParameters.resolve("'v'", null, Map.of(), RESOLVER));
        assertEquals("dev",
                WebSocketRequestParameters.resolve("stageVariables.env", null, Map.of("env", "dev"), RESOLVER));
        assertNull(WebSocketRequestParameters.resolve("context.connectionId", null, Map.of(), RESOLVER));
    }
}
