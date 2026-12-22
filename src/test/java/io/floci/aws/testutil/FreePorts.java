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
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Helpers for choosing ports and checking listener addresses in tests that bind their own servers. */
public final class FreePorts {

    private FreePorts() {
    }

    /** Returns a port selected by an exclusive wildcard bind on the local interfaces. */
    public static int anyInterfacePort() throws IOException {
        try (ServerSocket socket = reservePort(new InetSocketAddress(0))) {
            return socket.getLocalPort();
        }
    }

    /**
     * Chooses a port below the default Linux and macOS ephemeral ranges, so automatic allocations
     * do not take it while a test application starts. Every candidate is probed exclusively.
     * Closing the probe does not reserve against another process explicitly binding this port.
     */
    public static int applicationPort() throws IOException {
        return applicationPort(() -> ThreadLocalRandom.current().nextInt(20000, 30000));
    }

    static int applicationPort(IntSupplier candidates) throws IOException {
        for (int attempt = 0; attempt < 100; attempt++) {
            try (ServerSocket socket = reservePort(new InetSocketAddress(candidates.getAsInt()))) {
                return socket.getLocalPort();
            } catch (BindException expected) {
                // Another listener owns this candidate; try a different one, within a fixed bound.
            }
        }
        throw new BindException("No free test application port after 100 candidates");
    }

    /**
     * Returns {@code count} distinct ports selected by binding on any local interface.
     * Every exclusive socket stays open until all ports are chosen, so no port is returned twice. Calling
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
                ServerSocket socket = reservePort(new InetSocketAddress(0));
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
        try (ServerSocket socket = reservePort(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
            return socket.getLocalPort();
        }
    }

    /** Holds a selected address until its caller has finished choosing ports. */
    static ServerSocket reservePort(InetSocketAddress address) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            // A reusable wildcard may coexist with an occupied concrete address on BSD hosts.
            socket.setReuseAddress(false);
            socket.bind(address);
            return socket;
        } catch (IOException failure) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Waits up to ten seconds for a wildcard listener port to become available. */
    public static void assertPortAvailable(int port) {
        assertAddressAvailable(new InetSocketAddress(port));
    }

    /** Retries bind conflicts for up to ten seconds while the listener releases this address. */
    public static void assertAddressAvailable(SocketAddress address) {
        await("release of listener " + address)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(10))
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
