package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.net.SelfSignedCertificate;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.core.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Floci sends an HTTP Task's request itself, so the address it connects to is checked: link-local and
 * instance-metadata addresses are refused, a redirect is answered as the task's result rather than followed, and
 * the connection goes to the address that was checked. Loopback and private addresses stay reachable.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AslExecutorHttpTargetAddressTest {

    private static final String CONNECTION_ARN =
            "arn:aws:events:us-east-1:000000000000:connection/http/11111111-1111-1111-1111-111111111111";
    private static final String METADATA_REFUSAL = "The ApiEndpoint host resolves to a link-local or metadata address: ";
    // Port 1 serves nothing, so a regressed guard fails these tests without reaching the runner's metadata service.
    private static final String METADATA_PORT_ONE = "http://169.254.169.254:1";

    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicReference<String> hostHeader = new AtomicReference<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private Vertx vertx;
    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        server = vertx.createHttpServer().requestHandler(request -> {
            hits.incrementAndGet();
            hostHeader.set(request.getHeader("Host"));
            switch (request.path()) {
                case "/redirect" -> request.response().setStatusCode(302)
                        .putHeader("Location", "http://127.0.0.1:" + port + "/target").endAndForget();
                case "/redirect-metadata" -> request.response().setStatusCode(302)
                        .putHeader("Location", METADATA_PORT_ONE + "/latest/meta-data/").endAndForget();
                case "/target" -> {
                    redirectTargetHits.incrementAndGet();
                    request.response().putHeader("Content-Type", "application/json").endAndForget("{\"from\":\"target\"}");
                }
                default -> request.response().putHeader("Content-Type", "application/json").endAndForget("{\"ok\":true}");
            }
        }).listenAndAwait(0, "127.0.0.1");
        port = server.actualPort();
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        try {
            server.closeAndAwait();
        } finally {
            vertx.closeAndAwait();
        }
    }

    @Test
    void anEndpointResolvingToMetadataFailsTheTask() {
        Execution execution = run(executor(host -> new InetAddress[] {InetAddress.getByName("169.254.169.254")}),
                "http://idp.test:" + port + "/json");

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        assertEquals(METADATA_REFUSAL + "idp.test", execution.getCause());
        assertEquals(0, hits.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            METADATA_PORT_ONE + "/latest/meta-data/",
            "http://169.254.170.2:1/v2/credentials",
            "http://[fd00:ec2::254]:1/",
            "http://[::ffff:169.254.169.254]:1/",
            "http://[fe80::1]:1/"})
    void aLiteralMetadataEndpointFailsTheTask(String endpoint) {
        Execution execution = run(executor(null), endpoint);

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        assertTrue(execution.getCause().startsWith(METADATA_REFUSAL), execution.getCause());
    }

    @Test
    void anAnswerMixingLoopbackAndMetadataFailsTheTask() {
        Execution execution = run(executor(host -> new InetAddress[] {
                InetAddress.getLoopbackAddress(), InetAddress.getByName("169.254.169.254")}),
                "http://idp.test:" + port + "/json");

        assertEquals("States.TaskFailed", execution.getError());
        assertEquals(0, hits.get());
    }

    @Test
    void aLocalServiceOnLoopbackStillAnswers() {
        Execution execution = run(executor(null), "http://127.0.0.1:" + port + "/json");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals(1, hits.get());
    }

    @Test
    void theRequestLogCarriesNeitherTheQueryNorTheUserInfoOfTheEndpoint() {
        String secret = "APIKEYVALUE0123";
        List<String> logged = LogCapture.capture(AslExecutor.class, () -> {
            Execution execution = run(executor(null),
                    "http://user:" + secret + "@127.0.0.1:" + port + "/json?api_key=" + secret);
            assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        }).stream().map(LogCapture::formatted).toList();

        assertTrue(logged.stream().anyMatch(line -> line.contains("/json")), logged.toString());
        assertTrue(logged.stream().noneMatch(line -> line.contains(secret)), logged.toString());
    }

    @Test
    void aPrivateAddressIsNotRefused() {
        AtomicReference<String> resolved = new AtomicReference<>();
        Execution execution = run(executor(host -> {
            resolved.set(host);
            return new InetAddress[] {InetAddress.getLoopbackAddress(), InetAddress.getByName("10.0.0.5")};
        }), "http://service.internal:" + port + "/json");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals("service.internal", resolved.get());
    }

    // Catches: a redirect followed by the client, which lets an allowed host send the request anywhere.
    @ParameterizedTest
    @ValueSource(strings = {"/redirect", "/redirect-metadata"})
    void aRedirectIsTheTasksAnswerAndIsNotFollowed(String path) {
        Execution execution = run(executor(null), "http://127.0.0.1:" + port + path);

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.Http.StatusCode.302", execution.getError());
        assertEquals(0, redirectTargetHits.get());
    }

    // Catches: a client that resolves the name again when it connects, so a name answering with a loopback
    // address for the check and a metadata address afterwards reaches the metadata address.
    @Test
    void theConnectionGoesToTheAddressThatWasChecked() {
        AtomicInteger lookups = new AtomicInteger();
        Execution execution = run(executor(host -> lookups.getAndIncrement() == 0
                ? new InetAddress[] {InetAddress.getLoopbackAddress()}
                : new InetAddress[] {InetAddress.getByName("169.254.169.254")}),
                "http://rebind.test:" + port + "/json");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals("rebind.test:" + port, hostHeader.get());
        assertEquals(1, lookups.get());
    }

    // Catches: a lookup run on the task's own thread, where a system resolver that hangs outlasts TimeoutSeconds.
    @Test
    void aLookupThatDoesNotReturnFailsTheTaskAtItsTimeout() {
        AslExecutor executor = executor(this::stalledLookup);

        Execution execution = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> run(executor, "http://slow-dns.test/json", ", \"TimeoutSeconds\": 1"));

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.Http.Socket", execution.getError());
        assertEquals("The timeout period of 1000ms has been exceeded while resolving the ApiEndpoint host",
                execution.getCause());
    }

    // Catches: a request sent after a lookup that answered in time but left the task past its TimeoutSeconds.
    @Test
    void noRequestIsSentWhenTheLookupUsesUpTheTimeout() {
        AtomicLong clock = new AtomicLong();
        AslExecutor executor = executor(host -> {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
            return new InetAddress[] {InetAddress.getLoopbackAddress()};
        }, clock::get);

        Execution execution = run(executor, "http://idp.test:" + port + "/json", ", \"TimeoutSeconds\": 1");

        assertEquals("States.Http.Socket", execution.getError());
        assertEquals("The timeout period of 1000ms has been exceeded while resolving the ApiEndpoint host",
                execution.getCause());
        assertEquals(0, hits.get());
    }

    // Catches: a pinned connection that names the address instead of the endpoint in the TLS handshake. The JVM does
    // not trust the test certificate, so the task fails, but only after the handshake has named the endpoint.
    @Test
    void anHttpsEndpointHandshakesWithItsNameOnTheCheckedAddress() throws Exception {
        SelfSignedCertificate certificate = SelfSignedCertificate.create("idp.test");
        AtomicReference<String> serverName = new AtomicReference<>();
        try (SSLServerSocket tls = tlsServer(certificate, serverName)) {
            Thread.ofPlatform().daemon().start(() -> {
                try (SSLSocket socket = (SSLSocket) tls.accept()) {
                    socket.startHandshake();
                } catch (IOException expected) {
                    // The client refuses the untrusted certificate, and closing the server socket ends the accept.
                }
            });

            Execution execution = run(executor(host -> new InetAddress[] {InetAddress.getLoopbackAddress()}),
                    "https://idp.test:" + tls.getLocalPort() + "/json");

            assertEquals("FAILED", execution.getStatus());
            assertEquals("States.TaskFailed", execution.getError());
            assertEquals("idp.test", serverName.get());
        } finally {
            certificate.delete();
        }
    }

    @Test
    void anEndpointWithoutAHostFailsTheTask() {
        Execution execution = run(executor(null), "http:///json");

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        assertEquals("The ApiEndpoint must name a host", execution.getCause());
    }

    /** A TLS server on loopback that records the server name the client's handshake asks for. */
    private SSLServerSocket tlsServer(SelfSignedCertificate certificate, AtomicReference<String> serverName)
            throws Exception {
        KeyManagerFactory keys = certificate.keyCertOptions().getKeyManagerFactory(vertx.getDelegate());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        SSLServerSocket tls = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SSLParameters parameters = tls.getSSLParameters();
        parameters.setSNIMatchers(List.of(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
            @Override
            public boolean matches(SNIServerName name) {
                if (name instanceof SNIHostName host) {
                    serverName.set(host.getAsciiName());
                }
                return true;
            }
        }));
        tls.setSSLParameters(parameters);
        return tls;
    }

    /** A lookup that does not return until the test ends, as a system lookup can ignore interruption. */
    private InetAddress[] stalledLookup(String host) throws UnknownHostException {
        boolean interrupted = false;
        while (true) {
            try {
                release.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        throw new UnknownHostException(host);
    }

    private AslExecutor executor(AslExecutor.HostResolver hostResolver) {
        return executor(hostResolver, null);
    }

    private AslExecutor executor(AslExecutor.HostResolver hostResolver, LongSupplier nanoTime) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().stepfunctions().maxWaitSeconds()).thenReturn(30);
        when(config.services().stepfunctions().allowPlaintextHttp()).thenReturn(true);
        EventBridgeInvoker eventBridgeInvoker = mock(EventBridgeInvoker.class);
        when(eventBridgeInvoker.connectionHttpParameters(anyString(), anyString()))
                .thenReturn(new EventBridgeInvoker.ConnectionHttpParameters(Map.of(), Map.of(), Map.of()));
        return AslExecutorFixture.builder()
                .objectMapper(JacksonConfig.jsonMapper())
                .config(config)
                .vertx(vertx)
                .eventBridgeInvoker(eventBridgeInvoker)
                .hostResolver(hostResolver)
                .nanoTime(nanoTime)
                .build();
    }

    private static Execution run(AslExecutor executor, String endpoint) {
        return run(executor, endpoint, "");
    }

    private static Execution run(AslExecutor executor, String endpoint, String extraParameters) {
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("http-target");
        stateMachine.setStateMachineArn("arn:aws:states:us-east-1:000000000000:stateMachine:http-target");
        stateMachine.setRoleArn("arn:aws:iam::000000000000:role/test-role");
        stateMachine.setDefinition("""
                {"StartAt": "Call", "States": {"Call": {"Type": "Task",
                  "Resource": "arn:aws:states:::http:invoke",
                  "Parameters": {"ApiEndpoint": "%s", "Method": "GET",
                    "InvocationConfig": {"ConnectionArn": "%s"}%s},
                  "End": true}}}
                """.formatted(endpoint, CONNECTION_ARN, extraParameters));
        Execution execution = new Execution();
        execution.setName("http-target-execution");
        execution.setExecutionArn("arn:aws:states:us-east-1:000000000000:execution:http-target:http-target-execution");
        execution.setStateMachineArn(stateMachine.getStateMachineArn());
        execution.setInput("{}");
        executor.executeSync(stateMachine, execution, new ArrayList<>(), (updated, events) -> {
        });
        return execution;
    }
}
