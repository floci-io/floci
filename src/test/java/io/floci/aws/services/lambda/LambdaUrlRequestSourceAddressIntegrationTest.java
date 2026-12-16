package io.floci.aws.services.lambda;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The address a function URL invocation was made from, as its event's {@code requestContext.http.sourceIp} carries
 * it. With TLS on, Floci's TLS proxy relays every connection to Quarkus from loopback and records the client it
 * accepted; a test registers that record as the proxy does, for the connection it opens, and a connection with no
 * record is a direct one. The function is mocked to answer with the event it was given.
 */
@QuarkusTest
class LambdaUrlRequestSourceAddressIntegrationTest {

    private static final String URL_ID = "source-address-url";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:source-address";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    // Documentation addresses (RFC 5737): no real connection of the test has them.
    private static final String CLIENT = "198.51.100.7";
    // What every request claims to be forwarded for, which no address the tests expect matches.
    private static final String FORWARDED_FOR = "203.0.113.9";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    ProxyPeerAddresses peers;

    @InjectMock
    LambdaService lambdaService;

    @BeforeEach
    void echoInvocationEvent() {
        LambdaFunctionUrlFixtures.echoInvocationEvent(lambdaService, URL_ID, FUNCTION_ARN);
    }

    @Test
    void aClientThroughTheTlsProxyHasItsAddressInTheEvent() throws Exception {
        assertEquals(CLIENT, eventSourceIp(CLIENT, "/lambda-url/" + URL_ID + "/path", "127.0.0.1"));
    }

    @Test
    void aClientThroughTheTlsProxyHasItsAddressInTheEventOfAHostStyleUrl() throws Exception {
        assertEquals(CLIENT, eventSourceIp(CLIENT, "/path", URL_ID + ".lambda-url.us-east-1.localhost"));
    }

    @Test
    void aDirectConnectionHasItsOwnAddress() throws Exception {
        assertEquals("127.0.0.1", eventSourceIp(null, "/lambda-url/" + URL_ID + "/path", "127.0.0.1"));
    }

    /**
     * Sends a GET for {@code path} with {@code host} as its Host, as Floci's TLS proxy would carry it for
     * {@code client}, or directly when {@code client} is null, claiming in {@code X-Forwarded-For} to be
     * {@link #FORWARDED_FOR}, and returns the source IP of the event the function was invoked with.
     */
    private String eventSourceIp(String client, String path, String host) throws IOException {
        String response;
        try (ProxyPeerConnections.Connection connection = ProxyPeerConnections.connect(peers, baseUri.getPort(),
                client); Socket socket = connection.socket()) {
            String request = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n"
                    + "X-Forwarded-For: " + FORWARDED_FOR + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(response.startsWith("HTTP/1.1 200"), response);
        JsonNode event = MAPPER.readTree(response.substring(response.indexOf("\r\n\r\n") + 4));
        return event.path("requestContext").path("http").path("sourceIp").asString();
    }
}
