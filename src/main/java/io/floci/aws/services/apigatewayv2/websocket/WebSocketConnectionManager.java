package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.Resettable;
import io.vertx.core.Context;
import io.vertx.core.http.ServerWebSocket;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * In-memory manager for active WebSocket connections.
 * Tracks connection metadata and live socket references.
 */
@ApplicationScoped
public class WebSocketConnectionManager implements Resettable {

    private static final Logger LOG = Logger.getLogger(WebSocketConnectionManager.class);

    /** How long a post or a close waits for the socket of a connection whose upgrade is completing. */
    private static final Duration SOCKET_WAIT = Duration.ofSeconds(5);

    private final ConcurrentHashMap<String, ConnectionInfo> connections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ServerWebSocket> sockets = new ConcurrentHashMap<>();

    /**
     * The socket of a registered connection whose upgrade has not completed yet. The client may already have read the
     * 101, so a post or a close in that window waits for the socket; it fails, and the caller answers Gone, if the
     * upgrade fails or the connection is removed.
     */
    private final ConcurrentHashMap<String, CompletableFuture<ServerWebSocket>> pendingSockets =
            new ConcurrentHashMap<>();

    /**
     * Tracks connections that were closed server-side via the @connections DELETE API.
     * When a connection is in this set, the $disconnect Lambda should NOT be invoked
     * because AWS does not invoke $disconnect for server-initiated disconnections via
     * the management API.
     */
    private final Set<String> serverInitiatedCloses = ConcurrentHashMap.newKeySet();

    /**
     * Register a new WebSocket connection's metadata, before the upgrade response is written, so that
     * {@code @connections} finds the connection as soon as the client has read the 101. The socket follows through
     * {@link #attachSocket} once the upgrade completes.
     */
    public void register(String connectionId, ConnectionInfo info) {
        pendingSockets.put(connectionId, new CompletableFuture<>());
        connections.put(connectionId, info);
        LOG.debugv("Registered WebSocket connection {0}", connectionId);
    }

    /**
     * Attach the upgraded socket to a registered connection, and release the posts and closes waiting for it.
     *
     * @return false, attaching nothing, when the connection is no longer registered
     */
    public boolean attachSocket(String connectionId, ServerWebSocket ws) {
        boolean[] attached = {false};
        connections.computeIfPresent(connectionId, (id, info) -> {
            sockets.put(id, ws);
            attached[0] = true;
            return info;
        });
        // Removed only after the socket is stored: a caller that finds no pending socket finds the socket.
        CompletableFuture<ServerWebSocket> pending = pendingSockets.remove(connectionId);
        if (pending != null) {
            if (attached[0]) {
                pending.complete(ws);
            } else {
                pending.cancel(false);
            }
        }
        return attached[0];
    }

    /**
     * The connection's socket, waiting up to {@link #SOCKET_WAIT} for one whose upgrade is completing. Only a worker
     * thread waits: on the event loop, which completes the upgrade, a connection without a socket is not active.
     *
     * @throws IllegalStateException if the connection is not active
     */
    private ServerWebSocket socketOf(String connectionId) {
        ServerWebSocket ws = sockets.get(connectionId);
        if (ws != null) {
            return ws;
        }
        CompletableFuture<ServerWebSocket> pending = pendingSockets.get(connectionId);
        if (pending != null && !Context.isOnEventLoopThread()) {
            try {
                return pending.get(SOCKET_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException | CancellationException e) {
                LOG.debugv("No socket for connection {0}: {1}", connectionId, e.toString());
            }
            throw new IllegalStateException("Connection " + connectionId + " is not active");
        }
        ws = sockets.get(connectionId);
        if (ws == null) {
            throw new IllegalStateException("Connection " + connectionId + " is not active");
        }
        return ws;
    }

    /**
     * Unregister a WebSocket connection, removing both metadata and socket reference.
     */
    public void unregister(String connectionId) {
        connections.remove(connectionId);
        CompletableFuture<ServerWebSocket> pending = pendingSockets.remove(connectionId);
        if (pending != null) {
            pending.cancel(false);
        }
        sockets.remove(connectionId);
        serverInitiatedCloses.remove(connectionId);
        LOG.debugv("Unregistered WebSocket connection {0}", connectionId);
    }

    public void clear() {
        // Connections first: an upgrade completing meanwhile then finds its connection gone and closes its socket,
        // and a socket attached just before is still in the map the loop below closes.
        pendingSockets.values().forEach(pending -> pending.cancel(false));
        pendingSockets.clear();
        connections.clear();
        for (String connectionId : sockets.keySet()) {
            ServerWebSocket ws = sockets.remove(connectionId);
            if (ws != null) {
                try {
                    ws.close();
                } catch (Exception e) {
                    LOG.debugv("Failed to close WebSocket connection {0} during reset: {1}",
                            connectionId, e.toString());
                }
            }
        }
        serverInitiatedCloses.clear();
    }

    /**
     * Send a text message to the specified connection.
     *
     * @throws IllegalStateException if the connection is not active
     */
    public void sendMessage(String connectionId, String message) {
        ServerWebSocket ws = socketOf(connectionId);
        try {
            ws.writeTextMessage(message);
        } catch (Exception e) {
            LOG.debugv("Failed to write message to connection {0}: {1}", connectionId, e.getMessage());
            throw new IllegalStateException("Connection " + connectionId + " is not active");
        }
    }

    /**
     * Close the specified connection via the @connections DELETE API.
     * Marks the connection as server-initiated so that the $disconnect Lambda
     * is NOT invoked when the close handler fires (matching AWS behavior).
     *
     * @throws IllegalStateException if the connection is not active
     */
    public void closeConnection(String connectionId) {
        ServerWebSocket ws = socketOf(connectionId);
        // Mark as server-initiated BEFORE closing so the close handler knows to skip $disconnect
        serverInitiatedCloses.add(connectionId);
        ws.close();
        // Note: unregister is called by the close handler in WebSocketHandler.onClose()
    }

    /**
     * Check whether a close was initiated by the server (via @connections DELETE API).
     * When true, the $disconnect Lambda should NOT be invoked.
     */
    public boolean isServerInitiatedClose(String connectionId) {
        return serverInitiatedCloses.contains(connectionId);
    }

    /**
     * Get connection metadata for the specified connection.
     *
     * @return the ConnectionInfo, or null if the connection is not active
     */
    public ConnectionInfo getConnectionInfo(String connectionId) {
        return connections.get(connectionId);
    }

    /**
     * Update the lastActiveAt timestamp on the connection metadata.
     */
    public void updateLastActiveAt(String connectionId) {
        ConnectionInfo info = connections.get(connectionId);
        if (info != null) {
            info.setLastActiveAt(System.currentTimeMillis());
        }
    }

    /**
     * Check whether a connection is currently active.
     */
    public boolean isConnected(String connectionId) {
        return sockets.containsKey(connectionId);
    }
}
