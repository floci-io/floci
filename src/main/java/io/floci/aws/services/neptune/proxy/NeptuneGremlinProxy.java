package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.ListenBacklog;
import io.floci.aws.core.common.ProxyAcceptLoop;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;

/**
 * Transparent TCP proxy for a single Neptune DB cluster's Gremlin endpoint.
 *
 * <p>Neptune uses WebSocket over port 8182. The client (botocore) embeds SigV4 credentials
 * in the HTTP Upgrade headers. The backend TinkerPop Gremlin Server accepts plain WebSocket
 * without authentication, so we relay all bytes transparently without inspecting the payload.
 *
 * <p>Uses Java virtual threads for non-blocking I/O.
 */
public class NeptuneGremlinProxy {
    private static final long RELAY_JOIN_TIMEOUT_MILLIS = 1_000;

    private static final Logger LOG = Logger.getLogger(NeptuneGremlinProxy.class);

    private final String clusterId;
    private final String backendHost;
    private final int backendPort;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public NeptuneGremlinProxy(String clusterId, String backendHost, int backendPort) {
        this.clusterId = clusterId;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
    }

    public void start(int proxyPort) throws IOException {
        serverSocket = listenSocket(proxyPort, ListenBacklog.ACCEPT);
        running = true;
        acceptThread = Thread.ofVirtual().name("neptune-proxy-accept-" + clusterId).unstarted(this::acceptLoop);
        acceptThread.start();
        LOG.infov("Neptune Gremlin proxy started for cluster {0} on port {1} → {2}:{3}",
                clusterId, String.valueOf(proxyPort), backendHost, String.valueOf(backendPort));
    }

    /**
     * Opens the listening socket. A seam so a test can pin the accept backlog: a bound
     * {@code ServerSocket} does not report the backlog it was created with.
     */
    ServerSocket listenSocket(int proxyPort, int backlog) throws IOException {
        return new ServerSocket(proxyPort, backlog);
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
            ProxyAcceptLoop.awaitExit(acceptThread, ProxyAcceptLoop.DEFAULT_STOP_TIMEOUT,
                    "Neptune Gremlin proxy", "cluster " + clusterId);
        } catch (IOException | IllegalStateException e) {
            LOG.warnv(e, "Error stopping Neptune Gremlin proxy for cluster {0}", clusterId);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                Thread.ofVirtual().name("neptune-proxy-conn-" + clusterId).start(() -> relay(client));
            } catch (IOException e) {
                if (running) {
                    LOG.warnv("Accept error for cluster {0}: {1}", clusterId, e.getMessage());
                }
            }
        }
    }

    private void relay(Socket client) {
        try {
            client.setTcpNoDelay(true);
            Socket backend = new Socket(backendHost, backendPort);
            backend.setTcpNoDelay(true);
            bridge(client, backend);
        } catch (IOException e) {
            LOG.debugv("Failed to connect to Gremlin backend for cluster {0}: {1}",
                    clusterId, e.getMessage());
            closeQuietly(client);
        }
    }

    /**
     * Bidirectional byte relay. Relay threads are platform daemon threads; virtual threads
     * for I/O-bound work can stall WebSocket frame delivery under high concurrency.
     */
    private void bridge(Socket client, Socket backend) {
        CountDownLatch firstRelayDone = new CountDownLatch(1);
        Thread t1 = Thread.ofPlatform().daemon(true).name("neptune-relay-c2b-" + clusterId)
                .start(() -> {
                    try {
                        pipe(client, backend);
                    } finally {
                        firstRelayDone.countDown();
                    }
                });
        Thread t2 = Thread.ofPlatform().daemon(true).name("neptune-relay-b2c-" + clusterId)
                .start(() -> {
                    try {
                        pipe(backend, client);
                    } finally {
                        firstRelayDone.countDown();
                    }
                });
        try {
            firstRelayDone.await();
            t1.join(RELAY_JOIN_TIMEOUT_MILLIS);
            t2.join(RELAY_JOIN_TIMEOUT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(client);
            closeQuietly(backend);
        }
    }

    private static void pipe(Socket from, Socket to) {
        byte[] buf = new byte[8192];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // Normal when either side closes the connection
        } finally {
            shutdownOutput(to);
        }
    }

    private static void shutdownOutput(Socket s) {
        try {
            s.shutdownOutput();
        } catch (IOException ignored) {
            // The bridge closes both sockets after both relay directions finish.
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // The peer may already have closed the socket.
        }
    }
}
