package io.floci.aws.services.eventbridgev2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.EventBridgeInvoker.ConnectionHttpParameters;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.testing.LocalHttpsServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ConfluentSchemaRegistryTest {

    @TempDir
    Path dir;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<Map<String, List<String>>> headers = new CopyOnWriteArrayList<>();
    private volatile int status;
    private volatile String body;
    private volatile boolean stall;
    private final CountDownLatch released = new CountDownLatch(1);
    private HttpClient client;
    private HttpsServer server;
    private EventBridgeInvoker invoker;
    private ConfluentSchemaRegistry registry;
    private Connection connection;
    private String uri;

    @BeforeEach
    void setUp() throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(dir.resolve("ca"));
        server = LocalHttpsServer.issuedBy(ca);
        server.createContext("/", exchange -> answer(exchange));
        server.start();
        uri = "https://localhost:" + server.getAddress().getPort();
        client = ContainerCaBundle.httpClientBuilder(ContainerCaBundle.sslContext(ca.certificatePath())).build();
        invoker = mock(EventBridgeInvoker.class);
        connection = new Connection();
        when(invoker.connectionHttpParameters(connection)).thenReturn(new ConnectionHttpParameters(
                Map.of("x-api-key", "secret", "X-Extra", "extra"), Map.of("q", "query"), Map.of("b", "body")));
        registry = new ConfluentSchemaRegistry(invoker, client);
    }

    @AfterEach
    void tearDown() {
        released.countDown();
        server.stop(0);
    }

    private void answer(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        headers.add(Map.copyOf(exchange.getRequestHeaders()));
        if (stall) {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                released.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private void reply(int code, String text) {
        status = code;
        body = text;
    }

    @Test
    void getsTheSchemaByIdWithTheConnectionsHeadersOnly() {
        reply(200, "{\"schema\":\"\\\"string\\\"\",\"schemaType\":\"PROTOBUF\",\"references\":[]}");

        ConfluentSchemaRegistry.Result result = registry.fetch(uri, connection, 7);

        assertEquals(ConfluentSchemaRegistry.Status.FOUND, result.status());
        assertEquals("PROTOBUF", result.format());
        assertEquals("\"string\"", result.schema());
        assertEquals(List.of("GET /schemas/ids/7"), requests);
        Map<String, List<String>> sent = headers.get(0);
        assertEquals(List.of("secret"), sent.get("X-api-key"));
        assertEquals(List.of("extra"), sent.get("X-extra"));
        assertTrue(requests.stream().noneMatch(request -> request.contains("?")));
    }

    @Test
    void aSchemaWithoutATypeIsAvro() {
        reply(200, "{\"schema\":\"\\\"string\\\"\"}");

        ConfluentSchemaRegistry.Result result = registry.fetch(uri, connection, -1);

        assertEquals("AVRO", result.format());
        assertEquals(List.of("GET /schemas/ids/-1"), requests);
    }

    @Test
    void aJsonSchemaTypeIsReported() {
        reply(200, "{\"schema\":\"{}\",\"schemaType\":\"JSON\"}");

        assertEquals("JSON", registry.fetch(uri, connection, 1).format());
    }

    @Test
    void unauthorizedAndForbiddenAreAccessDenied() {
        reply(401, "no");
        assertEquals(ConfluentSchemaRegistry.Result.ACCESS_DENIED, registry.fetch(uri, connection, 1));
        reply(403, "");
        assertEquals(ConfluentSchemaRegistry.Result.ACCESS_DENIED, registry.fetch(uri, connection, 1));
    }

    @Test
    void notFoundIsNotFoundWhateverTheBody() {
        reply(404, "{\"error_code\":40403}");
        assertEquals(ConfluentSchemaRegistry.Result.NOT_FOUND, registry.fetch(uri, connection, 1));
        reply(404, "plain text");
        assertEquals(ConfluentSchemaRegistry.Result.NOT_FOUND, registry.fetch(uri, connection, 1));
        reply(404, "");
        assertEquals(ConfluentSchemaRegistry.Result.NOT_FOUND, registry.fetch(uri, connection, 1));
    }

    private static Stream<Arguments> failures() {
        return Stream.of(
                Arguments.of(500, "{\"schema\":\"x\"}"),
                Arguments.of(429, ""),
                Arguments.of(204, ""),
                Arguments.of(200, "not json"),
                Arguments.of(200, "[]"),
                Arguments.of(200, "{\"other\":\"x\"}"),
                Arguments.of(200, "{\"schema\":1}"),
                Arguments.of(200, "{\"schema\":\"x\",\"schemaType\":\"XML\"}"),
                Arguments.of(200, "{\"schema\":\"x\",\"schemaType\":null}"),
                Arguments.of(200, "{\"schema\":\"x\",\"schemaType\":1}"),
                Arguments.of(200, "{\"schema\":\"x\"} garbage"),
                Arguments.of(200, "{\"schema\":\"x\"} {}"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void anyOtherAnswerFailsTheWholeRequest(int code, String text) {
        reply(code, text);

        AwsException thrown = assertThrows(AwsException.class, () -> registry.fetch(uri, connection, 1));

        assertEquals("InternalException", thrown.getErrorCode());
        assertEquals("Internal error", thrown.getMessage());
        assertEquals(500, thrown.getHttpStatus());
    }

    @Test
    void anAnswerMayReachTheLimitAndOneByteMoreFailsTheWholeRequest() {
        String wrapper = "{\"schema\":\"\"}";
        int fill = ConfluentSchemaRegistry.MAX_ANSWER_BYTES - wrapper.length();
        reply(200, "{\"schema\":\"" + "x".repeat(fill) + "\"}");

        assertEquals(fill, registry.fetch(uri, connection, 1).schema().length());

        reply(200, "{\"schema\":\"" + "x".repeat(fill + 1) + "\"}");
        AwsException thrown = assertThrows(AwsException.class, () -> registry.fetch(uri, connection, 1));
        assertEquals("InternalException", thrown.getErrorCode());
    }

    @Test
    void anAnswerThatStopsAfterItsHeadersFailsTheWholeRequestAtTheDeadline() {
        stall = true;
        ConfluentSchemaRegistry impatient = new ConfluentSchemaRegistry(invoker, client, Duration.ofMillis(500));
        long started = System.nanoTime();

        AwsException thrown = assertThrows(AwsException.class, () -> impatient.fetch(uri, connection, 1));

        assertEquals("InternalException", thrown.getErrorCode());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0);
    }

    @Test
    @ResourceLock(ParallelLocks.PORTS)
    void aClosedPortFailsTheWholeRequest() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }

        AwsException thrown = assertThrows(AwsException.class,
                () -> registry.fetch("https://localhost:" + port, connection, 1));

        assertEquals("InternalException", thrown.getErrorCode());
        assertEquals(500, thrown.getHttpStatus());
    }

    @Test
    void aMetadataAddressFailsTheWholeRequest() {
        AwsException thrown = assertThrows(AwsException.class,
                () -> registry.fetch("https://169.254.169.254", connection, 1));

        assertEquals("InternalException", thrown.getErrorCode());
        assertTrue(requests.isEmpty());
    }

    @Test
    void aConnectionThatCannotAuthorizeMakesTheRegistryUnavailable() {
        Connection oauth = new Connection();
        when(invoker.connectionHttpParameters(oauth))
                .thenThrow(new AwsException("InvalidParameterException", "token request failed", 400));

        AwsException thrown = assertThrows(AwsException.class, () -> registry.fetch(uri, oauth, 12));

        assertEquals("SchemaRegistryUnavailableException", thrown.getErrorCode());
        assertEquals("Schema registry temporarily unavailable, retry schema: 12", thrown.getMessage());
        assertEquals(400, thrown.getHttpStatus());
        assertTrue(requests.isEmpty());
    }

    @Test
    void aSchemaWithoutAnAuthorizationHeaderIsAskedWithoutOne() {
        Connection plain = new Connection();
        when(invoker.connectionHttpParameters(plain))
                .thenReturn(new ConnectionHttpParameters(Map.of(), Map.of(), Map.of()));
        reply(200, "{\"schema\":\"x\"}");

        registry.fetch(uri, plain, 3);

        assertNull(headers.get(0).get("Authorization"));
        assertNull(headers.get(0).get("X-api-key"));
    }
}
