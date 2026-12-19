package io.floci.aws.services.aps;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class CortexSidecarManagerTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig.ApsServiceConfig aps = mock(EmulatorConfig.ApsServiceConfig.class);
    private final EmulatorConfig config = config(aps);
    private final AtomicInteger readyProbes = new AtomicInteger();
    private final AtomicInteger unreadyAnswers = new AtomicInteger();
    private HttpServer fakeCortex;

    @AfterEach
    void stopFakeCortex() {
        if (fakeCortex != null) {
            fakeCortex.stop(0);
        }
    }

    @Test
    void aConfiguredUrlSkipsContainerManagement() {
        when(aps.cortexUrl()).thenReturn(Optional.of(" http://cortex.internal:9009/ "));

        CortexSidecarManager manager = manager();

        assertEquals("http://cortex.internal:9009", manager.ensureReady());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void theManagedContainerRunsSingleProcessMultiTenantCortexOnLoopbackOnly() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("quay.io/cortexproject/cortex:v1.22.0");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("quay.io/cortexproject/cortex:v1.22.0")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));

        CortexSidecarManager manager = manager();

        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());
        verify(builder).withCmd(CortexSidecarManager.command());
        verify(builder).withLoopbackPortBinding(CortexSidecarManager.CORTEX_PORT, 0);
        verify(builder, never()).withDynamicPort(anyInt());
        verify(builder, never()).withPortBinding(anyInt(), anyInt());
        verify(lifecycleManager).removeIfExistsStrict(anyString());
        assertTrue(CortexSidecarManager.command().contains("-target=all"));
        assertTrue(CortexSidecarManager.command().contains("-auth.enabled=true"));
        assertTrue(CortexSidecarManager.command().contains("-ruler.enable-api=true"));
        assertTrue(CortexSidecarManager.command().contains(
                "-alertmanager.web.external-url=http://localhost:9009/alertmanager"));
    }

    @Test
    void theContainerNamesItsServiceAndComponentButNoOneResource() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));

        manager().ensureReady();

        verify(builder).withLabels(ContainerStorageHelper.resourceIdentityLabels("aps", null, null, null));
        verify(builder).withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, "cortex"));
    }

    @Test
    void noContainerIsStartedOnceShutdownHasBegun() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        CortexSidecarManager manager = manager();

        manager.beginShutdown();

        assertThrows(IllegalStateException.class, manager::ensureReady);
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void aStartUnderWayWhenShutdownBeginsIsRemovedByTheShutdownsStop() throws Exception {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch created = new CountDownLatch(1);
        when(lifecycleManager.createAndStart(any())).thenAnswer(invocation -> {
            creating.countDown();
            created.await();
            return new ContainerInfo("cortex-1",
                    Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port)));
        });
        CortexSidecarManager manager = manager();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<String> start = threads.submit(manager::ensureReady);
            creating.await();
            manager.beginShutdown();
            Future<?> stop = threads.submit(manager::stopManagedContainers);
            created.countDown();
            start.get(30, TimeUnit.SECONDS);
            stop.get(30, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }

        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", null);
        assertThrows(IllegalStateException.class, manager::ensureReady);
        verify(lifecycleManager, times(1)).createAndStart(any());
    }

    @Test
    void noContainerIsStartedWhereItsLoopbackPortIsOutOfFlocisReach() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);

        IllegalStateException unreachable = assertThrows(IllegalStateException.class, manager()::ensureReady);

        assertTrue(unreachable.getMessage().contains(CortexSidecarManager.URL_ENV), unreachable.getMessage());
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void aReadyContainerIsReusedAndOnlyStartedOnce() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();

        String first = manager.ensureReady();
        String second = manager.ensureReady();

        assertEquals(first, second);
        verify(lifecycleManager, times(1)).createAndStart(any());
        assertTrue(readyProbes.get() >= 2, "the reused container is probed before it is handed out again");
    }

    @Test
    void aRunningContainerThatIsSlowToAnswerIsWaitedForAndKept() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.RUNNING,
                ContainerLiveness.UNKNOWN);
        CortexSidecarManager manager = manager();
        manager.ensureReady();

        unreadyAnswers.set(1);
        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());
        unreadyAnswers.set(1);
        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());

        verify(lifecycleManager, times(1)).createAndStart(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any());
    }

    @Test
    void aManagedContainerThatStoppedAnsweringIsReplaced() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int firstPort = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", firstPort))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        fakeCortex.stop(0);
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
        int secondPort = startFakeCortex();
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-2",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", secondPort))));

        assertEquals("http://127.0.0.1:" + secondPort, manager.ensureReady());
        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", null);
    }

    @Test
    void aStoppedContainerThatCannotBeRemovedIsStillReplacedOnceItsNameIsFree() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        unreadyAnswers.set(1);
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).stopAndRemoveStrict("cortex-1", null);

        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());

        verify(lifecycleManager, times(2)).removeIfExistsStrict(anyString());
        verify(lifecycleManager, times(2)).createAndStart(any());
    }

    @Test
    void aContainerLeftUnderItsNameFailsTheStartWithDockersReason() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        IllegalStateException inUse = new IllegalStateException("The container is still in use");
        doThrow(inUse).when(lifecycleManager).removeIfExistsStrict(anyString());

        assertSame(inUse, assertThrows(IllegalStateException.class, manager()::ensureReady));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void aResetWhoseStopFailsNeverServesTheOldContainerAgain() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).stopAndRemoveStrict("cortex-1", null);

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);
        manager.ensureReady();

        verify(lifecycleManager, times(2)).removeIfExistsStrict(anyString());
        verify(lifecycleManager, times(2)).createAndStart(any());
    }

    @Test
    void aContainerThatNeverBecameReadyIsRemovedAndForgotten() throws IOException {
        CortexSidecarManager manager = managerOfAContainerThatNeverBecomesReady();

        assertThrows(IllegalStateException.class, () -> ensureReadyInterrupted(manager));
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).stopAndRemoveStrict("cortex-1", null);
    }

    @Test
    void aContainerThatNeverBecameReadyAndCouldNotBeRemovedIsRemovedByTheNextReset() throws IOException {
        CortexSidecarManager manager = managerOfAContainerThatNeverBecomesReady();
        IllegalStateException busy = new IllegalStateException("Docker is busy");
        doThrow(busy).doNothing().when(lifecycleManager).stopAndRemoveStrict("cortex-1", null);

        IllegalStateException notReady = assertThrows(IllegalStateException.class,
                () -> ensureReadyInterrupted(manager));
        manager.stopManagedContainers();

        assertSame(busy, notReady.getSuppressed()[0]);
        verify(lifecycleManager, times(2)).stopAndRemoveStrict("cortex-1", null);
    }

    @Test
    void aStartThatFailsIsRetriedOnTheNextUse() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        int port = startFakeCortex();
        when(lifecycleManager.createAndStart(any())).thenThrow(new IllegalStateException("no Docker"))
                .thenReturn(new ContainerInfo("cortex-1",
                        Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();

        assertEquals("no Docker", assertThrows(IllegalStateException.class, manager::ensureReady).getMessage());
        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());
    }

    @Test
    void stopManagedContainersStopsTheContainerAndTheNextUseStartsAnother() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();

        manager.stopManagedContainers();
        manager.ensureReady();

        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", null);
        verify(lifecycleManager, times(2)).createAndStart(any());
    }

    @Test
    void stopManagedContainersDoesNothingWhenNothingWasStarted() {
        CortexSidecarManager manager = manager();

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    private CortexSidecarManager managerOfAContainerThatNeverBecomesReady() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        unreadyAnswers.set(Integer.MAX_VALUE);
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        return manager();
    }

    /**
     * Calls {@code ensureReady} on an interrupted thread, so the readiness wait gives up at its first pause instead
     * of polling for its full limit.
     */
    private static void ensureReadyInterrupted(CortexSidecarManager manager) {
        Thread.currentThread().interrupt();
        try {
            manager.ensureReady();
        } finally {
            Thread.interrupted();
        }
    }

    private CortexSidecarManager manager() {
        return new CortexSidecarManager(containerBuilder, lifecycleManager, config);
    }

    private static EmulatorConfig config(EmulatorConfig.ApsServiceConfig aps) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(config.services()).thenReturn(services);
        when(services.aps()).thenReturn(aps);
        when(config.docker()).thenReturn(docker);
        when(docker.network()).thenReturn(Optional.empty());
        return config;
    }

    private int startFakeCortex() throws IOException {
        fakeCortex = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveReady();
        return fakeCortex.getAddress().getPort();
    }

    private void serveReady() {
        fakeCortex.createContext(CortexSidecarManager.READY_PATH, exchange -> {
            readyProbes.incrementAndGet();
            boolean unready = unreadyAnswers.getAndUpdate(left -> Math.max(0, left - 1)) > 0;
            exchange.sendResponseHeaders(unready ? 503 : 200, -1);
            exchange.close();
        });
        fakeCortex.start();
    }
}
