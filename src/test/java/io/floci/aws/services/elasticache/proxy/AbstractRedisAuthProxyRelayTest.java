package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ProxyListenerShutdown;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ResourceLock(ParallelLocks.PORTS)
class AbstractRedisAuthProxyRelayTest {

    @Test
    void closingBackendReleasesClientConnection() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0)) {
            int proxyPort = FreePorts.anyInterfacePort();
            TestProxy proxy = new TestProxy("127.0.0.1", backendServer.getLocalPort());
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                client.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();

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
        try (ServerSocket backendServer = new ServerSocket(0)) {
            int proxyPort = FreePorts.anyInterfacePort();
            TestProxy proxy = new TestProxy("127.0.0.1", backendServer.getLocalPort());
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                client.setSoTimeout(2_000);
                client.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                client.shutdownOutput();

                try (Socket backend = backendServer.accept()) {
                    backend.setSoTimeout(2_000);
                    while (backend.getInputStream().read() != -1) {
                        // Drain the request before asserting that the half-close reached the backend.
                    }
                    backend.getOutputStream().write("response".getBytes(StandardCharsets.US_ASCII));
                    backend.getOutputStream().flush();

                    byte[] response = client.getInputStream().readNBytes(8);
                    assertEquals("response", new String(response, StandardCharsets.US_ASCII));
                }
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void clientHalfCloseClosesRelayWhenBackendStaysOpenAfterResponse() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0)) {
            int proxyPort = FreePorts.anyInterfacePort();
            TestProxy proxy = new TestProxy("127.0.0.1", backendServer.getLocalPort());
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                client.setSoTimeout(3_000);
                client.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
                client.getOutputStream().flush();
                client.shutdownOutput();
                try (Socket backend = backendServer.accept()) {
                    while (backend.getInputStream().read() != -1) {
                        // Drain until the client half-close reaches the backend.
                    }
                    backend.getOutputStream().write("response".getBytes(StandardCharsets.US_ASCII));
                    backend.getOutputStream().flush();

                    assertEquals("response", new String(client.getInputStream().readNBytes(8),
                            StandardCharsets.US_ASCII));
                    assertEquals(-1, client.getInputStream().read());
                }
            } finally {
                proxy.stop();
            }
        }
    }

    @Test
    void keepsHealthyIdleConnectionOpenBeyondRelayShutdownDeadline() throws Exception {
        try (ServerSocket backendServer = new ServerSocket(0)) {
            int proxyPort = FreePorts.anyInterfacePort();
            TestProxy proxy = new TestProxy("127.0.0.1", backendServer.getLocalPort());
            proxy.start(proxyPort);

            try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                client.setSoTimeout(5_000);
                byte[] request = "*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII);
                client.getOutputStream().write(request);
                client.getOutputStream().flush();

                try (Socket backend = backendServer.accept()) {
                    backend.setSoTimeout(5_000);
                    assertEquals(new String(request, StandardCharsets.US_ASCII),
                            new String(backend.getInputStream().readNBytes(request.length),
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
        TestProxy proxy = new TestProxy("127.0.0.1", 1) {
            @Override
            ServerSocket listenSocket(int port, int backlog) {
                return shutdown.listener();
            }
        };

        proxy.start(0);
        shutdown.assertStopWaitsForAcceptLoop(proxy::stopForReset);
    }

    @Test
    void bindsWithABurstTolerantAcceptBacklog() throws Exception {
        AtomicInteger acceptBacklog = new AtomicInteger();
        TestProxy proxy = new TestProxy("127.0.0.1", 1) {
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

    private static class TestProxy extends AbstractRedisAuthProxy {
        private TestProxy(String backendHost, int backendPort) {
            super(org.jboss.logging.Logger.getLogger(TestProxy.class), "test", "test", "relay",
                    backendHost, backendPort);
        }

        @Override
        protected boolean authRequired() {
            return false;
        }

        @Override
        protected boolean authenticate(String username, String password, String sourceIp) {
            return true;
        }

        @Override
        protected void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // The peer may already be closed.
            }
        }
    }
}
