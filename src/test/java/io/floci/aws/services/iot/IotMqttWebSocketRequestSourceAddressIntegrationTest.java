package io.floci.aws.services.iot;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.IotMqttTlsProfile;
import io.floci.aws.testing.IotWebSocketSigV4;
import io.floci.aws.testing.MqttPackets;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The address an MQTT over WebSocket client connects from, as {@code GetConnection} and a custom authorizer's policy
 * see it. With TLS on, Floci's TLS proxy relays every connection to Quarkus from loopback and records the client it
 * accepted; a test registers that record as the proxy does, for the connection it opens, and a connection with no
 * record is a direct one. The authorizer's function is mocked.
 */
@QuarkusTest
@TestProfile(IotMqttTlsProfile.class)
class IotMqttWebSocketRequestSourceAddressIntegrationTest {

    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:it-source-address";
    // Documentation addresses (RFC 5737): no real connection of the test has them.
    private static final String CLIENT = "198.51.100.7";
    private static final String OTHER_CLIENT = "198.51.100.8";
    // What every upgrade claims to be forwarded for, which no address the tests expect matches.
    private static final String FORWARDED_FOR = "203.0.113.9";
    private static final int CLOSE_FRAME = 0x88;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int testHttpPort;

    @Inject
    ProxyPeerAddresses peers;

    @InjectMock
    LambdaService lambdaService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<Socket> sockets = new ArrayList<>();

    @AfterEach
    void closeSockets() throws IOException {
        for (Socket socket : sockets) {
            socket.close();
        }
    }

    @Test
    void aClientThroughTheTlsProxyIsTheConnectionsSourceAddressAndPort() throws Exception {
        String clientId = "ws-source-" + System.nanoTime();

        assertArrayEquals(MqttPackets.CONNACK_ACCEPTED,
                connectAs(CLIENT, IotWebSocketSigV4.QUERY, MqttPackets.connect(clientId)));

        given()
            .queryParam("includeSocketInformation", true)
        .when()
            .get("/connections/{clientId}", clientId)
        .then()
            .statusCode(200)
            .body("sourceIp", equalTo(CLIENT))
            .body("sourcePort", equalTo(ProxyPeerConnections.CLIENT_PORT));
    }

    /**
     * The authorizer allows only {@link #CLIENT}'s address: the client the proxy accepted connects, another client
     * through the proxy and a direct connection are closed without a CONNACK, as AWS IoT refuses MQTT 3.1.1.
     */
    @Test
    void theCustomAuthorizerPolicyDecidesOnTheAddressOfTheClientTheProxyAccepted() throws Exception {
        String authorizer = "it-source-" + System.nanoTime();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"iot:Connect\","
                + "\"Resource\":\"arn:aws:iot:us-east-1:000000000000:client/*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"" + CLIENT + "/32\"}}}]}";
        String answer = "{\"isAuthenticated\": true, \"principalId\": \"itprincipal\", \"policyDocuments\": ["
                + MAPPER.valueToTree(policy) + "]}";
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, answer.getBytes(StandardCharsets.UTF_8), null, "request-id"));
        given().contentType("application/json")
            .body("{\"authorizerFunctionArn\": \"" + FUNCTION_ARN + "\", \"signingDisabled\": true, \"status\": \"ACTIVE\"}")
        .when().post("/authorizer/" + authorizer)
        .then().statusCode(200);
        cleanup.register(() -> {
            given().contentType("application/json").body("{\"status\": \"INACTIVE\"}")
                .when().put("/authorizer/" + authorizer)
                .then().statusCode(200);
            given().when().delete("/authorizer/" + authorizer).then().statusCode(200);
        });

        assertArrayEquals(MqttPackets.CONNACK_ACCEPTED, connectAs(CLIENT, "", connectThrough(authorizer)));
        assertEquals(CLOSE_FRAME, connectAndReadFirstByte(OTHER_CLIENT, connectThrough(authorizer)));
        assertEquals(CLOSE_FRAME, connectAndReadFirstByte(null, connectThrough(authorizer)));
    }

    /** A CONNECT naming {@code authorizer} in its username, with a client id of its own. */
    private static byte[] connectThrough(String authorizer) {
        String clientId = "ws-source-auth-" + System.nanoTime();
        return MqttPackets.connect(clientId, clientId + "?x-amz-customauthorizer-name=" + authorizer, "secret");
    }

    /** The upgrade and {@code connect} as {@link #upgradeAs} sends them, and the payload of the binary frame back. */
    private byte[] connectAs(String client, String query, byte[] connect) throws IOException {
        return MqttPackets.readBinaryFramePayload(upgradeAs(client, query, connect));
    }

    /** As {@link #connectAs}, without a query, returning the first byte of the server's answer to the CONNECT. */
    private int connectAndReadFirstByte(String client, byte[] connect) throws IOException {
        return upgradeAs(client, "", connect).read();
    }

    /**
     * Opens a connection to {@code /mqtt} as Floci's TLS proxy would carry it for {@code client}, or directly when
     * {@code client} is null, sends the upgrade with {@code query}, claiming in {@code X-Forwarded-For} to be
     * {@link #FORWARDED_FOR}, then {@code connect} in one binary frame, and returns the stream the server answers
     * on. The client stays registered until the CONNECT is sent and the connection open until the test ends.
     */
    private InputStream upgradeAs(String client, String query, byte[] connect) throws IOException {
        try (ProxyPeerConnections.Connection connection = ProxyPeerConnections.connect(peers, testHttpPort, client)) {
            Socket socket = connection.socket();
            sockets.add(socket);
            String upgrade = "GET /mqtt" + query + " HTTP/1.1\r\nHost: 127.0.0.1:" + testHttpPort + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Protocol: mqtt\r\n"
                    + "X-Forwarded-For: " + FORWARDED_FOR + "\r\n\r\n";
            socket.getOutputStream().write(upgrade.getBytes(StandardCharsets.US_ASCII));
            InputStream in = socket.getInputStream();
            String head = responseHead(in);
            assertTrue(head.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), head);
            socket.getOutputStream().write(MqttPackets.maskedBinaryFrame(connect));
            return in;
        }
    }

    /** The response's status line and headers, read byte by byte so no frame after them is consumed. */
    private static String responseHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) {
                break;
            }
            head.write(next);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }
}
