package io.floci.aws.services.codeartifact;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How {@code CodeArtifactMavenExternalConnectionDockerIntegrationTest} tells the repository's refusal of a request
 * from a fault of Floci's, against a local fake repository rather than Maven Central. Another class may log through
 * the same logger at the same time, so these tests keep the calling thread's warnings only, and name paths no other
 * class fetches.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MavenCentralRefusalsTest {

    private static final String JAR = "io/floci/refusals/gadget/2.0/gadget-2.0.jar";
    private static final String POM = "io/floci/refusals/gadget/2.0/gadget-2.0.pom";
    private static final Set<Integer> RETENTION_REFUSED = Set.of(404);

    private HttpServer server;
    private MavenExternalConnectionClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new MavenExternalConnectionClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                Map.of("fake", "http://127.0.0.1:" + server.getAddress().getPort()));
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void answer(String path, int... statuses) {
        AtomicInteger calls = new AtomicInteger();
        byte[] content = "content".getBytes(StandardCharsets.UTF_8);
        server.createContext("/" + path, exchange -> {
            int status = statuses[Math.min(calls.getAndIncrement(), statuses.length - 1)];
            exchange.sendResponseHeaders(status, status == 200 ? content.length : -1);
            if (status == 200) {
                exchange.getResponseBody().write(content);
            }
            exchange.close();
        });
    }

    private MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> fetch(String path) {
        return MavenCentralRefusals.captureFromThisThread(() -> client.fetchAsset("fake", path));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void aRefusedFetchIsTheRefusalOfThatPath(int status) {
        answer(JAR, status);

        MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> fetched = fetch(JAR);

        assertTrue(fetched.result().isEmpty());
        String refusal = fetched.refusalOf(JAR);
        assertNotNull(refusal);
        assertTrue(refusal.contains("answered " + status), refusal);
        assertEquals(refusal, MavenCentralRefusals.skipReason(404, RETENTION_REFUSED, refusal));
    }

    @Test
    void aRefusalThatClearsCountsOnlyForTheRequestItRefused() {
        answer(JAR, 429, 200);

        assertNotNull(fetch(JAR).refusalOf(JAR));
        MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> retried = fetch(JAR);

        assertTrue(retried.result().isPresent());
        assertNull(retried.refusalOf(JAR), "The retry was served, so a wrong answer to it is Floci's");
    }

    @Test
    void anAssetTheRepositoryDoesNotCarryIsNoRefusal() {
        answer(JAR, 404);

        MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> fetched = fetch(JAR);

        assertTrue(fetched.result().isEmpty());
        assertNull(MavenCentralRefusals.skipReason(404, RETENTION_REFUSED, fetched.refusalOf(JAR)));
    }

    @Test
    void aRefusalOfOnePathIsNotTheRefusalOfAnother() {
        answer(POM, 429);

        MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> fetched = fetch(POM);

        assertNotNull(fetched.refusalOf(POM));
        assertNull(fetched.refusalOf(JAR));
        assertNull(fetched.refusalOf("io/floci/refusals/gadget/2.0/gadget-2.0.po"));
        assertNull(new MavenCentralRefusals.Captured<>(null, List.of(
                "External connection fake answered 429 for io/floci/refusals/gadget/2.0/gadget-2.0-sources.jar, "
                        + "treating it as not found")).refusalOf(JAR));
    }

    @Test
    void theIntegrationTestsCaptureKeepsARefusalLoggedOnAnotherThread() {
        answer(JAR, 429);

        MavenCentralRefusals.Captured<Optional<MavenExternalConnectionClient.FetchedAsset>> fetched =
                MavenCentralRefusals.capture(() -> CompletableFuture.supplyAsync(
                        () -> client.fetchAsset("fake", JAR)).join());

        assertTrue(fetched.result().isEmpty());
        assertNotNull(fetched.refusalOf(JAR));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 500, 503})
    void flocisOwnErrorsAreNeverSkippedEvenWhenTheRepositoryRefused(int flociStatus) {
        String refusal = "External connection fake answered 429 for " + JAR + ", treating it as not found";

        assertNull(MavenCentralRefusals.skipReason(flociStatus, RETENTION_REFUSED, refusal));
        assertNull(MavenCentralRefusals.skipReason(flociStatus, Set.of(200, 201), refusal));
    }
}
