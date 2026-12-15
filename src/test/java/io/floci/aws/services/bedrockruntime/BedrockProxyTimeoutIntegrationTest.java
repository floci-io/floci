package io.floci.aws.services.bedrockruntime;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Verifies that a slow backend response is surfaced as ModelTimeoutException (408),
 * not the generic ModelErrorException (424) - the AWS SDKs' default retry strategy
 * treats 408 as retryable and 424 as terminal.
 *
 * <p>Its profile leaves passthrough off and the default model unset, so this class also checks that
 * a model id with no mapping is refused before any backend call. It stays apart from
 * {@code SidecarContainersProfile}, which the other proxy classes share: that profile turns
 * passthrough on, and a one-second timeout there would also close the upstreams that
 * {@code BedrockProxyCancellationIntegrationTest} stalls before their headers, so those tests
 * would pass without a disconnect closing them.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class BedrockProxyTimeoutIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/bedrock/aws4_request";
    private static final int PORT = S3EnforceAuthProfile.BEDROCK_PROXY_PORT;
    private static final String MAPPED_MODEL_ID = S3EnforceAuthProfile.BEDROCK_PROXY_MAPPED_MODEL_ID;

    private final CountDownLatch releaseBackend = new CountDownLatch(1);
    private HttpServer backend;

    @BeforeEach
    void setUp() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        backend.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                if (releaseBackend.await(2, TimeUnit.SECONDS)) {
                    return;
                }
                // A missed proxy deadline still gets the successful backend response.
                byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        backend.start();
    }

    @AfterEach
    void tearDown() {
        releaseBackend.countDown();
        backend.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"converse", "converse-stream"})
    void backendTimesOut_returnsModelTimeoutException(String operation) {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/" + MAPPED_MODEL_ID + "/" + operation)
        .then()
            .statusCode(408)
            .body("__type", equalTo("ModelTimeoutException"));
    }

    @Test
    void converse_noMappingNoDefaultNoPassthrough_returns400() {
        given()
            .contentType("application/json")
            .header("Authorization", AUTH_HEADER)
            .body("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}]}
                """)
        .when()
            .post("/model/unmapped.model-v1:0/converse")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }
}
