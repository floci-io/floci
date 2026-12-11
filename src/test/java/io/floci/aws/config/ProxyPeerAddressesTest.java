package io.floci.aws.config;

import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProxyPeerAddressesTest {
    private final ProxyPeerAddresses peers = new ProxyPeerAddresses();
    private final SocketAddress client = SocketAddress.inetSocketAddress(32000, "127.0.0.1");
    private final SocketAddress server = SocketAddress.inetSocketAddress(4510, "127.0.0.1");
    private final SocketAddress original = SocketAddress.inetSocketAddress(41000, "192.0.2.10");

    @Test
    void requiresBothAddressesAndBothPortsInTheCorrectDirection() {
        assertEquals(client, peers.resolve(client, server));
        Runnable remove = peers.register(client, server, original);
        assertEquals(original, peers.resolve(SocketAddress.inetSocketAddress(32000, "127.0.0.1"),
                SocketAddress.inetSocketAddress(4510, "127.0.0.1")));
        assertEquals(client, peers.resolve(client, SocketAddress.inetSocketAddress(4511, "127.0.0.1")));
        assertEquals(client, peers.resolve(client, SocketAddress.inetSocketAddress(4510, "127.0.0.2")));
        SocketAddress otherPort = SocketAddress.inetSocketAddress(32001, "127.0.0.1");
        SocketAddress otherHost = SocketAddress.inetSocketAddress(32000, "127.0.0.2");
        assertEquals(otherPort, peers.resolve(otherPort, server));
        assertEquals(otherHost, peers.resolve(otherHost, server));
        assertEquals(server, peers.resolve(server, client));
        remove.run();
        remove.run();
        assertEquals(client, peers.resolve(client, server));
    }

    @Test
    void incompleteTupleKeepsTheObservedPeer() {
        peers.register(client, server, original);
        assertEquals(client, peers.resolve(client, null));
        assertNull(peers.resolve(null, server));
        assertNull(peers.resolve(null, null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedCleanupCannotRemoveAReusedTupleEvenWithTheSameOriginalPeer(boolean samePeer) {
        Runnable old = peers.register(client, server, original);
        SocketAddress next = samePeer ? original : SocketAddress.inetSocketAddress(41001, "192.0.2.11");
        Runnable current = peers.register(client, server, next);
        old.run();
        old.run();
        assertEquals(next, peers.resolve(client, server));
        current.run();
        assertEquals(client, peers.resolve(client, server));
    }

    @Test
    void distinctBackendTuplesDoNotShareCleanup() {
        SocketAddress tlsServer = SocketAddress.inetSocketAddress(4511, "::1");
        Runnable plain = peers.register(client, server, original);
        Runnable tls = peers.register(client, tlsServer, original);
        plain.run();
        assertEquals(client, peers.resolve(client, server));
        assertEquals(original, peers.resolve(client, tlsServer));
        tls.run();
        assertEquals(client, peers.resolve(client, tlsServer));
    }

    @Test
    void peerOfIsTheOriginalPeerOrNullForAnUnknownOrIncompleteTuple() {
        assertNull(peers.peerOf(client, server));
        Runnable remove = peers.register(client, server, original);
        assertEquals(original, peers.peerOf(client, server));
        assertNull(peers.peerOf(client, SocketAddress.inetSocketAddress(4511, "127.0.0.1")));
        assertNull(peers.peerOf(server, client));
        assertNull(peers.peerOf(client, null));
        assertNull(peers.peerOf(null, server));
        remove.run();
        assertNull(peers.peerOf(client, server));
    }
}
