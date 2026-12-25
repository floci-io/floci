package io.floci.aws.services.stepfunctions;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.testing.ExtraCaConfigs;
import io.floci.aws.testing.LocalHttpsServer;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.mutiny.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.LocalHttpsServer.hookUrl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An HTTP Task reaches its https:// ApiEndpoint through Floci's outbound trust, so a certificate from a CA in
 * floci.tls.extra-ca-path is accepted, with TLS off.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AslExecutorHttpTaskTrustTest {

    @TempDir
    Path dir;

    private FlociCertificateAuthority privateCa;
    private HttpsServer endpoint;
    private Vertx vertx;
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void startEndpoint() throws Exception {
        vertx = Vertx.vertx();
        privateCa = FlociCertificateAuthority.loadOrCreate(dir.resolve("private-ca"));
        endpoint = LocalHttpsServer.hook(privateCa, exchange -> hits.incrementAndGet());
    }

    @AfterEach
    void stopEndpoint() {
        try {
            endpoint.stop(0);
        } finally {
            vertx.closeAndAwait();
        }
    }

    @Test
    void anHttpTaskReachesAnEndpointWhoseCertificateChainsToAnExtraCa() {
        assertRefused(run(Optional.empty(), hookUrl(endpoint)));

        Execution execution = run(privateCaPath(), hookUrl(endpoint));

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals(1, hits.get());
    }

    @Test
    void anHttpTaskRefusesAnEndpointWhoseCaIsNotInTheExtraCaFile() {
        String unrelatedCa = FlociCertificateAuthority.loadOrCreate(dir.resolve("unrelated-ca"))
                .certificatePath().toString();

        assertRefused(run(Optional.of(unrelatedCa), hookUrl(endpoint)));
    }

    // Catches: a trust setting that turns off the host name check, which would accept any certificate of a trusted CA.
    @Test
    void anHttpTaskRefusesATrustedCertificateIssuedForAnotherName() {
        Execution execution = run(privateCaPath(),
                "https://other.test:" + endpoint.getAddress().getPort() + "/hook");

        assertRefused(execution);
    }

    @Test
    void anHttpTaskStillReachesAPlainHttpEndpointWithAnExtraCa() throws Exception {
        HttpServer plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plain.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        plain.start();
        try {
            Execution execution = run(privateCaPath(), "http://localhost:" + plain.getAddress().getPort() + "/hook");

            assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
            assertEquals(1, hits.get());
        } finally {
            plain.stop(0);
        }
    }

    // Asserts that the TLS handshake with the endpoint fails, so the endpoint never sees a request.
    private void assertRefused(Execution execution) {
        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        assertEquals("Failed to create SSL connection", execution.getCause());
        assertEquals(0, hits.get());
    }

    // Runs one HTTP Task that calls apiEndpoint, whose host resolves to loopback.
    private Execution run(Optional<String> extraCaPath, String apiEndpoint) {
        EmulatorConfig config = ExtraCaConfigs.config(false, extraCaPath);
        when(config.services().stepfunctions().maxWaitSeconds()).thenReturn(30);
        when(config.services().stepfunctions().allowPlaintextHttp()).thenReturn(true);
        EventBridgeInvoker eventBridgeInvoker = mock(EventBridgeInvoker.class);
        when(eventBridgeInvoker.connectionHttpParameters(anyString(), anyString()))
                .thenReturn(new EventBridgeInvoker.ConnectionHttpParameters(Map.of(), Map.of(), Map.of()));
        AslExecutor executor = AslExecutorFixture.builder()
                .config(config)
                .vertx(vertx)
                .eventBridgeInvoker(eventBridgeInvoker)
                .hostResolver(host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")})
                .build();
        return AslExecutorFixture.runSync(executor, "us-east-1", "http-trust", """
                {"StartAt": "Call", "States": {"Call": {"Type": "Task",
                  "Resource": "arn:aws:states:::http:invoke",
                  "Parameters": {"ApiEndpoint": "%s", "Method": "GET", "InvocationConfig": {"ConnectionArn":
                    "arn:aws:events:us-east-1:000000000000:connection/http/11111111-1111-1111-1111-111111111111"}},
                  "End": true}}}
                """.formatted(apiEndpoint), "{}", new ArrayList<>());
    }

    private Optional<String> privateCaPath() {
        return Optional.of(privateCa.certificatePath().toString());
    }
}
