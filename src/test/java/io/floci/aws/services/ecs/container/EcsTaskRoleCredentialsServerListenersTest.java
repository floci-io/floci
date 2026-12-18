package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The sockets the ECS task-role credentials server opens, on real addresses of this host. 127.0.0.2 stands for an
 * address of the host the server must not answer on, and, given as the Docker bridge address, for docker0.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsTaskRoleCredentialsServerListenersTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final CurrentContainerNetworkResolver currentContainer = mock(CurrentContainerNetworkResolver.class);
    private final Vertx vertx = Vertx.vertx();
    private String apiHost = "127.0.0.1";
    private EcsTaskRoleCredentialsServer server;
    private int port;

    @BeforeEach
    void server() throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class),
                new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost, detector, bridge, currentContainer,
                        address -> address.startsWith("127.")));
    }

    @AfterEach
    void close() throws Exception {
        server.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void nativelyByDefaultTheServerDoesNotListenOnEveryAddress() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.empty());

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"), "loopback, where Docker Desktop delivers host.docker.internal");
        assertFalse(accepts("127.0.0.2"), "another address of this host must not reach the server");
    }

    /** The server tests and tools build outside CDI chooses its addresses the same way, for the host it is on. */
    @Test
    void aServerBuiltOutsideCdiDoesNotListenOnEveryAddressNatively() throws Exception {
        assumeFalse(new ContainerDetector().isRunningInContainer(), "this JVM runs in a container");
        EcsTaskRoleCredentialsServer outsideCdi =
                new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class));
        try {
            outsideCdi.start().get(10, TimeUnit.SECONDS);

            assertTrue(accepts("127.0.0.1"));
            assertFalse(accepts("127.0.0.2"), "another address of this host must not reach the server");
        } finally {
            outsideCdi.stop();
        }
    }

    @Test
    void nativelyTheServerListensOnTheDockerBridgeTheProxiesForwardTo() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"), "the bridge address host.docker.internal points at");
        assertFalse(accepts("127.0.0.3"));
    }

    @Test
    void inAContainerWhoseApiListensOnEveryAddressTheServerDoesToo() throws Exception {
        apiHost = "0.0.0.0";
        when(detector.isRunningInContainer()).thenReturn(true);

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"), "a proxy reaches a containerized Floci at its address on each network");
    }

    @Test
    void inAContainerWhoseApiListensOnLoopbackTheServerDoesNotListenOnEveryAddress() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertFalse(accepts("127.0.0.2"), "the server must listen no wider than the API");
    }

    @Test
    void inAContainerWhoseApiListensOnLoopbackANetworkFlociJoinsGetsAListener() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        InOrder followedFirst = inOrder(currentContainer);
        followedFirst.verify(currentContainer).onMembershipChange(membershipChange.capture());
        followedFirst.verify(currentContainer).resolveContainerAddresses();
        assertFalse(accepts("127.0.0.2"));

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", "127.0.0.2"));
        membershipChange.getValue().run();

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).until(() -> accepts("127.0.0.2"));
        assertFalse(accepts("127.0.0.3"));

        server.stop();
        verify(currentContainer).removeMembershipListener(membershipChange.getValue());
        awaitRefused("127.0.0.2");
    }

    @Test
    void inAContainerWhoseApiListensOnLoopbackANetworkFlociLeavesLosesItsListener() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", "127.0.0.2"));
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());
        assertTrue(accepts("127.0.0.2"));

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        membershipChange.getValue().run();

        awaitRefused("127.0.0.2");
        assertTrue(accepts("127.0.0.1"), "loopback stays");
        assertTrue(server.isRunning());
    }

    @Test
    void anOlderReadOfFlociNetworksCannotUndoANewerOne() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());
        CountDownLatch olderReadStarted = new CountDownLatch(1);
        CountDownLatch olderReadReturns = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        when(currentContainer.resolveContainerAddresses()).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                olderReadStarted.countDown();
                assertTrue(olderReadReturns.await(10, TimeUnit.SECONDS));
                return Map.of();
            }
            return Map.of("tasks", "127.0.0.2");
        });

        CompletableFuture<Void> older = CompletableFuture.runAsync(membershipChange.getValue());
        assertTrue(olderReadStarted.await(10, TimeUnit.SECONDS));
        CompletableFuture<Void> newer = CompletableFuture.runAsync(membershipChange.getValue());
        assertThrows(TimeoutException.class, () -> newer.get(1, TimeUnit.SECONDS),
                "a newer read waits for the older one to be applied");
        olderReadReturns.countDown();
        older.get(10, TimeUnit.SECONDS);
        newer.get(10, TimeUnit.SECONDS);

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).until(() -> accepts("127.0.0.2"));
    }

    @Test
    void aNetworkAddressThatCannotBeBoundYetIsBoundOnceItCan() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", "127.0.0.2"));
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), port));
            membershipChange.getValue().run();
            await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                    .until(() -> !server.listensOn("127.0.0.2"));
        }

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() -> accepts("127.0.0.2"));
    }

    @Test
    void inAContainerWhoseNetworksCannotBeReadYetTheServerReadsThemAgainUntilItCan() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses())
                .thenThrow(new IllegalStateException("Docker cannot inspect this container"))
                .thenReturn(Map.of("tasks", "127.0.0.2"));

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"), "loopback does not wait for Docker");
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() -> accepts("127.0.0.2"));
    }

    @Test
    void aBindThatFailsOnOneAddressLeavesNoneOpenAndTheNextStartBindsThemAll() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));

        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), port));
            assertThrows(ExecutionException.class, () -> server.start().get(10, TimeUnit.SECONDS));
            assertFalse(server.isRunning(), "a failed bind counts as no server");
            assertFalse(accepts("127.0.0.1"), "the start fails only once the other sockets are closed");
        }

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(server.isRunning());
        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"));
    }

    /** Vert.x runs the handler of a bind that has already failed at once, on the thread that starts the server. */
    @Test
    void aStartWhoseBindsHaveAlreadyFailedCountsAsNoServer() throws Exception {
        Vertx failing = mock(Vertx.class);
        HttpServer refused = mock(HttpServer.class);
        when(failing.createHttpServer()).thenReturn(refused);
        when(refused.requestHandler(any())).thenReturn(refused);
        when(refused.listen(anyInt(), anyString()))
                .thenReturn(Future.failedFuture(new BindException("Address already in use")));
        when(refused.close()).thenReturn(Future.succeededFuture());
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));
        EcsTaskRoleCredentialsServer early = new EcsTaskRoleCredentialsServer(failing, config,
                mock(EcsTaskRoleCredentials.class),
                new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost, detector, bridge, currentContainer,
                        address -> false));

        CompletableFuture<Void> first = early.start();

        assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
        assertFalse(early.isRunning(), "a failed bind counts as no server");
        assertNotSame(first, early.start(), "the next start tries every bind again");
    }

    @Test
    void stopClosesEveryListener() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));
        server.start().get(10, TimeUnit.SECONDS);

        server.stop();

        assertFalse(server.isRunning());
        awaitRefused("127.0.0.1");
        awaitRefused("127.0.0.2");
    }

    @Test
    void anExplicitHostOutsideLoopbackWithoutConsentOpensNothing() {
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("0.0.0.0"));

        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> server.start().get(10, TimeUnit.SECONDS));

        assertInstanceOf(IllegalStateException.class, refused.getCause());
        assertFalse(server.isRunning());
        assertFalse(accepts("127.0.0.1"));
    }

    private boolean accepts(String address) {
        return TcpListenerProbe.accepts(new InetSocketAddress(address, port));
    }

    private void awaitRefused(String address) {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .until(() -> !accepts(address));
    }
}
