package io.floci.aws.config;

import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Original peers of active in-process TCP proxy connections. Only the proxy publishes entries;
 * request headers are never a source of network identity.
 */
@ApplicationScoped
public class ProxyPeerAddresses {
    private final ConcurrentMap<Connection, Peer> peers = new ConcurrentHashMap<>();

    /** Registers the proxy's outbound socket tuple and returns an idempotent, registration-specific cleanup. */
    Runnable register(SocketAddress client, SocketAddress server, SocketAddress original) {
        Connection connection = key(client, server);
        Peer peer = new Peer(original);
        peers.put(connection, peer);
        return () -> peers.remove(connection, peer);
    }

    /**
     * Resolves the backend's remote/local socket addresses to the accepted client's address.
     * Unregistered or incomplete tuples retain the observed remote address. Callers must supply
     * actual transport addresses, never values parsed from forwarding headers.
     */
    public SocketAddress resolve(SocketAddress remote, SocketAddress local) {
        SocketAddress peer = peerOf(remote, local);
        return peer == null ? remote : peer;
    }

    /**
     * The accepted client's address for the backend's remote/local socket addresses, or null when no proxy
     * connection has that tuple or either address is missing. As for {@link #resolve}, callers supply actual
     * transport addresses.
     */
    public SocketAddress peerOf(SocketAddress remote, SocketAddress local) {
        if (remote == null || local == null) {
            return null;
        }
        Peer peer = peers.get(key(remote, local));
        return peer == null ? null : peer.address;
    }

    private static Connection key(SocketAddress client, SocketAddress server) {
        return new Connection(client.host(), client.port(), server.host(), server.port());
    }

    private record Connection(String clientHost, int clientPort, String serverHost, int serverPort) {}

    // Identity equality protects a reused tuple even when the new connection has the same original peer.
    private static final class Peer {
        private final SocketAddress address;

        private Peer(SocketAddress address) {
            this.address = address;
        }
    }
}
