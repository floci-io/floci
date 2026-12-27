package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.testing.ManualRetryTimer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LoopbackAddresses;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The sockets the ECS task-role credentials server opens, on independently bindable loopback addresses. The
 * secondary address stands in for a Docker bridge or a network the container joins.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsTaskRoleCredentialsServerListenersTest {

    private static final String SECONDARY_LOOPBACK = LoopbackAddresses.secondary();

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final CurrentContainerNetworkResolver currentContainer = mock(CurrentContainerNetworkResolver.class);
    private final Vertx vertx = Vertx.vertx();
    private String apiHost = "127.0.0.1";
    private final ManualRetryTimer timer = new ManualRetryTimer();
    private EcsTaskRoleCredentialsServer server;
    private int port;

    @BeforeEach
    void server() throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        server = serverOn(vertx);
    }

    /** The server under test on {@code vertx}: the real one, or a mock standing in for one whose calls fail. */
    private EcsTaskRoleCredentialsServer serverOn(Vertx vertx) {
        return new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class),
                new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost, detector, bridge, currentContainer,
                        address -> address.equals("127.0.0.1") || address.equals(SECONDARY_LOOPBACK)), timer);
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
        assertFalse(accepts(SECONDARY_LOOPBACK), "another address of this host must not reach the server");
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
            assertFalse(accepts(SECONDARY_LOOPBACK), "another address of this host must not reach the server");
        } finally {
            outsideCdi.stop();
        }
    }

    @Test
    void nativelyTheServerListensOnTheDockerBridgeTheProxiesForwardTo() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts(SECONDARY_LOOPBACK), "the bridge address host.docker.internal points at");
        assertFalse(accepts("127.0.0.3"));
    }

    @Test
    void inAContainerWhoseApiListensOnEveryAddressTheServerDoesToo() throws Exception {
        apiHost = SECONDARY_LOOPBACK.contains(":") ? "::" : "0.0.0.0";
        when(detector.isRunningInContainer()).thenReturn(true);

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts(SECONDARY_LOOPBACK), "a proxy reaches a containerized Floci at its address on each network");
    }

    @Test
    void inAContainerWhoseApiListensOnLoopbackTheServerDoesNotListenOnEveryAddress() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertFalse(accepts(SECONDARY_LOOPBACK), "the server must listen no wider than the API");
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
        assertFalse(accepts(SECONDARY_LOOPBACK));

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));
        membershipChange.getValue().run();

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).until(() -> accepts(SECONDARY_LOOPBACK));
        assertFalse(accepts("127.0.0.3"));

        server.stop();
        verify(currentContainer).removeMembershipListener(membershipChange.getValue());
        awaitRefused(SECONDARY_LOOPBACK);
    }

    @Test
    void inAContainerWhoseApiListensOnLoopbackANetworkFlociLeavesLosesItsListener() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());
        assertTrue(accepts(SECONDARY_LOOPBACK));

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        membershipChange.getValue().run();

        awaitRefused(SECONDARY_LOOPBACK);
        assertTrue(accepts("127.0.0.1"), "loopback stays");
        assertTrue(server.isRunning());
    }

    @Test
    void aNewerReadOfFlociNetworksIsMadeOnlyOnceTheOlderOneIsApplied() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());
        CountDownLatch olderReadStarted = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicBoolean olderApplied = new AtomicBoolean();
        Thread newer = new Thread(membershipChange.getValue(), "newer-membership-change");
        when(currentContainer.resolveContainerAddresses()).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                // Floci joined a network. This read returns once the newer notification waits for it, or has read.
                olderReadStarted.countDown();
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(5))
                        .until(() -> reads.get() > 1 || newer.getState() == Thread.State.BLOCKED);
                return Map.of("tasks", SECONDARY_LOOPBACK);
            }
            // Floci left it again; this read finds what the older one applied.
            olderApplied.set(server.listenAddresses().contains(SECONDARY_LOOPBACK));
            return Map.of();
        });

        CompletableFuture<Void> older = CompletableFuture.runAsync(membershipChange.getValue());
        assertTrue(olderReadStarted.await(10, TimeUnit.SECONDS));
        newer.start();
        older.get(10, TimeUnit.SECONDS);
        newer.join(10_000);

        assertTrue(olderApplied.get(), "the newer read is made only once the older one is applied");
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses(), "the newer read is applied last");
        awaitRefused(SECONDARY_LOOPBACK);
    }

    @Test
    void aNetworkAddressThatCannotBeBoundYetIsListenedOnOnceItIsFree() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        server.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName(SECONDARY_LOOPBACK), port));
            membershipChange.getValue().run();
            await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                    .until(() -> timer.delays().equals(List.of(NetworkListeners.FIRST_NETWORK_RETRY)));
            assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        }
        timer.fire();

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).until(() -> accepts(SECONDARY_LOOPBACK));
    }

    @Test
    void inAContainerWhoseNetworksCannotBeReadYetTheServerReadsThemAgainUntilItCan() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses())
                .thenThrow(new IllegalStateException("Docker cannot inspect this container"))
                .thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"), "loopback does not wait for Docker");
        assertEquals(List.of(NetworkListeners.FIRST_NETWORK_RETRY), timer.delays());
        timer.fire();
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).until(() -> accepts(SECONDARY_LOOPBACK));
    }

    @Test
    void aBindThatFailsOnOneAddressLeavesNoneOpenAndTheNextStartBindsThemAll() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));

        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName(SECONDARY_LOOPBACK), port));
            assertThrows(ExecutionException.class, () -> server.start().get(10, TimeUnit.SECONDS));
            assertFalse(server.isRunning(), "a failed bind counts as no server");
            assertFalse(accepts("127.0.0.1"), "the start fails only once the other sockets are closed");
        }

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(server.isRunning());
        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts(SECONDARY_LOOPBACK));
    }

    /** Vert.x runs the handler of a bind that has already failed at once, on the thread that starts the server. */
    @Test
    void aStartWhoseBindsHaveAlreadyFailedCountsAsNoServer() throws Exception {
        Vertx failing = mock(Vertx.class);
        HttpServer refused = mock(HttpServer.class);
        when(failing.createHttpServer(any(HttpServerOptions.class))).thenReturn(refused);
        when(refused.requestHandler(any())).thenReturn(refused);
        when(refused.listen(anyInt(), anyString()))
                .thenReturn(Future.failedFuture(new BindException("Address already in use")));
        when(refused.close()).thenReturn(Future.succeededFuture());
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));
        EcsTaskRoleCredentialsServer early = serverOn(failing);

        CompletableFuture<Void> first = early.start();

        assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
        assertFalse(early.isRunning(), "a failed bind counts as no server");
        assertNotSame(first, early.start(), "the next start tries every bind again");
    }

    /**
     * A bind that throws instead of failing its future, as a listen on a closed Vert.x instance does, fails the start
     * like a failed bind: it neither throws out of the start nor leaves a start that never completes behind.
     */
    @Test
    void aStartWhoseBindThrowsCountsAsNoServer() throws Exception {
        Vertx failing = mock(Vertx.class);
        HttpServer refused = mock(HttpServer.class);
        when(failing.createHttpServer(any(HttpServerOptions.class))).thenReturn(refused);
        when(refused.requestHandler(any())).thenReturn(refused);
        when(refused.listen(anyInt(), anyString())).thenThrow(new IllegalStateException("Vert.x is closed"));
        when(refused.close()).thenReturn(Future.succeededFuture());
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));
        EcsTaskRoleCredentialsServer early = serverOn(failing);

        CompletableFuture<Void> first = early.start();

        ExecutionException failed = assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failed.getCause());
        assertFalse(early.isRunning(), "a bind that throws counts as no server");
        assertNotSame(first, early.start(), "the next start tries every bind again");
    }

    /**
     * A rebind Vert.x will not make or schedule, after its address was closed and a bind there was refused, fails that
     * sync instead of leaving it waiting: the address is dropped and the sync completes, failed.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRebindVertxWillNotMakeOrScheduleFailsTheSync(boolean timerThrows) throws Exception {
        Vertx failing = mock(Vertx.class);
        HttpServer listener = mock(HttpServer.class);
        IllegalStateException closed = new IllegalStateException("Vert.x is closed");
        if (timerThrows) {
            when(failing.createHttpServer(any(HttpServerOptions.class))).thenReturn(listener);
            when(failing.setTimer(anyLong(), any())).thenThrow(closed);
        } else {
            when(failing.createHttpServer(any(HttpServerOptions.class)))
                    .thenReturn(listener, listener, listener).thenThrow(closed);
        }
        when(listener.requestHandler(any())).thenReturn(listener);
        when(listener.listen(anyInt(), eq("127.0.0.1"))).thenReturn(Future.succeededFuture(listener));
        when(listener.listen(anyInt(), eq(SECONDARY_LOOPBACK))).thenReturn(Future.succeededFuture(listener))
                .thenReturn(Future.failedFuture(new BindException("Address already in use")));
        when(listener.close()).thenReturn(Future.succeededFuture());
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));
        EcsTaskRoleCredentialsServer early = serverOn(failing);
        early.start().get(10, TimeUnit.SECONDS);
        ArgumentCaptor<Runnable> membershipChange = ArgumentCaptor.forClass(Runnable.class);
        verify(currentContainer).onMembershipChange(membershipChange.capture());
        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of());
        membershipChange.getValue().run();
        assertEquals(Set.of("127.0.0.1"), early.listenAddresses());

        when(currentContainer.resolveContainerAddresses()).thenReturn(Map.of("tasks", SECONDARY_LOOPBACK));
        membershipChange.getValue().run();

        assertEquals(Set.of("127.0.0.1"), early.listenAddresses(), "the rebind's address is dropped");
        assertEquals(List.of(NetworkListeners.FIRST_NETWORK_RETRY), timer.delays(), "and tried again later");
    }

    /** A listener that cannot even be created fails the start the same way. */
    @Test
    void aStartWhoseListenerCannotBeCreatedCountsAsNoServer() throws Exception {
        Vertx failing = mock(Vertx.class);
        when(failing.createHttpServer(any(HttpServerOptions.class)))
                .thenThrow(new IllegalStateException("Vert.x is closed"));
        EcsTaskRoleCredentialsServer early = serverOn(failing);

        CompletableFuture<Void> first = early.start();

        assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
        assertFalse(early.isRunning());
        assertNotSame(first, early.start());
    }

    /** A start while a failed one still closes its listeners waits on it, so that cleanup cannot close the new start's. */
    @Test
    void aStartWhileAFailedStartStillClosesWaitsOnIt() throws Exception {
        Vertx failing = mock(Vertx.class);
        HttpServer listener = mock(HttpServer.class);
        Promise<Void> closing = Promise.promise();
        when(failing.createHttpServer(any(HttpServerOptions.class))).thenReturn(listener);
        when(listener.requestHandler(any())).thenReturn(listener);
        when(listener.listen(anyInt(), eq("127.0.0.1"))).thenReturn(Future.succeededFuture(listener));
        when(listener.listen(anyInt(), eq(SECONDARY_LOOPBACK)))
                .thenReturn(Future.failedFuture(new BindException("Address already in use")));
        when(listener.close()).thenReturn(closing.future());
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));
        EcsTaskRoleCredentialsServer early = serverOn(failing);

        CompletableFuture<Void> failed = early.start();

        assertSame(failed, early.start(), "a start during the cleanup waits on the failed one");
        assertFalse(failed.isDone(), "the failed start completes once its listeners are closed");
        closing.complete();
        assertThrows(ExecutionException.class, () -> failed.get(10, TimeUnit.SECONDS));
        assertFalse(early.isRunning());
        assertNotSame(failed, early.start(), "the next start tries every bind again");
    }

    @Test
    void stopClosesEveryListener() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of(SECONDARY_LOOPBACK));
        server.start().get(10, TimeUnit.SECONDS);

        server.stop();

        assertFalse(server.isRunning());
        awaitRefused("127.0.0.1");
        awaitRefused(SECONDARY_LOOPBACK);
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
