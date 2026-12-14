package io.floci.aws.services.lambdaweb;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambdaweb.LambdaWebEnvironmentManager.Environment;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InlineMocks;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The client address a Web Function's app gets in {@code X-Forwarded-For}. With TLS on, Floci's TLS proxy relays
 * every connection to Quarkus from loopback and records the client it accepted; a test registers that record as the
 * proxy does, for the connection it opens, and a connection with no record is a direct one. The environment is
 * mocked to be a local server that records what it is sent, so no Docker.
 */
@QuarkusTest
class LambdaWebDataPlaneRequestSourceAddressIntegrationTest {

    private static final String BASE = "/2025-03-07";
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

    private final AtomicReference<List<String>> received = new AtomicReference<>();
    private HttpServer app;
    private String functionName;
    private String bucket;
    private String domain;

    @BeforeEach
    void startTheAppAndItsFunction() throws IOException {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders().get("X-Forwarded-For"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        app.start();
        Environment environment = InlineMocks.inlineMock(Environment.class);
        when(environment.host()).thenReturn("127.0.0.1");
        when(environment.port()).thenReturn(app.getAddress().getPort());
        when(environment.logStream()).thenReturn("stream");
        when(environments.acquire(anyString(), anyString(), any(), anyString(), any(), any()))
                .thenReturn(environment);

        functionName = "dp-source-" + Long.toString(System.nanoTime(), 36);
        bucket = "web-code-" + functionName;
        String role = "arn:aws:iam::000000000000:role/" + functionName;
        LambdaWebRoles.trustLambda(iamService, role);
        LambdaWebCodeBuckets.create(s3Service, bucket);
        s3Service.putObject(bucket, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        domain = given().header("Authorization", auth("test", "us-east-1", "lambda"))
                .contentType("application/json")
                .body("""
                        {"functionName": "%s",
                         "revisionConfig": {
                           "buildConfig": {"codeConfig": {"s3Object": {"bucket": "%s", "key": "app.zip"}},
                                           "runtimeConfig": {"runtime": "nodejs24.x"}},
                           "serviceConfig": {"executionRoleArn": "%s"}},
                         "endpointConfig": {"endpointName": "dev", "endpointType": "HomeRegion",
                                            "authType": "ApplicationManaged", "autoDeploymentMode": "LatestRevision"}}
                        """.formatted(functionName, bucket, role))
                .when().put(BASE + "/web-functions")
                .then().statusCode(202)
                .extract().path("endpoint.domainName");
    }

    @AfterEach
    void stopTheAppAndDeleteTheFunction() {
        try {
            given().when().delete(BASE + "/web-functions/" + functionName).then().statusCode(204);
        } finally {
            app.stop(0);
            s3Service.deleteObject(bucket, "app.zip", s3Service.headObject(bucket, "app.zip").getVersionId());
            s3Service.deleteBucket(bucket);
            iamService.deleteRole(functionName);
        }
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
