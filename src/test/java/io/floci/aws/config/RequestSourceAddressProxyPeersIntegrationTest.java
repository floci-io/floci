package io.floci.aws.config;

import io.floci.aws.core.common.RequestSourceAddress;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link RequestSourceAddress#of(HttpServerRequest)} finds the application's registry on its own. */
@QuarkusTest
class RequestSourceAddressProxyPeersIntegrationTest {

    // Documentation addresses (RFC 5737): no real connection of the running application has this tuple.
    private static final SocketAddress PROXY_END = SocketAddress.inetSocketAddress(50123, "192.0.2.10");
    private static final SocketAddress BACKEND = SocketAddress.inetSocketAddress(4566, "192.0.2.20");
    private static final SocketAddress CLIENT = SocketAddress.inetSocketAddress(40000, "198.51.100.7");

    @Inject
    ProxyPeerAddresses peers;

    @Test
    void aRequestOnAConnectionTheProxyMadeHasItsClientsAddress() {
        HttpServerRequest request = requestOnProxyConnection(PROXY_END);

        Runnable unregister = peers.register(PROXY_END, BACKEND, CLIENT);
        try {
            assertEquals("198.51.100.7", RequestSourceAddress.of(request));
            // The registry outlives each lookup: a second request on the same connection still finds its client.
            assertEquals("198.51.100.7", RequestSourceAddress.of(request));
        } finally {
            unregister.run();
        }
        assertEquals("192.0.2.10", RequestSourceAddress.of(request));
    }

    /** Quarkus's proxy settings may give the request a forwarded address; the connection's own tuple still matches. */
    @Test
    void theProxysClientComesBeforeAnAddressQuarkusTookFromForwardingHeaders() {
        HttpServerRequest request = requestOnProxyConnection(SocketAddress.inetSocketAddress(443, "203.0.113.7"));

        Runnable unregister = peers.register(PROXY_END, BACKEND, CLIENT);
        try {
            assertEquals("198.51.100.7", RequestSourceAddress.of(request));
        } finally {
            unregister.run();
        }
        assertEquals("203.0.113.7", RequestSourceAddress.of(request));
    }

    /** A request on the proxy's connection from PROXY_END to BACKEND, with {@code remote} its remote address. */
    private static HttpServerRequest requestOnProxyConnection(SocketAddress remote) {
        HttpConnection connection = mock(HttpConnection.class);
        when(connection.remoteAddress()).thenReturn(PROXY_END);
        when(connection.localAddress()).thenReturn(BACKEND);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.connection()).thenReturn(connection);
        when(request.remoteAddress()).thenReturn(remote);
        when(request.localAddress()).thenReturn(BACKEND);
        return request;
    }
}
