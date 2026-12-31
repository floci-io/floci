package io.floci.aws.config;

import io.vertx.core.net.SocketAddress;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Connections a test opens to Quarkus as Floci's TLS proxy opens them for a client, registered through
 * {@link ProxyPeerRegistrations}. Kept apart from it, so a test that only registers a client opens no socket.
 */
public final class ProxyPeerConnections {

    /** The port of the client {@link #connect} registers, as Floci's TLS proxy records the client's own port. */
    public static final int CLIENT_PORT = 40000;

    private ProxyPeerConnections() {
    }

    /**
     * Opens a loopback connection to {@code port} as Floci's TLS proxy opens one for {@code client} at
     * {@link #CLIENT_PORT}, registered in {@code peers} for that connection, or a direct one when {@code client} is
     * null. The socket reads with a
     * 60 second timeout.
     */
    public static Connection connect(ProxyPeerAddresses peers, int port, String client) throws IOException {
        Socket socket = new Socket();
        Runnable unregister = () -> { };
        try {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            if (client != null) {
                unregister = ProxyPeerRegistrations.register(peers,
                        SocketAddress.inetSocketAddress(socket.getLocalPort(), "127.0.0.1"),
                        SocketAddress.inetSocketAddress(port, "127.0.0.1"),
                        SocketAddress.inetSocketAddress(CLIENT_PORT, client));
            }
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(60000);
            return new Connection(socket, unregister);
        } catch (IOException | RuntimeException e) {
            unregister.run();
            socket.close();
            throw e;
        }
    }

    /**
     * A connection {@link #connect} opened. Closing it removes the client's registration and leaves the socket open,
     * for a test that keeps using it; the caller closes the socket.
     */
    public record Connection(Socket socket, Runnable unregister) implements AutoCloseable {

        @Override
        public void close() {
            unregister.run();
        }
    }
}
