package io.floci.aws.services.lambda;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerRegistrations;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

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
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("source-address");
        function.setFunctionArn(FUNCTION_ARN);
        function.setAccountId("000000000000");
        when(lambdaService.getTargetByUrlId(URL_ID)).thenReturn(function);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(call -> {
                    String event = new String(call.getArgument(1, byte[].class), StandardCharsets.UTF_8);
                    byte[] payload = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                            .put("statusCode", 200).put("body", event));
                    return new InvokeResult(200, null, payload, null, "source-address-request");
                });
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
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            SocketAddress proxyEnd = SocketAddress.inetSocketAddress(socket.getLocalPort(), "127.0.0.1");
            SocketAddress quarkus = SocketAddress.inetSocketAddress(baseUri.getPort(), "127.0.0.1");
            Runnable unregister = client == null ? () -> { }
                    : ProxyPeerRegistrations.register(peers, proxyEnd, quarkus,
                            SocketAddress.inetSocketAddress(40000, client));
            String response;
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", baseUri.getPort()), 5000);
                socket.setSoTimeout(60000);
                String request = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n"
                        + "X-Forwarded-For: " + FORWARDED_FOR + "\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } finally {
                unregister.run();
            }
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            JsonNode event = MAPPER.readTree(response.substring(response.indexOf("\r\n\r\n") + 4));
            return event.path("requestContext").path("http").path("sourceIp").asString();
        }
    }
}
