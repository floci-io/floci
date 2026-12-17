package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The sockets the IMDS server opens, on real addresses of this host. */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataServerListenersTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Vertx vertx = Vertx.vertx();
    private Ec2MetadataServer server;
    private int port;

    @AfterEach
    void close() throws Exception {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private Ec2MetadataServer server(Ec2MetadataBindAddresses addresses) throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ec2().imdsPort()).thenReturn(port);
        server = new Ec2MetadataServer(vertx, config, null, Clock.systemUTC(), null, null, addresses);
        return server;
    }

    @Test
    void listenersFollowFlociJoiningAndLeavingNetworks() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        CurrentContainerNetworkResolver membership =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        when(addresses.membershipSource()).thenReturn(membership);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        server(addresses).start().get(10, TimeUnit.SECONDS);
        assertTrue(accepts("127.0.0.1"));
        assertFalse(accepts("127.0.0.2"));

        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        membership.membershipChanged();
        awaitListening("127.0.0.2");
        assertEquals(Set.of("127.0.0.1", "127.0.0.2"), server.listenAddresses());

        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        membership.membershipChanged();
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        awaitRefused("127.0.0.2");
        assertTrue(accepts("127.0.0.1"));

        server.stop();
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        membership.membershipChanged();
        assertEquals(Set.of(), server.listenAddresses());
        awaitRefused("127.0.0.1");
        server = null;
    }

    @Test
    void anAddressDroppedAndWantedAgainAtOnceListensAgain() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        server(addresses).start().get(10, TimeUnit.SECONDS);

        for (int round = 0; round < 5; round++) {
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
            server.syncListeners();
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
            server.syncListeners().get(10, TimeUnit.SECONDS);

            assertEquals(Set.of("127.0.0.1", "127.0.0.2"), server.listenAddresses());
            assertTrue(accepts("127.0.0.2"), "127.0.0.2 does not listen after round " + round);
        }
    }

    @Test
    void listenersStayWhenFlocisNetworksCannotBeRead() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        CurrentContainerNetworkResolver membership =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        when(addresses.membershipSource()).thenReturn(membership);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        server(addresses).start().get(10, TimeUnit.SECONDS);

        when(addresses.resolve()).thenThrow(new IllegalStateException("Docker is unreachable"));
        assertTrue(server.syncListeners().handle((ok, failure) -> failure != null).get(10, TimeUnit.SECONDS));
        membership.membershipChanged();

        assertEquals(Set.of("127.0.0.1", "127.0.0.2"), server.listenAddresses());
        assertTrue(accepts("127.0.0.2"));
    }

    @Test
    void aListenerThatCannotOpenIsRetriedAtTheNextChange() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", DocumentationRanges.unbindableAddress()));
        Ec2MetadataServer server = server(addresses);

        assertTrue(server.start().handle((ok, failure) -> failure != null).get(10, TimeUnit.SECONDS));
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
    }

    /**
     * Natively, with the API on loopback, IMDS listens on loopback and the docker0 bridge alone: no other address of
     * this host, its LAN address among them, accepts a connection on the IMDS port.
     */
    @Test
    void nativelyWithALoopbackApiNothingListensBeyondLoopbackAndTheBridge() throws Exception {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.empty());
        when(config.dns().bridgeListenerEnabled()).thenReturn(true);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        Config mp = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("quarkus.http.host", "127.0.0.1"), "test", 400))
                .build();
        DockerBridgeAddress bridge = new DockerBridgeAddress();
        Optional<String> bridgeAddress = bridge.resolve();
        server(new Ec2MetadataBindAddresses(config, mp, detector, bridge,
                mock(CurrentContainerNetworkResolver.class))).start().get(10, TimeUnit.SECONDS);

        Set<String> expected = new HashSet<>(Set.of("127.0.0.1"));
        bridgeAddress.ifPresent(expected::add);
        assertEquals(expected, server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
        List<String> others = new ArrayList<>();
        for (NetworkInterface nic : NetworkInterface.networkInterfaces().toList()) {
            for (InetAddress address : nic.inetAddresses().toList()) {
                if (address instanceof Inet4Address && !address.isLoopbackAddress()
                        && !bridgeAddress.orElse("").equals(address.getHostAddress())) {
                    others.add(address.getHostAddress());
                }
            }
        }
        for (String other : others) {
            assertFalse(accepts(other), "IMDS accepted on " + other + ":" + port);
        }
    }

    private boolean accepts(String address) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private void awaitListening(String address) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && !accepts(address); attempt++) {
            Thread.sleep(50);
        }
        assertTrue(accepts(address), address + " never listened");
    }

    private void awaitRefused(String address) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && accepts(address); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts(address), address + " still listens");
    }
}
