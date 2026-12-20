package io.floci.aws.config;

import io.vertx.core.net.SocketAddress;

/**
 * Records a client in a {@link ProxyPeerAddresses} as Floci's TLS proxy does on accepting one, for a test outside
 * this package: only the proxy registers, so the registry keeps that to its own package.
 */
public final class ProxyPeerRegistrations {

    private ProxyPeerRegistrations() {
    }

    /**
     * Registers {@code client} as the peer the proxy accepted for its connection from {@code proxyEnd} to
     * {@code backend}, and returns what removes the registration.
     */
    public static Runnable register(ProxyPeerAddresses peers, SocketAddress proxyEnd, SocketAddress backend,
                                    SocketAddress client) {
        return peers.register(proxyEnd, backend, client);
    }
}
