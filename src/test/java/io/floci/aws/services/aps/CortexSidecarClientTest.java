package io.floci.aws.services.aps;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class CortexSidecarClientTest {

    private static final String TENANT = "000000000000_ws-1";

    /** What the fake Cortex received. */
    private record Received(String method, String pathAndQuery, Map<String, List<String>> headers, byte[] body) {
    }

    /** The Cortex each request is sent to, as the data plane gives it. */
    private Supplier<String> cortex;
    private final AtomicReference<Received> received = new AtomicReference<>();
    private HttpServer fakeCortex;

    @BeforeEach
    void startFakeCortex() throws IOException {
        fakeCortex = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeCortex.createContext("/", this::answer);
        fakeCortex.start();
        String url = "http://127.0.0.1:" + fakeCortex.getAddress().getPort();
        cortex = () -> url;
    }

    @AfterEach
    void stopFakeCortex() {
        if (fakeCortex != null) {
            fakeCortex.stop(0);
        }
    }

    @Test
    void eachRouteReachesTheCortexEndpointOfTheSameApi() {
        assertEquals("/api/v1/push", CortexSidecarClient.cortexPath("api/v1/remote_write"));
        assertEquals("/prometheus/api/v1/query_range", CortexSidecarClient.cortexPath("api/v1/query_range"));
        assertEquals("/prometheus/api/v1/label/job/values", CortexSidecarClient.cortexPath("api/v1/label/job/values"));
        assertEquals("/alertmanager/api/v2/silence/abc", CortexSidecarClient.cortexPath("alertmanager/api/v2/silence/abc"));
        assertThrows(IllegalArgumentException.class, () -> CortexSidecarClient.cortexPath("rulegroupsnamespaces"));
    }

    @Test
    void aRemoteWriteIsSentAsTheWorkspacesTenantWithItsBodyAndProtocolHeaders() throws IOException {
        byte[] payload = {0x0a, 0x01, (byte) 0xff, 0x00, 0x7f};
        Map<String, List<String>> sent = Map.of(
                "Content-Type", List.of("application/x-protobuf"),
                "Content-Encoding", List.of("snappy"),
                "Content-Length", List.of(Integer.toString(payload.length)),
                "X-Prometheus-Remote-Write-Version", List.of("0.1.0"),
                "Authorization", List.of("AWS4-HMAC-SHA256 Credential=AKID/20261219/us-east-1/aps/aws4_request"),
                "X-Amz-Security-Token", List.of("token"),
                "X-Scope-OrgID", List.of("someone-elses-tenant"));

        CortexSidecarClient.Reply reply = client().forward(cortex, TENANT, "POST", "api/v1/remote_write", null,
                header(sent), new ByteArrayInputStream(payload));

        assertEquals(200, reply.status());
        Received request = received.get();
        assertEquals("POST", request.method());
        assertEquals("/api/v1/push", request.pathAndQuery());
        assertEquals(List.of(TENANT), request.headers().get("X-scope-orgid"));
        assertEquals(List.of("application/x-protobuf"), request.headers().get("Content-type"));
        assertEquals(List.of("snappy"), request.headers().get("Content-encoding"));
        assertEquals(List.of("0.1.0"), request.headers().get("X-prometheus-remote-write-version"));
        assertEquals(List.of(Integer.toString(payload.length)), request.headers().get("Content-length"));
        assertNull(request.headers().get("Authorization"));
        assertNull(request.headers().get("X-amz-security-token"));
        assertArrayEquals(payload, request.body());
        assertEquals("ok", new String(reply.body().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void aQueryKeepsItsRawQueryStringAndSendsNoBodyWithoutOne() {
        CortexSidecarClient.Reply reply = client().forward(cortex, TENANT, "GET", "api/v1/query",
                "query=sum%28up%7Bjob%3D%22a%20b%22%7D%29&time=1700000000",
                header(Map.of("Accept", List.of("application/json"))), null);

        Received request = received.get();
        assertEquals("GET", request.method());
        assertEquals("/prometheus/api/v1/query?query=sum%28up%7Bjob%3D%22a%20b%22%7D%29&time=1700000000",
                request.pathAndQuery());
        assertEquals(List.of("application/json"), request.headers().get("Accept"));
        assertNull(request.headers().get("Transfer-encoding"));
        assertEquals(0, request.body().length);
        assertEquals(Map.of("Content-Type", List.of("application/json")), reply.headers());
    }

    @Test
    void aFormEncodedQueryIsSentWithItsBody() {
        byte[] form = "query=up&time=1700000000".getBytes(StandardCharsets.UTF_8);

        client().forward(cortex, TENANT, "POST", "api/v1/query", null, header(Map.of(
                "Content-Type", List.of("application/x-www-form-urlencoded"),
                "Content-Length", List.of(Integer.toString(form.length)))), new ByteArrayInputStream(form));

        assertEquals("/prometheus/api/v1/query", received.get().pathAndQuery());
        assertArrayEquals(form, received.get().body());
    }

    @Test
    void aChunkedBodyIsStreamed() {
        byte[] silence = "{\"matchers\":[]}".getBytes(StandardCharsets.UTF_8);

        client().forward(cortex, TENANT, "POST", "alertmanager/api/v2/silences", null, header(Map.of(
                "Content-Type", List.of("application/json"),
                "Transfer-Encoding", List.of("chunked"))), new ByteArrayInputStream(silence));

        assertEquals("/alertmanager/api/v2/silences", received.get().pathAndQuery());
        assertArrayEquals(silence, received.get().body());
    }

    @Test
    void aPresignedRequestsSigningParametersStayWithFloci() {
        client().forward(cortex, TENANT, "GET", "api/v1/series", "match%5B%5D=up&X-Amz-Algorithm=AWS4-HMAC-SHA256"
                + "&X-Amz-Credential=test%2F20261219%2Fus-east-1%2Faps%2Faws4_request&X-Amz-Date=20261219T000000Z"
                + "&X-Amz-Expires=60&X-Amz-SignedHeaders=host&X-Amz-Signature=00&X-Amz-Security-Token=token"
                + "&X-Amz-Region-Set=%2A&start=1", header(Map.of()), null);

        assertEquals("/prometheus/api/v1/series?match%5B%5D=up&start=1", received.get().pathAndQuery());
    }

    @Test
    void aQueryOfSigningParametersAloneLeavesNone() {
        assertNull(CortexSidecarClient.withoutSigningParameters("X-Amz-Algorithm=AWS4-HMAC-SHA256&X%2DAmz%2DSignature=00"));
        assertEquals("query=a%26b&%zz=1", CortexSidecarClient.withoutSigningParameters("query=a%26b&%zz=1"));
    }

    @Test
    void aBodyThatNoHeaderSizesIsStillSent() {
        byte[] form = "query=up".getBytes(StandardCharsets.UTF_8);

        client().forward(cortex, TENANT, "POST", "api/v1/query", null, header(Map.of(
                "Content-Type", List.of("application/x-www-form-urlencoded"))), new ByteArrayInputStream(form));

        assertArrayEquals(form, received.get().body());
    }

    @Test
    void anEmptyStreamThatNoHeaderSizesSendsNoBody() {
        client().forward(cortex, TENANT, "GET", "api/v1/labels", null, header(Map.of()),
                new ByteArrayInputStream(new byte[0]));

        assertNull(received.get().headers().get("Transfer-encoding"));
        assertEquals(0, received.get().body().length);
    }

    @Test
    void aCortexThatAnswersNothingIsGivenUpOnOnceItsOwnServerWouldHaveTimedOut() throws Exception {
        HttpClient http = mock(HttpClient.class);
        when(http.send(any(), any())).thenThrow(new HttpTimeoutException("request timed out"));

        AwsException timedOut = assertThrows(AwsException.class, () -> new CortexSidecarClient(http)
                .forward(cortex, TENANT, "GET", "api/v1/query", null, header(Map.of()), null));

        assertEquals("InternalServerException", timedOut.getErrorCode());
        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(request.capture(), any());
        assertEquals(Duration.ofSeconds(60), request.getValue().timeout().orElseThrow());
    }

    @Test
    void cortexErrorsArePassedThroughAsTheyAre() throws IOException {
        CortexSidecarClient.Reply reply = client().forward(cortex, TENANT, "GET", "api/v1/label/fail/values", null,
                header(Map.of()), null);

        assertEquals(422, reply.status());
        assertEquals("{\"status\":\"error\"}", new String(reply.body().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void aCortexThatCannotBeStartedOrReachedIsAnInternalServerException() {
        cortex = () -> {
            throw new IllegalStateException("Docker is not available");
        };
        AwsException notStarted = assertThrows(AwsException.class, () -> client().forward(cortex, TENANT, "GET",
                "api/v1/query", null, header(Map.of()), null));
        assertEquals("InternalServerException", notStarted.getErrorCode());
        assertEquals(500, notStarted.getHttpStatus());

        int port = fakeCortex.getAddress().getPort();
        fakeCortex.stop(0);
        fakeCortex = null;
        cortex = () -> "http://127.0.0.1:" + port;
        AwsException unreachable = assertThrows(AwsException.class, () -> client().forward(cortex, TENANT, "GET",
                "api/v1/query", null, header(Map.of()), null));
        assertEquals("InternalServerException", unreachable.getErrorCode());
    }

    @Test
    void aCortexUrlThatIsNoUriIsAnInternalServerException() {
        cortex = () -> "http://cortex host:9009";

        AwsException notAUri = assertThrows(AwsException.class, () -> client().forward(cortex, TENANT, "GET",
                "api/v1/query", null, header(Map.of()), null));

        assertEquals("InternalServerException", notAUri.getErrorCode());
        assertEquals(500, notAUri.getHttpStatus());
    }

    @Test
    void anAwsErrorFromStartingCortexIsPassedOnAsItIs() {
        AwsException refusal = new AwsException("ThrottlingException", "No more containers for aps", 400);
        cortex = () -> {
            throw refusal;
        };

        assertSame(refusal, assertThrows(AwsException.class, () -> client().forward(cortex, TENANT, "GET",
                "api/v1/query", null, header(Map.of()), null)));
    }

    private CortexSidecarClient client() {
        return new CortexSidecarClient();
    }

    private static Function<String, List<String>> header(Map<String, List<String>> headers) {
        return name -> headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(List.of());
    }

    private void answer(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        String uri = exchange.getRequestURI().getRawPath()
                + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery());
        received.set(new Received(exchange.getRequestMethod(), uri, Map.copyOf(exchange.getRequestHeaders()), body));
        boolean failing = uri.contains("/fail/");
        byte[] answer = (failing ? "{\"status\":\"error\"}" : "ok").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("Server", "cortex");
        exchange.sendResponseHeaders(failing ? 422 : 200, answer.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(answer);
        }
    }
}
