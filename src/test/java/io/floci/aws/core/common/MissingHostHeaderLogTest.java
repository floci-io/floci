package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A request without a Host header is logged by the authority it is routed to, never its target: a path can carry a
 * callback token and a query a presigned request's signature and token.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MissingHostHeaderLogTest {

    private static final String SIGNATURE = "SIGNATUREVALUE4567";
    private static final String TOKEN = "SESSIONTOKENVALUE0123";

    @Test
    void theRebuiltRequestIsLoggedWithoutItsQuery() {
        String query = "X-Amz-Signature=" + SIGNATURE + "&X-Amz-Security-Token=" + TOKEN;
        HttpServerRequest request = request("/bucket/key?" + query);
        when(request.path()).thenReturn("/bucket/key");
        when(request.query()).thenReturn(query);
        when(request.scheme()).thenReturn("http");
        when(request.version()).thenReturn(HttpVersion.HTTP_1_0);
        MissingHostHeaderFilter filter = new MissingHostHeaderFilter(current(request));

        List<String> logged = logged(() -> filter.filter(mock(ContainerRequestContext.class)));

        assertTrue(logged.stream().anyMatch(line -> line.contains("127.0.0.1:4566")), logged.toString());
        assertTrue(logged.stream().noneMatch(line -> line.contains(SIGNATURE) || line.contains(TOKEN)),
                logged.toString());
    }

    @Test
    void aCallbackPathIsNotLogged() {
        for (String path : List.of("/cfn-response/" + TOKEN, "/_floci/cfn-waitcondition/" + TOKEN)) {
            HttpServerRequest request = request(path);
            when(request.path()).thenReturn(path);
            when(request.scheme()).thenReturn("http");
            when(request.version()).thenReturn(HttpVersion.HTTP_1_0);
            MissingHostHeaderFilter filter = new MissingHostHeaderFilter(current(request));

            List<String> logged = logged(() -> filter.filter(mock(ContainerRequestContext.class)));

            assertFalse(logged.isEmpty(), "the routing is logged");
            assertTrue(logged.stream().noneMatch(line -> line.contains(TOKEN)), logged.toString());
        }
    }

    @Test
    void aMalformedTargetIsLoggedWithoutItsQuery() {
        HttpServerRequest request = request("http://bucket.s3.localhost:45 66/key?X-Amz-Signature=" + SIGNATURE);

        List<String> logged = logged(() -> MissingHostHeaderFilter.requestAuthority(request));

        assertFalse(logged.isEmpty(), "the refusal is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(SIGNATURE)), logged.toString());
    }

    private static List<String> logged(Runnable action) {
        return LogCapture.captureFromThisThread(MissingHostHeaderFilter.class, action).stream()
                .map(LogCapture::formatted).toList();
    }

    private static HttpServerRequest request(String target) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.uri()).thenReturn(target);
        when(request.localAddress()).thenReturn(SocketAddress.inetSocketAddress(4566, "127.0.0.1"));
        return request;
    }

    private static CurrentVertxRequest current(HttpServerRequest request) {
        RoutingContext routing = mock(RoutingContext.class);
        when(routing.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(routing);
        return current;
    }
}
