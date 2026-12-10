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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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

        when(node.manager.releaseGpuDevicesOfLeftover(any())).thenReturn(true);
        assertEquals(List.of(DEVICE_A), node.launch("g4dn.xlarge").getGpuDevices());
    }

    @Test
    void aLiveGpuInstanceWithNoRecordedDevicesHoldsTheFirstAllowedOnes() {
        Node node = new Node(List.of(DEVICE_A, DEVICE_B));
        // As stored before Floci recorded devices, when every launch took the first allowed ones.
        Instance unrecorded = node.launch("g4dn.xlarge");
        node.service.getInstance(REGION, unrecorded.getInstanceId()).orElseThrow().setGpuDevices(null);
        assertNull(node.service.getInstance(REGION, unrecorded.getInstanceId()).orElseThrow().getGpuDevices());

        assertEquals(List.of(DEVICE_B), node.launch("g4dn.xlarge").getGpuDevices());
        AwsException refused = assertThrows(AwsException.class, () -> node.launch("g4dn.xlarge"));
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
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

    /** One Floci process over the shared directory, with GPUs on in {@code cdi} mode. */
    private final class Node {
        final Ec2ContainerManager manager = mock(Ec2ContainerManager.class);
        final StorageFactory storage;
        final Ec2Service service;

        @SuppressWarnings("unchecked")
        Node(List<String> devices) {
            EmulatorConfig config = Ec2LifecycleFixtures.config(dir, false, true);
            EmulatorConfig.GpuConfig gpu = mock(EmulatorConfig.GpuConfig.class);
            when(gpu.enabled()).thenReturn(true);
            when(gpu.mode()).thenReturn(GpuRequestMode.CDI);
            when(gpu.devices()).thenReturn(Optional.of(devices));
            when(config.services().ec2().gpu()).thenReturn(gpu);

            when(manager.isDockerAvailable()).thenReturn(true);
            // As the real manager does when the container is removed: the devices are freed with it.
            doAnswer(invocation -> {
                Instance terminated = invocation.getArgument(0);
                terminated.setGpuDevices(null);
                terminated.markTerminated(Instant.now().toEpochMilli());
                return null;
            }).when(manager).terminate(any(), any());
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
            return service.runInstances(REGION, "ami-amazonlinux2023", instanceType, count, count, null,
                    List.of(), null, null, List.of(), null, null).getInstances();
        }

        int instanceCount() {
            return service.describeInstances(REGION, List.of(), Map.of()).stream()
                    .mapToInt(reservation -> reservation.getInstances().size()).sum();
        }
    }
}
