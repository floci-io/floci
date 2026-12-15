package io.floci.aws.testing;

import io.restassured.RestAssured;
import io.restassured.config.RestAssuredConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.PORTS)
class RestAssuredHttpServerTest {

    @Test
    void routesRequestsAndRestoresSettingsAfterAnAssertionFailure() throws IOException {
        String originalUri = RestAssured.baseURI;
        String originalPath = RestAssured.basePath;
        int originalPort = RestAssured.port;
        RestAssuredConfig originalConfig = RestAssured.config;
        AtomicReference<String> path = new AtomicReference<>();
        int stubPort;
        RestAssuredConfig savedConfig = RestAssuredConfig.config();
        try {
            RestAssured.baseURI = "http://saved.invalid";
            RestAssured.basePath = "/saved";
            RestAssured.port = 12345;
            RestAssured.config = savedConfig;
            RestAssuredHttpServer server = new RestAssuredHttpServer(exchange -> {
                path.set(exchange.getRequestURI().getPath());
                try (exchange) {
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            stubPort = RestAssured.port;
            AssertionError expected = new AssertionError("test failed");
            AssertionError actual = assertThrows(AssertionError.class, () -> {
                try (server) {
                    RestAssuredJsonUtils.configureAwsContentTypes();
                    RestAssured.get("/probe").then().statusCode(204);
                    throw expected;
                }
            });
            assertSame(expected, actual);
            assertEquals("/probe", path.get());
            assertEquals("http://saved.invalid", RestAssured.baseURI);
            assertEquals("/saved", RestAssured.basePath);
            assertEquals(12345, RestAssured.port);
            assertSame(savedConfig, RestAssured.config);
            assertThrows(IOException.class, () -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", stubPort), 1000);
                }
            });
        } finally {
            RestAssured.baseURI = originalUri;
            RestAssured.basePath = originalPath;
            RestAssured.port = originalPort;
            RestAssured.config = originalConfig;
        }
    }
}
