package io.floci.aws.testing;

import com.sun.net.httpserver.HttpServer;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CfnStackDeletionWaitTest {

    private static final String NAME = "deletion-wait";
    private static final String MISSING = "Stack with id " + NAME + " does not exist";
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private HttpServer server;
    private int previousPort;
    private String previousBaseUri;
    private String previousBasePath;
    private int responseStatus = 400;
    private String responseBody = error("ValidationError", MISSING);
    private boolean firstInProgress;

    @BeforeEach
    void startServer() throws IOException {
        previousPort = RestAssured.port;
        previousBaseUri = RestAssured.baseURI;
        previousBasePath = RestAssured.basePath;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean pending = requests.incrementAndGet() == 1 && firstInProgress;
            byte[] body = (pending ? "<StackStatus>DELETE_IN_PROGRESS</StackStatus>" : responseBody)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/xml");
            exchange.sendResponseHeaders(pending ? 200 : responseStatus, body.length);
            try (exchange) {
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        RestAssured.port = server.getAddress().getPort();
        RestAssured.baseURI = "http://127.0.0.1";
        RestAssured.basePath = "";
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        RestAssured.port = previousPort;
        RestAssured.baseURI = previousBaseUri;
        RestAssured.basePath = previousBasePath;
    }

    @Test
    void missingStackCompletesWithoutAuthorization() {
        CfnStackWaits.awaitStackDeleted(NAME);

        assertEquals(1, requests.get());
        assertNull(authorization.get());
        assertTrue(requestBody.get().contains("Action=DescribeStacks"));
        assertTrue(requestBody.get().contains("StackName=" + NAME));
    }

    @Test
    void waitsThroughDeletionAndPreservesAuthorization() {
        firstInProgress = true;

        CfnStackWaits.awaitStackDeleted(NAME, "test-authorization");

        assertEquals(2, requests.get());
        assertEquals("test-authorization", authorization.get());
    }

    @ParameterizedTest
    @CsvSource({
        "ValidationError, Invalid StackName",
        "AccessDenied, Stack with id deletion-wait does not exist",
        "ValidationError, Stack with id another-stack does not exist",
        "ValidationError, Stack [deletion-wait] does not exist"
    })
    void otherBadRequestsAreNotDeletionProof(String code, String message) {
        responseBody = error(code, message);

        assertThrows(AssertionError.class, () -> CfnStackWaits.awaitStackDeleted(NAME));
        assertEquals(1, requests.get());
    }

    @Test
    void emptyBadRequestIsNotDeletionProof() {
        responseBody = "<ErrorResponse/>";

        assertThrows(AssertionError.class, () -> CfnStackWaits.awaitStackDeleted(NAME));
        assertEquals(1, requests.get());
    }

    @Test
    void nonBadRequestErrorFailsWithoutPollingAgain() {
        responseStatus = 500;

        assertThrows(AssertionError.class, () -> CfnStackWaits.awaitStackDeleted(NAME));
        assertEquals(1, requests.get());
    }

    @Test
    void deletionFailureFailsWithoutPollingAgain() {
        responseStatus = 200;
        responseBody = "<StackStatus>DELETE_FAILED</StackStatus>";

        assertThrows(AssertionError.class, () -> CfnStackWaits.awaitStackDeleted(NAME));
        assertEquals(1, requests.get());
    }

    private static String error(String code, String message) {
        return "<ErrorResponse><Error><Code>" + code + "</Code><Message>" + message
                + "</Message></Error></ErrorResponse>";
    }
}
