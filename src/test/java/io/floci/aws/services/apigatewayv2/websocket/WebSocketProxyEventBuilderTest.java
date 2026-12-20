package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSocketProxyEventBuilderTest {

    private static final Map<String, String> AUTHORIZER = Map.of("principalId", "user", "tenant", "t1", "count", "5");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final WebSocketProxyEventBuilder builder =
            new WebSocketProxyEventBuilder(mapper, new RegionResolver("us-east-1", "000000000000"));

    @Test
    void theConnectEventCarriesWhatTheAuthorizerReturnedAndHowLongItTook() {
        JsonNode authorizer = connect(connection(AUTHORIZER), 218L).path("authorizer");

        assertEquals("user", authorizer.path("principalId").asString());
        assertEquals("t1", authorizer.path("tenant").asString());
        assertTrue(authorizer.path("count").isString());
        assertEquals(218L, authorizer.path("integrationLatency").asLong());
    }

    @Test
    void laterEventsOfTheConnectionCarryItWithoutTheLatency() {
        ConnectionInfo connection = connection(AUTHORIZER);
        for (JsonNode requestContext : new JsonNode[] {message(connection), disconnect(connection)}) {
            JsonNode authorizer = requestContext.path("authorizer");
            assertEquals("user", authorizer.path("principalId").asString());
            assertEquals("5", authorizer.path("count").asString());
            assertFalse(authorizer.has("integrationLatency"));
        }
    }

    @Test
    void aConnectionWithoutAnAuthorizerHasNoAuthorizerInItsEvents() {
        ConnectionInfo connection = connection(null);

        assertFalse(connect(connection, 0L).has("authorizer"));
        assertFalse(message(connection).has("authorizer"));
        assertFalse(disconnect(connection).has("authorizer"));
    }

    @Test
    void onlyAMessageEventHasAMessageIdAndEachEventOneRequestId() {
        ConnectionInfo connection = connection(null);
        JsonNode connect = connect(connection, 0L);
        JsonNode message = message(connection);
        JsonNode next = message(connection);
        JsonNode disconnect = disconnect(connection);

        assertFalse(connect.has("messageId"));
        assertFalse(disconnect.has("messageId"));
        assertFalse(message.path("messageId").asString().isEmpty());
        assertNotEquals(message.path("messageId").asString(), next.path("messageId").asString());
        for (JsonNode requestContext : new JsonNode[] {connect, message, disconnect}) {
            assertEquals(requestContext.path("requestId").asString(),
                    requestContext.path("extendedRequestId").asString());
        }
    }

    @Test
    void aConnectionThroughACustomDomainGivesItsNameAsEachEventsDomainName() {
        ConnectionInfo connection = connection(null);
        connection.setDomainName("ws.example.test");
        JsonNode authorizerEvent = requestContext(builder.buildAuthorizerEvent(connection, Map.of(), Map.of(),
                Map.of()));

        for (JsonNode requestContext : new JsonNode[] {authorizerEvent, connect(connection, 0L), message(connection),
                disconnect(connection)}) {
            assertEquals("ws.example.test", requestContext.path("domainName").asString());
        }
        assertEquals("api.execute-api.us-east-1.amazonaws.com",
                message(connection(null)).path("domainName").asString());
    }

    /** A connection to API {@code api}'s {@code prod} stage, with what its authorizer returned. */
    private static ConnectionInfo connection(Map<String, String> authorizer) {
        ConnectionInfo connection = new ConnectionInfo("conn", "api", "prod", "us-east-1", 1L, 1L, "10.0.0.1", "agent");
        connection.setAuthorizer(authorizer);
        return connection;
    }

    private JsonNode connect(ConnectionInfo connection, long integrationLatency) {
        return requestContext(builder.buildConnectEvent(connection, Map.of(), Map.of(), Map.of(), integrationLatency));
    }

    private JsonNode message(ConnectionInfo connection) {
        return requestContext(builder.buildMessageEvent(connection, "echo", "{}", false, Map.of()));
    }

    private JsonNode disconnect(ConnectionInfo connection) {
        return requestContext(builder.buildDisconnectEvent(connection, Map.of()));
    }

    private JsonNode requestContext(String eventJson) {
        return mapper.readTree(eventJson).path("requestContext");
    }
}
