package io.floci.aws.testutil;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Helpers for choosing ports and checking listener addresses in tests that bind their own servers. */
public final class FreePorts {

    private FreePorts() {
    }

    /** Returns a port selected by binding on any local interface. */
    public static int anyInterfacePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * Returns {@code count} distinct ports selected by binding on any local interface.
     * Every socket stays open until all ports are chosen, so no port is returned twice. Calling
     * {@link #anyInterfacePort()} several times in a row can return the same port twice, and a
     * Vert.x instance then silently shares that port between its servers instead of failing the
     * second bind.
     */
    public static int[] anyInterfacePorts(int count) throws IOException {
        if (count < 1) {
            throw new IllegalArgumentException("count must be at least 1, was " + count);
        }
        List<ServerSocket> sockets = new ArrayList<>();
        try {
            int[] ports = new int[count];
            for (int i = 0; i < count; i++) {
                ServerSocket socket = new ServerSocket(0);
                sockets.add(socket);
                ports[i] = socket.getLocalPort();
            }
            return ports;
        } finally {
            closeAll(sockets);
        }
    }

    /**
     * Returns a port selected by binding to IPv4 loopback, for host-side Docker bindings.
     * Docker Desktop needs this host port named explicitly: a daemon-picked host port is allocated
     * on the host side only, where the daemon that pushes and pulls cannot reach it.
     */
    public static int loopbackIpv4Port() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    /** Waits up to 500 ms for a wildcard listener port to become available. */
    public static void assertPortAvailable(int port) {
        assertAddressAvailable(new InetSocketAddress(port));
    }

    /** Retries bind conflicts while the listener releases this address. */
    public static void assertAddressAvailable(SocketAddress address) {
        await("release of listener " + address)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(Duration.ofMillis(500))
                .ignoreException(BindException.class)
                .untilAsserted(() -> probeAddress(address));
    }

    /** Requires a bind conflict when probing this port on the wildcard address. */
    public static void assertPortUnavailable(int port) {
        assertThrows(BindException.class, () -> probeAddress(new InetSocketAddress(port)));
    }

    private static void probeAddress(SocketAddress address) throws IOException {
        try (ServerSocket probe = new ServerSocket()) {
            bindReusable(probe, address);
        }
    }

    /** Binds a caller-owned socket with address reuse enabled. */
    public static void bindReusable(ServerSocket socket, SocketAddress address) throws IOException {
        socket.setReuseAddress(true);
        socket.bind(address);
    }

    private static void closeAll(List<ServerSocket> sockets) throws IOException {
        IOException failure = null;
        for (ServerSocket socket : sockets) {
            try {
                socket.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
