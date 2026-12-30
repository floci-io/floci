package io.floci.aws.services.amplify;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.AmplifySite.ServerCall;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.amplify.SiteServers.Server;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AmplifySiteControllerTest {

    @ParameterizedTest
    @ValueSource(ints = {500, 503})
    void visitThatFailsIsRecordedAsItIsAnswered(int status) {
        RuntimeException failure = status == 500 ? new IllegalStateException("disk")
                : new AwsException("SlowDown", "Reduce your request rate.", status);
        App app = new App();
        app.setAppArn("arn:aws:amplify:us-east-1:000000000000:apps/d1");
        HostedBranch branch = new HostedBranch("000000000000", "us-east-1", app, new Branch(), Optional.empty());
        Visit visit = new Visit(new HostedApp("000000000000", "us-east-1", app, "main", null), Optional.of(branch),
                Instant.now(), "main.d1.amplifyapp.com", "/a", null);
        AmplifySite site = mock(AmplifySite.class);
        when(site.answer(any(), any(), any(), any(), any(), any())).thenThrow(failure);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(5000, "192.0.2.1"));
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.version()).thenReturn(HttpVersion.HTTP_1_0);
        HttpServerResponse response = mock(HttpServerResponse.class);
        when(response.getStatusCode()).thenReturn(status);
        when(response.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap().add("Content-Type", "text/plain"));
        when(response.bytesWritten()).thenReturn(12L);
        RoutingContext context = mock(RoutingContext.class);
        when(context.response()).thenReturn(response);
        when(context.get(AmplifySiteFilter.VISIT_KEY)).thenReturn(visit);
        when(context.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(context);
        AmplifyVisits visits = new AmplifyVisits();
        AmplifySiteController controller = new AmplifySiteController(site, mock(AmplifySiteFiles.class), visits,
                mock(AmplifyCompute.class), mock(SiteServerProxy.class), mock(AmplifyService.class), current);

        assertSame(failure, assertThrows(RuntimeException.class, () -> controller.get(mock(HttpHeaders.class),
                InputStream.nullInputStream())));
        assertEquals(List.of(), visits.between(app, Optional.empty(), Instant.EPOCH, Instant.now()));
        ArgumentCaptor<Handler<AsyncResult<Void>>> ended = ArgumentCaptor.captor();
        verify(context).addEndHandler(ended.capture());
        ended.getValue().handle(Future.succeededFuture());
        assertEquals(List.of("192.0.2.1:5000 HTTP/1.0 " + status + " 12 text/plain"), visits.between(app,
                Optional.empty(), Instant.EPOCH, Instant.now()).stream().map(visited -> visited.clientIp() + ":"
                        + visited.clientPort() + " " + visited.httpVersion() + " " + visited.status() + " "
                        + visited.bytes() + " " + visited.contentType()).toList());
    }

    @Test
    void serverIsAskedAsTheVisitorAskedAndItsAnswerIsPassedOn() throws Exception {
        AtomicReference<String> asked = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            Headers sent = exchange.getRequestHeaders();
            asked.set(String.join(" ", exchange.getRequestMethod(), exchange.getRequestURI().getRawPath() + "?"
                            + exchange.getRequestURI().getRawQuery(), sent.getFirst("Host"),
                    sent.getFirst("X-Forwarded-For"), sent.getFirst("X-Forwarded-Proto"), sent.get("Cookie").toString(),
                    String.valueOf(sent.getFirst("X-Hop")), String.valueOf(sent.getFirst("User-Agent")),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.getResponseHeaders().put("Set-Cookie", List.of("a=1", "b=2"));
            exchange.getResponseHeaders().set("X-Custom", "server");
            exchange.sendResponseHeaders(201, 0);
            exchange.getResponseBody().write("made".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        try {
            Visitor visitor = new Visitor(HttpMethod.POST, Optional.empty());
            visitor.request.headers().add("Cookie", "a=1").add("Connection", "X-Hop").add("X-Hop", "1")
                    .add("X-Forwarded-For", "203.0.113.9").add("Content-Length", "4").add("Expect", "100-continue");
            Server running = running(server);
            when(visitor.compute.serverOf(any(), any(), any(), any())).thenReturn(running);

            Response response = visitor.controller.post(visitor.headers(), new ByteArrayInputStream("body".getBytes()));

            assertEquals("POST /a%20b?x=1 main.d1.amplifyapp.com:4566 203.0.113.9, 192.0.2.1 http [a=1] null null "
                    + "body", asked.get());
            assertEquals(201, response.getStatus());
            assertEquals(List.of("a=1", "b=2"), response.getHeaders().get("Set-Cookie"));
            assertEquals("site 201", response.getHeaderString("X-Custom"));
            assertNull(response.getHeaderString("Transfer-Encoding"));
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            ((StreamingOutput) response.getEntity()).write(body);
            assertEquals("made", body.toString(StandardCharsets.UTF_8));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void notFoundOfTheServerFallsBackAndAFailureIsAnswered() throws Exception {
        HttpServer server = server(exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        Visitor visitor = new Visitor(HttpMethod.GET,
                Optional.of(new Answer(302, null, null, "/fallback", null, Map.of())));
        Server running = running(server);
        when(visitor.compute.serverOf(any(), any(), any(), any())).thenReturn(running);
        try {
            assertEquals("/fallback", visitor.controller.get(visitor.headers(),
                    InputStream.nullInputStream()).getHeaderString("Location"));
        } finally {
            server.stop(0);
        }

        assertEquals(500, visitor.controller.get(visitor.headers(), InputStream.nullInputStream()).getStatus());
        verify(visitor.compute, times(2)).serverOf(any(), any(), any(), any());
        when(visitor.compute.hasExited(any())).thenReturn(true);
        assertEquals(500, visitor.controller.get(visitor.headers(), InputStream.nullInputStream()).getStatus());
        verify(visitor.compute, times(4)).serverOf(any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false, HTTP_1_1, 4, body, 4 body", "true, HTTP_1_1, 4, body, null ",
        "false, HTTP_2, , body, null body",
        "false, HTTP_2, , '', null "})
    void bodyOfAGetReachesTheServerUnlessItStandsInForAFile(boolean fallback, HttpVersion version, String length,
                                                            String body, String expected) throws Exception {
        AtomicReference<String> asked = new AtomicReference<>();
        AtomicReference<String> encoding = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            encoding.set(exchange.getRequestHeaders().getFirst("Transfer-Encoding"));
            asked.set(exchange.getRequestHeaders().getFirst("Content-Length") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        try {
            Visitor visitor = new Visitor(HttpMethod.GET, Optional.empty(), fallback);
            when(visitor.request.version()).thenReturn(version);
            if (length != null) {
                visitor.request.headers().add("Content-Length", length);
            }
            Server running = running(server);
            when(visitor.compute.serverOf(any(), any(), any(), any())).thenReturn(running);

            visitor.controller.get(visitor.headers(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));

            assertEquals(expected.strip(), asked.get().strip());
            assertEquals(length == null && !body.isEmpty() ? "chunked" : null, encoding.get());
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer server(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static Server running(HttpServer server) {
        Server running = mock(Server.class);
        when(running.endpoint()).thenReturn(new EndpointInfo("127.0.0.1", server.getAddress().getPort()));
        return running;
    }

    /** A visitor of a site whose every path its server answers. */
    private static final class Visitor {
        private final AmplifyCompute compute = mock(AmplifyCompute.class);
        private final HttpServerRequest request = mock(HttpServerRequest.class);
        private final App app = new App();
        private final AmplifySiteController controller;

        private Visitor(HttpMethod method, Optional<Answer> notFound) {
            this(method, notFound, false);
        }

        private Visitor(HttpMethod method, Optional<Answer> notFound, boolean fallback) {
            app.setAppArn("arn:aws:amplify:us-east-1:000000000000:apps/d1");
            Job job = new Job("000000000000", "us-east-1", "d1", "main", 1, "arn", Job.SUCCEED, 0, true, 0.0, 0.0,
                    null, null, null, "files", List.of(), null);
            HostedBranch branch = new HostedBranch("000000000000", "us-east-1", app, new Branch(), Optional.of(job));
            AmplifySite site = mock(AmplifySite.class);
            when(site.answer(any(), any(), any(), any(), any(), any())).thenReturn(new Answer(0, null, null, null,
                    new ServerCall(job, new Compute("nodejs22.x", "server.js"), "/a%20b?x=1", fallback, notFound,
                            status -> Map.of("x-custom", "site " + status)), Map.of()));
            when(request.method()).thenReturn(method);
            when(request.scheme()).thenReturn("http");
            when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(5000, "192.0.2.1"));
            MultiMap headers = MultiMap.caseInsensitiveMultiMap().add("Host", "main.d1.amplifyapp.com:4566");
            when(request.headers()).thenReturn(headers);
            when(request.getHeader(anyString())).thenAnswer(call -> headers.get(call.<String>getArgument(0)));
            RoutingContext context = mock(RoutingContext.class);
            when(context.get(AmplifySiteFilter.VISIT_KEY)).thenReturn(new Visit(new HostedApp("000000000000",
                    "us-east-1", app, "main", null), Optional.of(branch), Instant.now(), "main.d1.amplifyapp.com",
                    "/", null));
            when(context.request()).thenReturn(request);
            CurrentVertxRequest current = mock(CurrentVertxRequest.class);
            when(current.getCurrent()).thenReturn(context);
            controller = new AmplifySiteController(site, mock(AmplifySiteFiles.class), new AmplifyVisits(),
                    compute, new SiteServerProxy(), mock(AmplifyService.class), current);
        }

        private HttpHeaders headers() {
            return mock(HttpHeaders.class);
        }
    }
}
