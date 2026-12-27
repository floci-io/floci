package io.floci.aws.services.aps;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.aps.RcfSidecarClient.Expected;
import io.floci.aws.services.aps.RcfSidecarClient.Point;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The wire contract Floci owns towards the Random Cut Forest sidecar: the shape of {@code POST /v1/detect} and how its
 * 200, 400 and other answers become what the detectors read. The forest itself lives in the sidecar's repository. The
 * lock is exclusive: a sidecar that cannot be reached is a port expected to refuse.
 */
@ResourceLock(ParallelLocks.PORTS)
class RcfSidecarClientTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AtomicReference<JsonNode> lastBody = new AtomicReference<>();
    private HttpServer server;
    private RcfSidecarClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        RcfSidecarManager manager = mock(RcfSidecarManager.class);
        when(manager.ensureReady()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        client = new RcfSidecarClient(manager, mapper);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void detectPostsEachSeriesPointsAndTheSettingsSetAndReadsEveryScoredPoint() {
        answer(200, "{\"series\":[{\"points\":[{\"timestamp\":3000,\"value\":9.5,\"anomalyGrade\":0.8,"
                + "\"rcfScore\":2.1,\"expected\":{\"value\":1.5,\"lower\":1.0,\"upper\":2.0}},"
                + "{\"timestamp\":4000,\"value\":1.0,\"anomalyGrade\":0.0,\"rcfScore\":0.4}]},{\"points\":[]}]}");

        List<List<ScoredPoint>> scored = client.detect(List.of(
                List.of(new Point(1000, 1.0), new Point(2000, 2.0)), List.of(new Point(1000, 7.0))),
                new RcfSidecarClient.Settings(4, 300, 5.0, null, null, 0.2));

        assertEquals(mapper.readTree("{\"series\":[{\"points\":[[1000,1.0],[2000,2.0]]},{\"points\":[[1000,7.0]]}],"
                + "\"shingleSize\":4,\"sampleSize\":300,\"ignoreNearExpectedFromAbove\":5.0,"
                + "\"ignoreNearExpectedFromBelowByRatio\":0.2}"), lastBody.get());
        assertEquals(List.of(List.of(new ScoredPoint(3000, 9.5, 0.8, new Expected(1.5, 1.0, 2.0)),
                new ScoredPoint(4000, 1.0, 0.0, null)), List.of()), scored);
    }

    @Test
    void aRequestTheSidecarRefusesIsAValidationErrorWithItsReason() {
        answer(400, "{\"error\":\"sampleSize must be at least 5.\"}");

        AwsException refused = assertThrows(AwsException.class, () -> client.detect(List.of(List.of()),
                new RcfSidecarClient.Settings(8, 1, null, null, null, null)));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("sampleSize must be at least 5.", refused.getMessage());
        assertEquals(Map.of("reason", "OTHER"), refused.getExtendedData());
    }

    @Test
    void anyOtherFailureIsAnInternalError() {
        answer(500, "");

        AwsException failed = assertThrows(AwsException.class, () -> client.detect(List.of(List.of()),
                new RcfSidecarClient.Settings(8, 256, null, null, null, null)));

        assertEquals("InternalServerException", failed.getErrorCode());
        assertEquals("Random Cut Forest sidecar detection failed with HTTP 500.", failed.getMessage());
    }

    @Test
    void anAnswerForAnotherNumberOfSeriesIsAnInternalError() {
        answer(200, "{\"series\":[]}");

        AwsException failed = assertThrows(AwsException.class, () -> client.detect(List.of(List.of()),
                new RcfSidecarClient.Settings(8, 256, null, null, null, null)));

        assertEquals("InternalServerException", failed.getErrorCode());
        assertFalse(failed.getMessage().isBlank());
    }

    @Test
    void aSidecarThatCannotBeReachedIsAnInternalError() {
        RcfSidecarManager closed = mock(RcfSidecarManager.class);
        when(closed.ensureReady()).thenReturn("http://127.0.0.1:1");
        RcfSidecarClient unreachable = new RcfSidecarClient(closed, mapper);

        AwsException failed = assertThrows(AwsException.class, () -> unreachable.detect(List.of(List.of()),
                new RcfSidecarClient.Settings(8, 256, null, null, null, null)));

        assertEquals("InternalServerException", failed.getErrorCode());
    }

    private void answer(int status, String body) {
        server.createContext("/v1/detect", exchange -> {
            lastBody.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }
}
