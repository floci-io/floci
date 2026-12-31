package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class CortexSidecarManagerTest {

    /** Cortex's volume, under no resource namespace. */
    private static final String VOLUME = "floci-aws-aps-cortex-data";

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig.ApsServiceConfig aps = mock(EmulatorConfig.ApsServiceConfig.class);
    private final EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
    private final EmulatorConfig.ApsStorageConfig apsStorage = mock(EmulatorConfig.ApsStorageConfig.class);
    private final EmulatorConfig config = config(aps, storage, apsStorage);
    private final ContainerDetector containerDetector = mock(ContainerDetector.class);
    private final CortexLogShipper logShipper = mock(CortexLogShipper.class);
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
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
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

    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true"})
    void onlyNativeLinuxNeedsTheGatewayForSnsNotifications(boolean linux, boolean containerized) throws IOException {
        managedContainerStarts();
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("2");
        when(containerDetector.isRunningInContainer()).thenReturn(containerized);
        DockerHostResolver host = mock(DockerHostResolver.class);
        when(host.isLinuxHost()).thenReturn(linux);
        ContainerBuilder containers = new ContainerBuilder(config, host, mock(EmbeddedDnsServer.class));

        new CortexSidecarManager(containers, lifecycleManager, containerDetector, config, logShipper).ensureReady();

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(spec.capture(), beforeStart());
        assertEquals(linux && !containerized ? List.of("host.docker.internal:host-gateway") : List.of(),
                spec.getValue().extraHosts());
    }

    @Test
    void theRulerAlertsCortexsOwnAlertmanagerAndEveryTenantHasAmpsLimits() {
        List<String> command = CortexSidecarManager.command();

        assertTrue(command.contains("-alertmanager.enable-api=true"), command::toString);
        assertTrue(command.contains("-ruler.alertmanager-url=http://127.0.0.1:9009/alertmanager"), command::toString);
        assertTrue(command.contains("-runtime-config.file=/data/runtime-config.yaml"), command::toString);
        assertTrue(command.containsAll(CortexLimits.flags(ApsQuotas.table())), command::toString);
    }

    @Test
    void cortexLogsInJsonWithTheQueryStatisticsAndGrafanaHeadersTheShipperReads() {
        List<String> command = CortexSidecarManager.command();

        assertTrue(command.containsAll(List.of("-log.level=info", "-log.format=json",
                "-frontend.query-stats-enabled=true", "-ruler.query-stats-enabled=true",
                "-api.http-request-headers-to-log=X-Dashboard-Uid", "-api.http-request-headers-to-log=X-Panel-Id")),
                command::toString);
        assertFalse(command.contains("-log.level=warn"), command::toString);
    }

    @Test
    void theShipperFollowsEachStartedContainerAndItsTeardownReadsTheLastLines() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        Closeable follow = mock(Closeable.class);
        when(logShipper.follow("cortex-1")).thenReturn(follow);
        CortexSidecarManager manager = manager();

        manager.ensureReady();
        verify(logShipper).follow("cortex-1");
        verify(follow, never()).close();

        // The strict teardown reads the stopped container's last lines, then closes the follow.
        manager.stopManagedContainers();
        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", follow);
    }

    @Test
    void aTeardownThatFailsKeepsTheFollowForItsRetry() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        Closeable follow = mock(Closeable.class);
        when(logShipper.follow("cortex-1")).thenReturn(follow);
        doThrow(new IllegalStateException("Docker is busy")).doNothing().when(lifecycleManager)
                .stopAndRemoveStrict("cortex-1", follow);
        CortexSidecarManager manager = manager();
        manager.ensureReady();

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);
        manager.stopManagedContainers();

        verify(lifecycleManager, times(2)).stopAndRemoveStrict("cortex-1", follow);
    }

    @Test
    void cortexServesWhenItsLogCannotBeFollowed() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        when(logShipper.follow("cortex-1")).thenThrow(new IllegalStateException("Docker refused the log follow"));

        assertEquals("http://127.0.0.1:" + port, manager().ensureReady());
    }

    @Test
    void theRuntimeConfigurationIsInTheContainerBeforeCortexStartsAndRewrittenOnRequest() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        List<String> copied = copiedFiles();
        CortexSidecarManager manager = manager();
        assertFalse(manager.writeRuntimeConfig("overrides: {}\n"));

        assertEquals(new CortexSidecarManager.Ready("http://127.0.0.1:" + port, 1), manager.ready());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<String>> step = ArgumentCaptor.forClass(Consumer.class);
        verify(lifecycleManager).createAndStart(any(), step.capture());
        step.getValue().accept("cortex-1");
        assertTrue(manager.writeRuntimeConfig("overrides:\n  t: {}\n"));

        assertEquals(List.of("data/runtime-config.yaml=" + CortexRuntimeConfig.EMPTY,
                "data/runtime-config.yaml=overrides:\n  t: {}\n"), copied);
        assertTrue(manager.isStarted());
    }

    @Test
    void aConfiguredCortexKeepsItsOwnRuntimeConfiguration() {
        when(aps.cortexUrl()).thenReturn(Optional.of("http://cortex.example:9009"));
        CortexSidecarManager manager = manager();

        assertEquals(new CortexSidecarManager.Ready("http://cortex.example:9009", 1), manager.ready());

        assertTrue(manager.isStarted());
        assertFalse(manager.writeRuntimeConfig("overrides: {}\n"));
    }

    /** Each file copied into the container, as its path and content, read from the tar Docker is given. */
    private List<String> copiedFiles() {
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.copyArchiveToContainerCmd("cortex-1")).thenReturn(copy);
        List<String> copied = new ArrayList<>();
        when(copy.withTarInputStream(any())).thenAnswer(invocation -> {
            try (TarArchiveInputStream tar = new TarArchiveInputStream(invocation.<InputStream>getArgument(0))) {
                TarArchiveEntry entry = tar.getNextEntry();
                copied.add(entry.getName() + "=" + new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
            return copy;
        });
        when(copy.withRemotePath(anyString())).thenAnswer(invocation -> {
            assertEquals("/", invocation.getArgument(0));
            return copy;
        });
        return copied;
    }

    @SuppressWarnings("unchecked")
    private static Consumer<String> beforeStart() {
        return any(Consumer.class);
    }

    @Test
    void theContainerNamesItsServiceAndComponentButNoOneResource() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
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
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenAnswer(invocation -> {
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
        verify(lifecycleManager, times(1)).createAndStart(any(), beforeStart());
    }

    @Test
    void noContainerIsStartedWhereItsLoopbackPortIsOutOfFlocisReach() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);

        IllegalStateException unreachable = assertThrows(IllegalStateException.class, manager()::ensureReady);

        assertTrue(unreachable.getMessage().contains(CortexSidecarManager.URL_ENV), unreachable.getMessage());
        verify(lifecycleManager, never()).createAndStart(any(), beforeStart());
    }

    @Test
    void aReadyContainerIsReusedAndOnlyStartedOnce() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();

        String first = manager.ensureReady();
        String second = manager.ensureReady();

        assertEquals(first, second);
        verify(lifecycleManager, times(1)).createAndStart(any(), beforeStart());
        assertTrue(readyProbes.get() >= 2, "the reused container is probed before it is handed out again");
    }

    @Test
    void aRunningContainerThatIsSlowToAnswerIsWaitedForAndKept() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.RUNNING,
                ContainerLiveness.UNKNOWN);
        CortexSidecarManager manager = manager();
        manager.ensureReady();

        unreadyAnswers.set(1);
        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());
        unreadyAnswers.set(1);
        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());

        verify(lifecycleManager, times(1)).createAndStart(any(), beforeStart());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any());
    }

    @Test
    void aManagedContainerThatStoppedAnsweringIsReplaced() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int firstPort = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", firstPort))));
        CortexSidecarManager manager = manager();
        assertEquals(1, manager.ready().generation());
        fakeCortex.stop(0);
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
        int secondPort = startFakeCortex();
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-2",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", secondPort))));

        // A new generation, so what was handed the first one is handed the replacement too.
        assertEquals(new CortexSidecarManager.Ready("http://127.0.0.1:" + secondPort, 2), manager.ready());
        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", null);
    }

    @Test
    void aStoppedContainerThatCannotBeRemovedIsStillReplacedOnceItsNameIsFree() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        unreadyAnswers.set(1);
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).stopAndRemoveStrict("cortex-1", null);

        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());

        verify(lifecycleManager, times(2)).removeIfExistsStrict(anyString());
        verify(lifecycleManager, times(2)).createAndStart(any(), beforeStart());
    }

    @Test
    void aContainerLeftUnderItsNameFailsTheStartWithDockersReason() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        IllegalStateException inUse = new IllegalStateException("The container is still in use");
        doThrow(inUse).when(lifecycleManager).removeIfExistsStrict(anyString());

        assertSame(inUse, assertThrows(IllegalStateException.class, manager()::ensureReady));
        verify(lifecycleManager, never()).createAndStart(any(), beforeStart());
    }

    @Test
    void aResetWhoseStopFailsNeverServesTheOldContainerAgain() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).stopAndRemoveStrict("cortex-1", null);

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);
        manager.ensureReady();

        verify(lifecycleManager, times(2)).removeIfExistsStrict(anyString());
        verify(lifecycleManager, times(2)).createAndStart(any(), beforeStart());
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
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenThrow(new IllegalStateException("no Docker"))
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
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
        CortexSidecarManager manager = manager();
        manager.ensureReady();

        manager.stopManagedContainers();
        manager.ensureReady();

        verify(lifecycleManager).stopAndRemoveStrict("cortex-1", null);
        verify(lifecycleManager, times(2)).createAndStart(any(), beforeStart());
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
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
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
        return new CortexSidecarManager(containerBuilder, lifecycleManager, containerDetector, config, logShipper);
    }

    /** Memory mode, AMP naming no mode of its own, and named volumes, unless a test says otherwise. */
    private static EmulatorConfig config(EmulatorConfig.ApsServiceConfig aps, EmulatorConfig.StorageConfig storage,
                                         EmulatorConfig.ApsStorageConfig apsStorage) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.ServiceStorageOverrides overrides = mock(EmulatorConfig.ServiceStorageOverrides.class);
        when(config.services()).thenReturn(services);
        when(services.aps()).thenReturn(aps);
        when(config.docker()).thenReturn(docker);
        when(docker.network()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn("memory");
        when(storage.hostPersistentPath()).thenReturn("./data");
        when(storage.services()).thenReturn(overrides);
        when(overrides.aps()).thenReturn(apsStorage);
        when(apsStorage.mode()).thenReturn(Optional.empty());
        return config;
    }

    /** A managed container that becomes ready, answered by the fake Cortex. */
    private void managedContainerStarts() throws IOException {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(aps.cortexImage()).thenReturn("cortex:test");
        int port = startFakeCortex();
        when(containerBuilder.newContainer("cortex:test")).thenReturn(builder);
        when(lifecycleManager.createAndStart(any(), beforeStart())).thenReturn(new ContainerInfo("cortex-1",
                Map.of(CortexSidecarManager.CORTEX_PORT, new EndpointInfo("127.0.0.1", port))));
    }

    @Test
    void inThePersistentModesCortexKeepsItsDataOnAFlociNamedVolume() throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        managedContainerStarts();

        manager().ensureReady();

        verify(lifecycleManager).ensureVolume(eq(VOLUME), anyMap());
        verify(builder).withNamedVolume(VOLUME, "/data");
        verify(builder, never()).withBind(anyString(), anyString());
    }

    @Test
    void inMemoryModeTheContainerKeepsNoVolume() throws IOException {
        managedContainerStarts();

        CortexSidecarManager manager = manager();
        manager.ensureReady();

        assertFalse(manager.keepsData());
        verify(lifecycleManager, never()).ensureVolume(anyString(), anyMap());
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        verify(builder, never()).withBind(anyString(), anyString());
    }

    @Test
    void cortexKeepsDataInTheModeAmpsRecordsAreKeptIn() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        CortexSidecarManager manager = manager();
        for (String mode : List.of("persistent", "hybrid", "wal")) {
            when(storage.mode()).thenReturn(mode);
            assertTrue(manager.keepsData(), mode);
        }
        // AMP's own mode wins over the global one, either way.
        when(apsStorage.mode()).thenReturn(Optional.of("memory"));
        assertFalse(manager.keepsData());
        when(storage.mode()).thenReturn("memory");
        when(apsStorage.mode()).thenReturn(Optional.of("hybrid"));
        assertTrue(manager.keepsData());
    }

    @Test
    void aCortexGivenByUrlIsNotOneFlociKeepsTheDataOf() {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        when(aps.cortexUrl()).thenReturn(Optional.of("http://cortex.internal:9009"));

        assertFalse(manager().keepsData());
        when(aps.cortexUrl()).thenReturn(Optional.of(" "));
        assertTrue(manager().keepsData());
    }

    @Test
    void withAnAbsoluteHostPersistentPathCortexKeepsItsDataUnderIt(@TempDir Path host) throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        when(storage.hostPersistentPath()).thenReturn(host.toString());
        managedContainerStarts();

        manager().ensureReady();

        Path data = host.resolve("aps").resolve("cortex");
        verify(builder).withBind(data.toString(), "/data");
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        assertTrue(Files.isDirectory(data), data::toString);
    }

    @Test
    void aResetRemovesTheVolumeAndAShutdownKeepsIt() throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        managedContainerStarts();
        CortexSidecarManager reset = manager();
        reset.ensureReady();

        reset.stopManagedContainers();

        verify(lifecycleManager).removeVolumeStrict(VOLUME);
        CortexSidecarManager shutdown = manager();
        shutdown.ensureReady();
        shutdown.beginShutdown();
        shutdown.stopManagedContainers();
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(eq("cortex-1"), any());
        verify(lifecycleManager, times(1)).removeVolumeStrict(anyString());
    }

    @Test
    void aVolumeAResetFailedToRemoveIsRemovedBeforeTheNextCortexStartsOnIt() throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        managedContainerStarts();
        CortexSidecarManager manager = manager();
        doThrow(new IllegalStateException("in use")).when(lifecycleManager).removeVolumeStrict(VOLUME);
        assertThrows(IllegalStateException.class, manager::stopManagedContainers);
        doNothing().when(lifecycleManager).removeVolumeStrict(VOLUME);

        manager.ensureReady();

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager, times(2)).removeVolumeStrict(VOLUME);
        order.verify(lifecycleManager).ensureVolume(eq(VOLUME), anyMap());
    }

    @Test
    void aResetWhoseContainerFailsToGoHasTheVolumeRemovedBeforeTheNextCortexStarts() throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        managedContainerStarts();
        CortexSidecarManager manager = manager();
        manager.ensureReady();
        doThrow(new IllegalStateException("stuck")).when(lifecycleManager).stopAndRemoveStrict(eq("cortex-1"), any());

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);
        verify(lifecycleManager, never()).removeVolumeStrict(anyString());
        manager.ensureReady();

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeVolumeStrict(VOLUME);
        order.verify(lifecycleManager).ensureVolume(eq(VOLUME), anyMap());
    }

    @Test
    void aCortexStartsOnAVolumeAResetLeftWhenDockerFailsToRemoveItAgain() throws IOException {
        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        managedContainerStarts();
        CortexSidecarManager manager = manager();
        doThrow(new IllegalStateException("in use")).when(lifecycleManager).removeVolumeStrict(VOLUME);
        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        String url = manager.ensureReady();

        // Nothing stored names what it holds: samples no workspace reaches, and rules the handover deletes.
        assertTrue(url.startsWith("http://127.0.0.1:"), url);
        verify(lifecycleManager, times(2)).removeVolumeStrict(VOLUME);
        verify(builder).withNamedVolume(VOLUME, "/data");
        // Its replacement keeps what the samples written to it since.
        fakeCortex.stop(0);
        when(lifecycleManager.probeContainer("cortex-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
        managedContainerStarts();
        manager.ensureReady();
        verify(lifecycleManager, times(2)).ensureVolume(eq(VOLUME), anyMap());
        verify(lifecycleManager, times(2)).removeVolumeStrict(VOLUME);
    }

    @Test
    void aResetRemovesTheVolumeAnEarlierRunLeftWithoutStartingCortex() {
        when(aps.cortexUrl()).thenReturn(Optional.empty());
        when(apsStorage.mode()).thenReturn(Optional.of("wal"));

        manager().stopManagedContainers();

        // The container a crash left holds the volume, so it goes first.
        verify(lifecycleManager).removeIfExistsStrict("floci-aws-cortex");
        verify(lifecycleManager).removeVolumeStrict(VOLUME);
        verifyNoInteractions(containerBuilder);
    }

    @Test
    void aResetRemovesNoVolumeInMemoryModeNorAHostDirectory(@TempDir Path host) throws IOException {
        managedContainerStarts();
        CortexSidecarManager memory = manager();
        memory.ensureReady();
        memory.stopManagedContainers();

        when(apsStorage.mode()).thenReturn(Optional.of("persistent"));
        when(storage.hostPersistentPath()).thenReturn(host.toString());
        CortexSidecarManager hostPath = manager();
        hostPath.ensureReady();
        hostPath.stopManagedContainers();

        verify(lifecycleManager, never()).removeVolumeStrict(anyString());
        assertTrue(Files.isDirectory(host.resolve("aps").resolve("cortex")));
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
