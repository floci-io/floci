package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.GpuRequestMode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2LifecycleFixtures;
import io.floci.aws.testing.GpuFixtures;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins how RunInstances shares this host's GPUs out in {@code cdi} and {@code device-ids} modes:
 * each instance is given devices no other live instance holds, recorded on the instance so they
 * survive a restart, and freed when it is terminated.
 *
 * <p>Runs a real {@link Ec2Service} over real persistent storage with the container manager mocked,
 * so no daemon or GPU is needed. The mock ends an instance the way the real manager does, by
 * marking it terminated. {@link Ec2GpuDockerIntegrationTest} covers the same rule on a real card.
 */
class Ec2GpuReservationTest {

    private static final String DEVICE_A = "nvidia.com/gpu=GPU-aaaaaaaa";
    private static final String DEVICE_B = "nvidia.com/gpu=GPU-bbbbbbbb";
    private static final String DEVICE_C = "nvidia.com/gpu=GPU-cccccccc";
    private static final String REGION = Ec2LifecycleFixtures.REGION;

    @TempDir
    Path dir;

    private final AtomicReference<String> caller = new AtomicReference<>(Ec2LifecycleFixtures.ACCOUNT);
    private final List<StorageFactory> opened = new ArrayList<>();

    @AfterEach
    void closeStorage() {
        opened.forEach(StorageFactory::shutdownAll);
    }

