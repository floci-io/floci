package io.floci.aws.services.apigateway;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerRegistrations;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiGatewayExecuteRouteContextTest {

    // The proxy dials Quarkus over loopback; the client it accepted has a documentation address (RFC 5737).
    private static final SocketAddress PROXY_END = SocketAddress.inetSocketAddress(50123, "127.0.0.1");
    private static final SocketAddress BACKEND = SocketAddress.inetSocketAddress(4566, "127.0.0.1");
    private static final SocketAddress CLIENT = SocketAddress.inetSocketAddress(40000, "198.51.100.7");

    /** With TLS on a request reaches Quarkus over loopback from Floci's proxy, which recorded whom it accepted. */
    @Test
    void aRequestThroughTheTlsProxyHasTheAddressOfTheClientTheProxyAccepted() {
        ProxyPeerAddresses peers = new ProxyPeerAddresses();
        ApiGatewayExecuteRouteContext context =
                new ApiGatewayExecuteRouteContext(requestOnConnection(PROXY_END, PROXY_END), peers);

        Runnable unregister = ProxyPeerRegistrations.register(peers, PROXY_END, BACKEND, CLIENT);
        try {
            assertEquals("198.51.100.7", context.sourceIp());
        } finally {
            unregister.run();
        }
        assertEquals("127.0.0.1", context.sourceIp());
    }

    /** Behind a proxy Quarkus trusts, Quarkus makes the forwarded address the request's remote address. */
    @Test
    void aRequestTheProxyDidNotCarryHasItsOwnRemoteAddress() {
        ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext(
                requestOnConnection(PROXY_END, SocketAddress.inetSocketAddress(443, "203.0.113.7")),
                new ProxyPeerAddresses());

        assertEquals("203.0.113.7", context.sourceIp());
    }

    @Test
    void aRequestWhoseConnectionNamesNoAddressHasNone() {
        ApiGatewayExecuteRouteContext context =
                new ApiGatewayExecuteRouteContext(requestOnConnection(null, null), new ProxyPeerAddresses());

        assertNull(context.sourceIp());
    }

    @Test
    void offARequestTheAddressIsLoopback() {
        assertEquals("127.0.0.1", new ApiGatewayExecuteRouteContext().sourceIp());
    }

    /** The current request, on a connection from {@code peer} to BACKEND, with {@code remote} its remote address. */
    private static CurrentVertxRequest requestOnConnection(SocketAddress peer, SocketAddress remote) {
        HttpConnection connection = mock(HttpConnection.class);
        when(connection.remoteAddress()).thenReturn(peer);
        when(connection.localAddress()).thenReturn(BACKEND);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.connection()).thenReturn(connection);
        when(request.remoteAddress()).thenReturn(remote);
        RoutingContext routingContext = mock(RoutingContext.class);
        when(routingContext.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(routingContext);
        return current;
    }

    @Test
    void requestIdOverrideDoesNotReplaceExtendedIdOrChangeMidRequest() {
        ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext();
        String requestId = UUID.randomUUID().toString();
        assertEquals(requestId, context.requestIdFromOverride(requestId));
        assertEquals(requestId, context.requestIdFromOverride(UUID.randomUUID().toString()));
        assertNotEquals(requestId, context.extendedRequestId());
    }

    @Test
    void malformedUuidIsReplacedAndMarked() {
        ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext();
        String requestId = context.requestIdFromOverride("1-1-1-1-1");
        String marker = "_REPLACED_INVALID_REQUEST_ID";
        assertTrue(requestId.endsWith(marker));
        assertDoesNotThrow(() -> UUID.fromString(requestId.substring(0, requestId.length() - marker.length())));
    }
}
