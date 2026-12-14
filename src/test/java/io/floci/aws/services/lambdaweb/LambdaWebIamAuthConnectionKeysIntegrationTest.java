package io.floci.aws.services.lambdaweb;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambdaweb.LambdaWebEnvironmentManager.Environment;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.InlineMocks;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement an {@code IamAuth} endpoint evaluates {@code lambda:InvokeWebFunctionEndpoint} with the keys
 * the connection gives the request: {@code aws:SourceIp}, the client Floci's TLS proxy accepted or the connection's
 * own address, and {@code aws:SecureTransport}. A test registers the proxy's record for the connection it opens, as
 * the proxy does; a connection with no record is a direct one. The environment is mocked to be a local server that
 * counts what it is sent, so no Docker.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaWebIamAuthConnectionKeysIntegrationTest {

    private static final String BASE = "/2025-03-07";
    private static final String ACCOUNT = "000000000000";
    private static final String ROOT = auth(ACCOUNT, "lambda");
    private static final String IAM_ROOT = auth(ACCOUNT, "iam");
    // A documentation address (RFC 5737): no real connection of the test has it.
    private static final String CLIENT = "198.51.100.7";
    private static final String REQUEST_ID_HEADER = "lambda-web-request-id:";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @Inject
    ProxyPeerAddresses peers;

    @InjectMock
    LambdaWebEnvironmentManager environments;

    private final AtomicInteger received = new AtomicInteger();
    private String functionArn;
    private String domain;
    private String userName;
    private UserCredentials user;

    @BeforeEach
    void startTheAppAndItsFunction() throws IOException {
        HttpServer app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            received.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        app.start();
        cleanup.register(() -> app.stop(0));
        Environment environment = InlineMocks.inlineMock(Environment.class);
        when(environment.host()).thenReturn("127.0.0.1");
        when(environment.port()).thenReturn(app.getAddress().getPort());
        when(environment.logStream()).thenReturn("stream");
        when(environments.acquire(anyString(), anyString(), any(), anyString(), any(), any()))
                .thenReturn(environment);

        String functionName = "iam-conn-" + Long.toString(System.nanoTime(), 36);
        String bucket = "web-code-" + functionName;
        String role = "arn:aws:iam::" + ACCOUNT + ":role/" + functionName;
        LambdaWebRoles.trustLambda(iamService, role);
        cleanup.register(() -> iamService.deleteRole(functionName));
        LambdaWebCodeBuckets.create(s3Service, bucket);
        cleanup.register(() -> s3Service.deleteBucket(bucket));
        s3Service.putObject(bucket, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        cleanup.register(() -> s3Service.deleteObject(bucket, "app.zip",
                s3Service.headObject(bucket, "app.zip").getVersionId()));
        int port = baseUri.getPort();
        cleanup.register(() -> given().port(port).header("Authorization", ROOT)
                .delete(BASE + "/web-functions/" + functionName).then().statusCode(204));
        ValidatableResponse created = given().header("Authorization", ROOT).contentType("application/json")
                .body("""
                        {"functionName": "%s",
                         "revisionConfig": {
                           "buildConfig": {"codeConfig": {"s3Object": {"bucket": "%s", "key": "app.zip"}},
                                           "runtimeConfig": {"runtime": "nodejs24.x"}},
                           "serviceConfig": {"executionRoleArn": "%s"}},
                         "endpointConfig": {"endpointName": "prod", "endpointType": "HomeRegion",
                                            "authType": "IamAuth", "autoDeploymentMode": "LatestRevision"}}
                        """.formatted(functionName, bucket, role))
                .when().put(BASE + "/web-functions")
                .then().statusCode(202);
        functionArn = created.extract().path("functionArn");
        domain = created.extract().path("endpoint.domainName");
        userName = functionName;
        user = EnforcementFixtures.createUser(cleanup, port, IAM_ROOT, userName);
    }

    /**
     * A function policy that allows the signer only from {@link #CLIENT} admits it through Floci's TLS proxy from
     * that address, and refuses it from a direct connection, whose address is loopback.
     */
    @Test
    void aFunctionPolicyLimitedBySourceIpAdmitsOnlyThatAddress() throws IOException {
        putFunctionPolicy("IpAddress", "aws:SourceIp", CLIENT + "/32");

        assertEquals("HTTP/1.1 200 OK", statusLine(invoke(CLIENT)));
        assertEquals(1, received.get());

        assertRefused(invoke(null));
        assertEquals(1, received.get());
    }

    /** The test's connections are plain HTTP, so {@code aws:SecureTransport} is false. */
    @Test
    void aFunctionPolicyLimitedBySecureTransportReadsTheConnection() throws IOException {
        putFunctionPolicy("Bool", "aws:SecureTransport", "false");
        assertEquals("HTTP/1.1 200 OK", statusLine(invoke(CLIENT)));
        assertEquals(1, received.get());

        putFunctionPolicy("Bool", "aws:SecureTransport", "true");
        assertRefused(invoke(CLIENT));
        assertEquals(1, received.get());
    }

    private void putFunctionPolicy(String operator, String conditionKey, String conditionValue) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::%s:user/%s"},
                 "Action":"lambda:InvokeWebFunctionEndpoint","Resource":"%s/endpoint/prod",
                 "Condition":{"%s":{"%s":"%s"}}}]}"""
                .formatted(ACCOUNT, userName, functionArn, operator, conditionKey, conditionValue);
        given().header("Authorization", ROOT).contentType("application/json").body(Map.of("Policy", policy))
                .when().put(BASE + "/resource-policy/" + functionArn)
                .then().statusCode(200);
    }

    /**
     * Sends a GET signed by the user to the endpoint as Floci's TLS proxy would carry it for {@code client}, or
     * directly when {@code client} is null, and returns the response.
     */
    private String invoke(String client) throws IOException {
        LambdaWebRequestSigner.Signed signed = new LambdaWebRequestSigner()
                .credentials(user.accessKeyId(), user.secretAccessKey(), null)
                .sign("GET", domain, "/");
        StringBuilder request = new StringBuilder("GET / HTTP/1.1\r\nHost: " + domain + "\r\n");
        signed.headers().forEach((name, value) -> request.append(name).append(": ").append(value).append("\r\n"));
        request.append("Connection: close\r\n\r\n");
        try (ProxyPeerConnections.Connection connection = ProxyPeerConnections.connect(peers, RestAssured.port,
                client); Socket socket = connection.socket()) {
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String statusLine(String response) {
        int end = response.indexOf("\r\n");
        return end < 0 ? response : response.substring(0, end);
    }

    /** The endpoint's 403 page, for the request id the response names. */
    private static void assertRefused(String response) {
        assertEquals("HTTP/1.1 403 Forbidden", statusLine(response), response);
        int bodyStart = response.indexOf("\r\n\r\n");
        assertTrue(bodyStart > 0, response);
        String requestId = null;
        for (String line : response.substring(0, bodyStart).split("\r\n")) {
            if (line.regionMatches(true, 0, REQUEST_ID_HEADER, 0, REQUEST_ID_HEADER.length())) {
                requestId = line.substring(REQUEST_ID_HEADER.length()).trim();
            }
        }
        assertEquals(LambdaWebErrorPages.html(LambdaWebErrorPages.FORBIDDEN, requestId),
                response.substring(bodyStart + 4));
    }
}
