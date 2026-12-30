package io.floci.aws.services.neptune.proxy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ProxyListenerShutdown;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ResourceLock(ParallelLocks.PORTS)
class NeptuneGremlinProxyRelayTest {

    @Test
    void closingBackendReleasesClientConnection() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0);
             ServerSocket freePort = new ServerSocket(0)) {
            int proxyPort = freePort.getLocalPort();
            NeptuneGremlinProxy proxy = new NeptuneGremlinProxy(
                    "cluster", "127.0.0.1", backendServer.getLocalPort());
            freePort.close();
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                try (Socket backend = backendServer.accept()) {
                    backend.close();
                }

                client.setSoTimeout(2_000);
                assertEquals(-1, client.getInputStream().read());
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void clientHalfCloseStillAllowsBackendResponse() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0);
             ServerSocket freePort = new ServerSocket(0)) {
            int proxyPort = freePort.getLocalPort();
            NeptuneGremlinProxy proxy = new NeptuneGremlinProxy(
                    "cluster", "127.0.0.1", backendServer.getLocalPort());
            freePort.close();
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort);
                 Socket backend = backendServer.accept()) {
                client.setSoTimeout(2_000);
                backend.setSoTimeout(2_000);
                client.getOutputStream().write("request".getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                client.shutdownOutput();

                while (backend.getInputStream().read() != -1) {
                    // Drain the request before asserting that the half-close reached the backend.
                }
                backend.getOutputStream().write("response".getBytes(StandardCharsets.US_ASCII));
                backend.getOutputStream().flush();

                byte[] response = client.getInputStream().readNBytes(8);
                assertEquals("response", new String(response, StandardCharsets.US_ASCII));
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void clientHalfCloseClosesRelayWhenBackendStaysOpenAfterResponse() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0);
             ServerSocket freePort = new ServerSocket(0)) {
            int proxyPort = freePort.getLocalPort();
            NeptuneGremlinProxy proxy = new NeptuneGremlinProxy(
                    "cluster", "127.0.0.1", backendServer.getLocalPort());
            freePort.close();
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort);
                 Socket backend = backendServer.accept()) {
                client.setSoTimeout(3_000);
                client.shutdownOutput();
                while (backend.getInputStream().read() != -1) {
                    // Drain until the client half-close reaches the backend.
                }
                backend.getOutputStream().write("response".getBytes(StandardCharsets.US_ASCII));
                backend.getOutputStream().flush();

                assertEquals("response", new String(client.getInputStream().readNBytes(8),
                        StandardCharsets.US_ASCII));
                assertEquals(-1, client.getInputStream().read());
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void keepsHealthyIdleConnectionOpenBeyondRelayShutdownDeadline() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0);
             ServerSocket freePort = new ServerSocket(0)) {
            int proxyPort = freePort.getLocalPort();
            NeptuneGremlinProxy proxy = new NeptuneGremlinProxy(
                    "cluster", "127.0.0.1", backendServer.getLocalPort());
            freePort.close();
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                client.setSoTimeout(5_000);
                byte[] request = "PING".getBytes(StandardCharsets.US_ASCII);
                client.getOutputStream().write(request);
                client.getOutputStream().flush();

                try (Socket backend = backendServer.accept()) {
                    backend.setSoTimeout(5_000);
                    assertEquals("PING", new String(backend.getInputStream().readNBytes(request.length),
                            StandardCharsets.US_ASCII));
                    Thread.sleep(2_200);

                    backend.getOutputStream().write("PONG".getBytes(StandardCharsets.US_ASCII));
                    backend.getOutputStream().flush();
                    assertEquals("PONG", new String(client.getInputStream().readNBytes(4),
                            StandardCharsets.US_ASCII));
                }
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void stopWaitsForTheAcceptLoopToExitAfterClosingTheListener() throws Exception {
        ProxyListenerShutdown shutdown = new ProxyListenerShutdown();
        NeptuneGremlinProxy proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", 1) {
            @Override
            ServerSocket listenSocket(int port, int backlog) {
                return shutdown.listener();
            }
        };

        proxy.start(0);
        shutdown.assertStopWaitsForAcceptLoop(proxy::stop);
    }

    @Test
    void bindsWithABurstTolerantAcceptBacklog() throws Exception {
        AtomicInteger acceptBacklog = new AtomicInteger();
        NeptuneGremlinProxy proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", 1) {
            @Override
            ServerSocket listenSocket(int proxyPort, int backlog) throws IOException {
                acceptBacklog.set(backlog);
                return super.listenSocket(proxyPort, backlog);
            }
        };
        proxy.start(0);
        try {
            assertEquals(4096, acceptBacklog.get(),
                    "a connection burst must not overflow the proxy's accept queue");
        } finally {
            proxy.stop();
        }
    }
}