    @Test
    void twoOneGpuInstancesGetDifferentDevicesAndAThirdIsRefused() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B));

        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
        assertEquals(List.of(DEVICE_B), node.launch("g4dn.xlarge").getGpuDevices());

        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Instance type g4dn.xlarge needs 1 GPU(s) but only 0 of the 2 device(s) allowed by "
                + "floci.services.ec2.gpu.devices are free: other instances hold the rest. Terminate an "
                + "instance that holds one, or add devices to floci.services.ec2.gpu.devices.",
                refused.getMessage());
        // Refused before any instance was stored.
        assertEquals(2, node.instanceCount());
    }

    @Test
    void aCpuInstanceHoldsNoDevice() {
        Node node = new Node(List.of(DEVICE_A));

        assertNull(node.launch("t3.micro").getGpuDevices());
        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void aMultiGpuTypeTakesTheFreeDevicesItNeeds() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B, DEVICE_C));
        node.launch("g4dn.xlarge");

        // g3.8xlarge has two GPUs.
        assertEquals(List.of(DEVICE_B, DEVICE_C), node.launch("g3.8xlarge").getGpuDevices());
    }

    @Test
    void terminatingAnInstanceFreesItsDevices() {
        Node node = new Node(List.of(DEVICE_A));
        Instance first = node.launch("g4dn.xlarge");

        node.service.terminateInstances(REGION, List.of(first.getInstanceId()));

        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void aFailedLaunchFreesItsDevices() {
        Node node = new Node(List.of(DEVICE_A));
        // The container manager ends a launch it cannot complete by marking the instance terminated,
        // and frees its devices once its container is gone.
        AtomicBoolean fail = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (fail.getAndSet(false)) {
                Instance failed = invocation.getArgument(0);
                failed.markTerminated(Instant.now().toEpochMilli());
                failed.setGpuDevices(null);
            }
            return null;
        }).when(node.manager).launch(any(), any(ResolvedAmiImage.class), any(), any(), any(), any(), any(), any());
        node.launch("g4dn.xlarge");

        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void aTerminatedInstanceWhoseContainerIsNotGoneKeepsItsDevicesUntilItIs() {
        Node node = new Node(List.of(DEVICE_A));
        // Docker refused the removal: the instance ends terminated while its container still runs.
        doAnswer(invocation -> {
            invocation.<Instance>getArgument(0).markTerminated(Instant.now().toEpochMilli());
            return null;
        }).when(node.manager).terminate(any(), any());
        Instance first = node.launch("g4dn.xlarge");
        node.service.terminateInstances(REGION, List.of(first.getInstanceId()));

        when(node.manager.releaseGpuDevicesOfLeftover(any())).thenReturn(false);
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());

        Ec2GpuFixtures.leftoverContainerIsRemoved(node.manager);
        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    /** Terminated records are removed after an hour, which must not free devices a container still has. */
    @Test
    void aTerminatedInstanceWhoseContainerIsNotGoneIsKeptPastItsRetentionWithItsDevices() {
        Node node = new Node(List.of(DEVICE_A));
        doAnswer(invocation -> {
            invocation.<Instance>getArgument(0).markTerminated(Instant.now().toEpochMilli());
            return null;
        }).when(node.manager).terminate(any(), any());
        Instance first = node.launch("g4dn.xlarge");
        node.service.terminateInstances(REGION, List.of(first.getInstanceId()));
        Instant pastRetention = Instant.now().plus(Ec2Service.TERMINATED_INSTANCE_RETENTION).plusSeconds(60);

        when(node.manager.releaseGpuDevicesOfLeftover(any())).thenReturn(false);
        node.service.pruneTerminatedInstances(pastRetention);
        assertTrue(node.service.getInstance(REGION, first.getInstanceId()).isPresent());
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());

        Ec2GpuFixtures.leftoverContainerIsRemoved(node.manager);
        node.service.pruneTerminatedInstances(pastRetention);
        assertTrue(node.service.getInstance(REGION, first.getInstanceId()).isEmpty());
        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    /** The terminated record is what holds the devices of a stuck container, so it outlives a restart. */
    @Test
    void aTerminatedInstanceWhoseContainerIsNotGoneKeepsItsDevicesAcrossARestart() {
        Node before = new Node(List.of(DEVICE_A));
        doAnswer(invocation -> {
            invocation.<Instance>getArgument(0).markTerminated(Instant.now().toEpochMilli());
            return null;
        }).when(before.manager).terminate(any(), any());
        Instance stuck = before.launch("g4dn.xlarge");
        before.service.terminateInstances(REGION, List.of(stuck.getInstanceId()));
        before.storage.shutdownAll();

        Node after = new Node(List.of(DEVICE_A));
        when(after.manager.releaseGpuDevicesOfLeftover(any())).thenThrow(new IllegalStateException("daemon gone"));
        assertThrows(IllegalStateException.class, () -> after.launch("g4dn.xlarge"));
        doReturn(false).when(after.manager).releaseGpuDevicesOfLeftover(any());
        AwsException refused = assertThrows(AwsException.class, () -> after.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());

        Ec2GpuFixtures.leftoverContainerIsRemoved(after.manager);
        assertEquals(List.of(DEVICE_A), after.launch("g4dn.xlarge").getGpuDevices());
    }

    /** As AWS fills a launch up to MaxCount while it has capacity, the capacity here being free devices. */
    @Test
    void aLaunchIsGivenAsManyInstancesUpToMaxCountAsThereAreFreeDevices() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B, DEVICE_C));
        node.launch("g4dn.xlarge");

        List<Instance> launched = node.launch("g4dn.xlarge", 1, 3);

        assertEquals(List.of(List.of(DEVICE_B), List.of(DEVICE_C)),
                launched.stream().map(Instance::getGpuDevices).toList());
        assertEquals(3, node.instanceCount());
    }

    @Test
    void aCpuLaunchStillStartsItsMinCountWhateverItsMaxCount() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B));

        assertEquals(1, node.launch("t3.micro", 1, 3).size());
    }

    /** Index 0 and a UUID can be one card, so a list with both gives no instance a device at all. */
    @Test
    void aListNamingOneCardTwoWaysGivesItToNoInstanceRatherThanToTwo() {
        Node node = new Node(List.of("nvidia.com/gpu=0", DEVICE_A));

        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("can be the same card named twice"), refused.getMessage());
        assertEquals(0, node.instanceCount());
    }

    /**
     * An instance stored before Floci recorded devices: its container still has the devices it was
     * created with, running or stopped, and they are read from it rather than guessed.
     */
    @Test
    void anInstanceStoredWithoutItsDevicesIsGivenThoseItsContainerHas() throws Exception {
        Instance running = unrecorded("i-0running", InstanceState.running());
        Instance stopped = unrecorded("i-0stopped", InstanceState.stopped());
        Ec2LifecycleFixtures.seed(Ec2LifecycleFixtures.config(dir, false, true), Ec2LifecycleFixtures.ACCOUNT, running, stopped);
        Node node = new Node(List.of(DEVICE_A, DEVICE_B, DEVICE_C));
        // Not the first of the list, which is what a guess from the list would have said.
        containerHas(node, "i-0running", List.of(DEVICE_B));
        containerHas(node, "i-0stopped", List.of(DEVICE_C));

        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());

        // Recorded where a restart finds them, so the container is asked once.
        assertEquals(List.of(DEVICE_B), node.service.getInstance(REGION, "i-0running").orElseThrow().getGpuDevices());
        assertEquals(DEVICE_C, Ec2LifecycleFixtures.persistedRecord(dir, "ec2-instances.json", "i-0stopped")
                .get("gpuDevices").get(0).asString());
        verify(node.manager, times(1)).gpuDevicesOfContainer(argThat(asked -> "i-0running".equals(
                asked.getInstanceId())));
    }

    @Test
    void noDeviceIsGivenOutWhileAnInstancesContainerCannotSayWhichDevicesItHas() {
        Ec2LifecycleFixtures.seed(Ec2LifecycleFixtures.config(dir, false, true), Ec2LifecycleFixtures.ACCOUNT,
                unrecorded("i-0bycount", InstanceState.running()));
        Node node = new Node(List.of(DEVICE_A, DEVICE_B));
        // Given its GPU by count, so the daemon chose which.
        containerCannotSay(node, "i-0bycount");

        // Both devices look free, and either may be the one it has.
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("Floci cannot tell which of the devices allowed by "
                + "floci.services.ec2.gpu.devices are held by i-0bycount"), refused.getMessage());
        assertTrue(refused.getMessage().endsWith("Terminate i-0bycount to free them."), refused.getMessage());

        assertEquals(1, node.instanceCount());

        // Terminated is not enough while its container is still there to use the card, and
        // neither a restart nor the hourly sweep may forget that.
        doAnswer(invocation -> {
            invocation.<Instance>getArgument(0).markTerminated(Instant.now().toEpochMilli());
            return null;
        }).when(node.manager).terminate(any(), any());
        node.service.terminateInstances(REGION, List.of("i-0bycount"));
        assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        node.storage.shutdownAll();

        Node restarted = new Node(List.of(DEVICE_A, DEVICE_B));
        restarted.service.pruneTerminatedInstances(
                Instant.now().plus(Ec2Service.TERMINATED_INSTANCE_RETENTION).plusSeconds(60));
        AwsException stillRefused = assertThrows(AwsException.class, () -> restarted.launch("g4dn.xlarge"));
        assertTrue(stillRefused.getMessage().contains("are held by i-0bycount"), stillRefused.getMessage());

        Ec2GpuFixtures.leftoverContainerIsRemoved(restarted.manager);
        assertEquals(List.of(DEVICE_A), restarted.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void anInstanceStoredWithoutDevicesWhoseContainerHasNoneHoldsNone() {
        // Launched while the feature was off, or its container is gone.
        Ec2LifecycleFixtures.seed(Ec2LifecycleFixtures.config(dir, false, true), Ec2LifecycleFixtures.ACCOUNT,
                unrecorded("i-0nogpu", InstanceState.running()));
        Node node = new Node(List.of(DEVICE_A));
        containerHas(node, "i-0nogpu", List.of());

        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void aStoppedInstanceKeepsItsDevices() {
        Node node = new Node(List.of(DEVICE_A));
        Instance stopped = node.launch("g4dn.xlarge");
        // Its container, and with it its device request, stays for StartInstances.
        stopped.setState(InstanceState.stopped());

        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
    }

    @Test
    void devicesAreHeldAcrossAccountsAndRegions() {
        Node node = new Node(List.of(DEVICE_A));
        caller.set("111111111111");
        node.launch("g4dn.xlarge");

        caller.set("222222222222");
        AwsException refused = assertThrows(AwsException.class,
                () -> node.service.runInstances("eu-west-1", "ami-amazonlinux2023", "g4dn.xlarge", 1, 1, null,
                        List.of(), null, null, List.of(), null, null));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
    }

    @Test
    void aLaunchOfSeveralGivesEachInstanceItsOwnDevicesOrNone() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B, DEVICE_C));
        node.launch("g4dn.xlarge");

        List<Instance> pair = node.launch("g4dn.xlarge", 2);
        assertEquals(List.of(List.of(DEVICE_B), List.of(DEVICE_C)),
                pair.stream().map(Instance::getGpuDevices).toList());

        node.service.terminateInstances(REGION, List.of(pair.getFirst().getInstanceId()));
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge", 2));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
        assertTrue(refused.getMessage().startsWith("Only 1 of the 2 g4dn.xlarge instances MinCount asks for "
                + "can be given GPUs."), refused.getMessage());
        assertEquals(3, node.instanceCount());
    }

    @Test
    void devicesStayHeldAcrossARestartAndAreFreedByATerminateAfterIt() {
        Node before = new Node(List.of(DEVICE_A));
        Instance held = before.launch("g4dn.xlarge");
        before.storage.shutdownAll();

        Node after = new Node(List.of(DEVICE_A));
        assertEquals(List.of(DEVICE_A), after.service.getInstance(REGION, held.getInstanceId())
                .orElseThrow().getGpuDevices());
        AwsException refused = assertThrows(AwsException.class, () -> after.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());

        after.service.terminateInstances(REGION, List.of(held.getInstanceId()));
        assertEquals(List.of(DEVICE_A), after.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void concurrentLaunchesNeverShareADevice() throws Exception {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B));
        int launches = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(launches);
        try {
            List<Future<Optional<String>>> results = new ArrayList<>();
            for (int i = 0; i < launches; i++) {
                Callable<Optional<String>> launch = () -> {
                    start.await();
                    try {
                        return Optional.of(node.launch("g4dn.xlarge").getGpuDevices().getFirst());
                    } catch (AwsException expected) {
                        // The launches that find no free device; what matters is the ones that did not.
                        return Optional.empty();
                    }
                };
                results.add(pool.submit(launch));
            }
            start.countDown();
            List<String> given = new ArrayList<>();
            for (Future<Optional<String>> result : results) {
                result.get().ifPresent(given::add);
            }

            assertEquals(Set.of(DEVICE_A, DEVICE_B), new HashSet<>(given));
            assertEquals(2, given.size());
        } finally {
            pool.shutdownNow();
        }
    }

    /** A GPU instance as stored before Floci recorded the devices it gives out. */
    private static Instance unrecorded(String id, InstanceState state) {
        Instance instance = Ec2LifecycleFixtures.instance(id, state, "container-of-" + id);
        instance.setInstanceType("g4dn.xlarge");
        return instance;
    }

    /** What the daemon says the instance's container was created with. */
    private static void containerHas(Node node, String instanceId, List<String> devices) {
        when(node.manager.gpuDevicesOfContainer(argThat(asked -> asked != null
                && instanceId.equals(asked.getInstanceId())))).thenReturn(Optional.of(devices));
    }

    /** The container was given its GPUs by count, or the daemon cannot be asked. */
    private static void containerCannotSay(Node node, String instanceId) {
        when(node.manager.gpuDevicesOfContainer(argThat(asked -> asked != null
                && instanceId.equals(asked.getInstanceId())))).thenReturn(Optional.empty());
    }

    /** One Floci process over the shared directory, with GPUs on in {@code cdi} mode. */
    private final class Node {
        final Ec2ContainerManager manager = mock(Ec2ContainerManager.class);
        final StorageFactory storage;
        final Ec2Service service;

        @SuppressWarnings("unchecked")
        Node(List<String> devices) {
            EmulatorConfig config = Ec2LifecycleFixtures.config(dir, false, true);
            EmulatorConfig.GpuConfig gpu = GpuFixtures.gpu(GpuRequestMode.CDI, devices);
            when(config.services().ec2().gpu()).thenReturn(gpu);

            when(manager.isDockerAvailable()).thenReturn(true);
            Ec2GpuFixtures.terminateFreesGpuDevices(manager);
            AmiImageResolver images = mock(AmiImageResolver.class);
            when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));

            RequestContext requestContext = mock(RequestContext.class);
            when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
            // Qualified: the EC2 model's Instance is imported.
            jakarta.enterprise.inject.Instance<RequestContext> contextInstance =
                    mock(jakarta.enterprise.inject.Instance.class);
            when(contextInstance.get()).thenReturn(requestContext);

            storage = StorageFactories.open(config, "persistent");
            opened.add(storage);
            service = new Ec2Service(config, manager, mock(Ec2PortForwardManager.class), images,
                    new Ec2ImageCatalog(), new Ec2InstanceTypeCatalog(), storage, contextInstance);
        }

        Instance launch(String instanceType) {
            return launch(instanceType, 1).getFirst();
        }

        List<Instance> launch(String instanceType, int count) {
            return launch(instanceType, count, count);
        }

        List<Instance> launch(String instanceType, int minCount, int maxCount) {
            return service.runInstances(REGION, "ami-amazonlinux2023", instanceType, minCount, maxCount, null,
                    List.of(), null, null, List.of(), null, null).getInstances();
        }

        int instanceCount() {
            return service.describeInstances(REGION, List.of(), Map.of()).stream()
                    .mapToInt(reservation -> reservation.getInstances().size()).sum();
        }
    }
}
