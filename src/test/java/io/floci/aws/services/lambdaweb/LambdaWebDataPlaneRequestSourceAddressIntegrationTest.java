package io.floci.aws.services.lambdaweb;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client address a Web Function's app gets in {@code X-Forwarded-For}. With TLS on, Floci's TLS proxy relays
 * every connection to Quarkus from loopback and records the client it accepted; a test registers that record as the
 * proxy does, for the connection it opens, and a connection with no record is a direct one. The environment is
 * mocked to be a local server that records what it is sent, so no Docker.
 */
@QuarkusTest
class LambdaWebDataPlaneRequestSourceAddressIntegrationTest {

    // Documentation addresses (RFC 5737): no real connection of the test has them.
    private static final String CLIENT = "198.51.100.7";
    // What every request claims to be forwarded for, which no address the tests expect matches.
    private static final String FORWARDED_FOR = "203.0.113.9";

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @Inject
    ProxyPeerAddresses peers;

    @InjectMock
    LambdaWebEnvironmentManager environments;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final AtomicReference<List<String>> received = new AtomicReference<>();
    private String domain;

    @BeforeEach
    void startTheAppAndItsFunction() throws IOException {
        domain = LambdaWebLocalApps.create(cleanup, environments, iamService, s3Service,
                auth("test", "us-east-1", "lambda"), "dp-source-", "ApplicationManaged", exchange -> {
                    received.set(exchange.getRequestHeaders().get("X-Forwarded-For"));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                }).domain();
    }

    /**
     * The address appended to {@code X-Forwarded-For} is the client Floci's TLS proxy accepted, and a direct
     * connection's own address otherwise; the client's own {@code X-Forwarded-For} line passes before it.
     */
    @Test
    void theAppGetsTheAddressOfAClientThroughTheTlsProxy() throws Exception {
        assertEquals(List.of(FORWARDED_FOR, CLIENT), forwardedFor(CLIENT));
        assertEquals(List.of(FORWARDED_FOR, "127.0.0.1"), forwardedFor(null));
    }

    /**
     * Sends a GET to the endpoint as Floci's TLS proxy would carry it for {@code client}, or directly when
     * {@code client} is null, claiming in {@code X-Forwarded-For} to be {@link #FORWARDED_FOR}, and returns the
     * {@code X-Forwarded-For} lines the app got.
     */
    private List<String> forwardedFor(String client) throws IOException {
        String response;
        try (ProxyPeerConnections.Connection connection = ProxyPeerConnections.connect(peers, RestAssured.port,
                client); Socket socket = connection.socket()) {
            String request = "GET / HTTP/1.1\r\nHost: " + domain + "\r\n"
                    + "X-Forwarded-For: " + FORWARDED_FOR + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(response.startsWith("HTTP/1.1 200"), response);
        return received.get();
    }
}
