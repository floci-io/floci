package io.floci.aws.config;

import io.floci.aws.core.common.RequestSourceAddress;
import io.quarkus.test.junit.QuarkusTest;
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

    @Inject
    ProxyPeerAddresses peers;

    @Test
    void aRequestOnAConnectionTheProxyMadeHasItsClientsAddress() {
        // Documentation addresses (RFC 5737): no real connection of the running application has this tuple.
        SocketAddress proxyEnd = SocketAddress.inetSocketAddress(50123, "192.0.2.10");
        SocketAddress backend = SocketAddress.inetSocketAddress(4566, "192.0.2.20");
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(proxyEnd);
        when(request.localAddress()).thenReturn(backend);

        Runnable unregister = peers.register(proxyEnd, backend, SocketAddress.inetSocketAddress(40000, "198.51.100.7"));
        try {
            assertEquals("198.51.100.7", RequestSourceAddress.of(request));
        } finally {
            unregister.run();
        }
        assertEquals("192.0.2.10", RequestSourceAddress.of(request));
    }
}
