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
        SocketAddress proxyEnd = SocketAddress.inetSocketAddress(50123, "127.0.0.1");
        SocketAddress backend = SocketAddress.inetSocketAddress(4566, "127.0.0.1");
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(proxyEnd);
        when(request.localAddress()).thenReturn(backend);

        Runnable unregister = peers.register(proxyEnd, backend, SocketAddress.inetSocketAddress(40000, "198.51.100.7"));
        try {
            assertEquals("198.51.100.7", RequestSourceAddress.of(request));
        } finally {
            unregister.run();
        }
        assertEquals("127.0.0.1", RequestSourceAddress.of(request));
    }
}
