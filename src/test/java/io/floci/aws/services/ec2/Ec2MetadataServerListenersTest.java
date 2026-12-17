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
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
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
        return server(addresses, null);
    }

    private Ec2MetadataServer server(Ec2MetadataBindAddresses addresses, Ec2MetadataServer.RetryTimer timer)
            throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ec2().imdsPort()).thenReturn(port);
        server = new Ec2MetadataServer(vertx, config, null, Clock.systemUTC(), null, null, addresses, timer);
        return server;
    }

    /** A timer whose tasks run only when the test says. */
    private static final class ManualTimer implements Ec2MetadataServer.RetryTimer {
        private final List<Duration> delays = new ArrayList<>();
        private final List<Runnable> tasks = new ArrayList<>();
        private final List<Boolean> cancelled = new ArrayList<>();

        @Override
        public synchronized Runnable schedule(Duration delay, Runnable task) {
            int index = tasks.size();
            delays.add(delay);
            tasks.add(task);
            cancelled.add(false);
            return () -> {
                synchronized (this) {
                    cancelled.set(index, true);
                }
            };
        }

        /** Runs the latest task, as its timer firing would. */
        void fire() {
            Runnable task;
            synchronized (this) {
                assertFalse(cancelled.get(tasks.size() - 1), "the retry was cancelled");
                task = tasks.get(tasks.size() - 1);
            }
            task.run();
        }

        synchronized List<Duration> delays() {
            return List.copyOf(delays);
        }

        synchronized boolean latestCancelled() {
            return cancelled.get(cancelled.size() - 1);
        }
    }

    private static Ec2MetadataBindAddresses.NetworksUnreadable unreadable(String... known) {
        return new Ec2MetadataBindAddresses.NetworksUnreadable(List.of(known),
                new IllegalStateException("Docker is unreachable"));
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
    void aRebindRefusedThroughEveryRetryFailsAndDropsTheAddress() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        server(addresses).start().get(10, TimeUnit.SECONDS);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        server.syncListeners().get(10, TimeUnit.SECONDS);
        InetSocketAddress dropped = new InetSocketAddress("127.0.0.2", port);
        ServerSocket[] holder = new ServerSocket[1];
        await("release of " + dropped).atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10))
                .ignoreException(BindException.class)
                .until(() -> (holder[0] = new ServerSocket(port, 50, dropped.getAddress())) != null);

        try (ServerSocket held = holder[0]) {
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> server.syncListeners().get(10, TimeUnit.SECONDS));

            assertInstanceOf(BindException.class, refused.getCause());
            assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
            assertTrue(held.isBound());
        }
    }

    @Test
    void theApiListenerOpensWhenTheFirstNetworkReadFails() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualTimer timer = new ManualTimer();

        assertTrue(server(addresses, timer).start().handle((ok, failure) -> failure != null)
                .get(10, TimeUnit.SECONDS));

        // start() fails only once the listeners it could open are open.
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
        assertEquals(List.of(Ec2MetadataServer.FIRST_NETWORK_RETRY), timer.delays());
    }

    @Test
    void networkListenersOpenWhenARetriedReadSucceeds() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualTimer timer = new ManualTimer();
        server(addresses, timer).start().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        for (int failure = 1; failure < 7; failure++) {
            timer.fire();
        }
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(30), Duration.ofSeconds(30)),
                timer.delays());
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());

        doReturn(List.of("127.0.0.1", "127.0.0.2")).when(addresses).resolve();
        timer.fire();

        assertEquals(Set.of("127.0.0.1", "127.0.0.2"), server.listenAddresses());
        awaitListening("127.0.0.2");
        assertEquals(7, timer.delays().size(), "a successful read schedules no retry");

        // The next failure starts again from the shortest wait, and keeps the network listener.
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        assertEquals(Ec2MetadataServer.FIRST_NETWORK_RETRY, timer.delays().get(7));
        assertEquals(Set.of("127.0.0.1", "127.0.0.2"), server.listenAddresses());
    }

    @Test
    void aSuccessfulSyncOrStopCancelsThePendingRetry() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualTimer timer = new ManualTimer();
        server(addresses, timer).start().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);

        doReturn(List.of("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().get(10, TimeUnit.SECONDS);
        assertTrue(timer.latestCancelled(), "a successful sync cancels the retry");

        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        assertFalse(timer.latestCancelled());
        server.stop();
        assertTrue(timer.latestCancelled(), "stop cancels the retry");
        assertEquals(Set.of(), server.listenAddresses());
        server = null;
    }

    @Test
    void listenersStayWhenFlocisNetworksCannotBeRead() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        CurrentContainerNetworkResolver membership =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        when(addresses.membershipSource()).thenReturn(membership);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", "127.0.0.2"));
        server(addresses, new ManualTimer()).start().get(10, TimeUnit.SECONDS);

        when(addresses.resolve()).thenThrow(unreadable("127.0.0.1"));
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
