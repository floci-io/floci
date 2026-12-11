package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A restarted Floci knows no task, since task state is memory-only, so what the previous run's
 * tasks left behind has to go before the scheduler starts their replacements: containers a run
 * without a graceful shutdown left serving, and the load balancer targets and Cloud Map instances
 * that even a graceful one leaves registered.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsServiceRestartLeftoversTest {

    private static final String REGION = "us-east-1";
    private static final String TARGET_GROUP_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/0123456789abcdef";

    @Test
    void pendingPreviousRunVolumesDoNotBlockRunTaskOrServiceTasksAndRetryOnTicks() {
        SharedStorageFactory storage = new SharedStorageFactory();
        persistServiceWithLoadBalancer(storage);
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(true);
        when(manager.removeLeftoverTaskVolumes()).thenReturn(false, false, true);
        when(manager.getExitCodeIfStopped(anyString())).thenReturn(null);
        when(manager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            return new EcsTaskHandle(task.getTaskArn(), Map.of("web", "docker-id"), Map.of());
        });
        EcsService restarted = service(storage, false, manager, mock(EcsLoadBalancerRegistrar.class), null);
        restarted.releasePreviousRunLeftovers();
        String taskArn = restarted.runTask("app-cluster", "web", 1,
                LaunchType.EC2, null, null, null, null, REGION).getFirst().getTaskArn();
        EcsTask task = awaitLastStatus(
                () -> restarted.describeTasks("app-cluster", List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");
        assertEquals("RUNNING", task.getLastStatus());
        restarted.reconcileServices();
        verify(manager, times(2)).startTask(any(), any(), any(), anyString());
        verify(manager).removeLeftoverTaskVolumes();

        restarted.reconcile();
        restarted.reconcile();
        restarted.reconcile();
        verify(manager, times(3)).removeLeftoverTaskVolumes();
        verify(manager).removeLeftoverContainers();
        verify(manager, times(2)).startTask(any(), any(), any(), anyString());
    }

    @Test
    void volumeCleanupWaitsForContainersAndRetriesWithoutAnyTaskLaunch() {
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(false, true);
        when(manager.removeLeftoverTaskVolumes()).thenReturn(false, true);
        when(manager.getExitCodeIfStopped(anyString())).thenReturn(null);
        when(manager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            return new EcsTaskHandle(task.getTaskArn(), Map.of("web", "docker-id"), Map.of());
        });
        EcsService restarted = service(new SharedStorageFactory(), false, manager,
                mock(EcsLoadBalancerRegistrar.class), null);
        restarted.releasePreviousRunLeftovers();
        restarted.reconcile();
        verify(manager, never()).removeLeftoverTaskVolumes();
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName("web");
        definition.setImage("busybox:stable");
        restarted.registerTaskDefinition("web", List.of(definition), NetworkMode.bridge, null, null,
                null, null, List.of(), REGION);
        String taskArn = restarted.runTask(null, "web", 1, LaunchType.EC2, null, null, null, null, REGION)
                .getFirst().getTaskArn();
        awaitLastStatus(() -> restarted.describeTasks(null, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");
        restarted.reconcile();
        restarted.reconcile();
        restarted.reconcile();
        verify(manager, times(2)).removeLeftoverTaskVolumes();
        verify(manager, times(2)).removeLeftoverContainers();
    }

    @Test
    void releasesTheRegistrationsThePreviousRunRecorded() {
        EcsLoadBalancerRegistrar lbRegistrar = mock(EcsLoadBalancerRegistrar.class);
        EcsServiceDiscoveryRegistrar discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);

        service(new SharedStorageFactory(), true, mock(EcsContainerManager.class),
                lbRegistrar, discoveryRegistrar).releasePreviousRunLeftovers();

        verify(lbRegistrar).releaseRecordedTargets();
        verify(discoveryRegistrar).releaseRecordedInstances();
    }

    @Test
    void theSchedulerWaitsUntilThePreviousRunsContainersAreRemoved() {
        SharedStorageFactory storage = new SharedStorageFactory();
        persistServiceWithLoadBalancer(storage);
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.removeLeftoverContainers()).thenReturn(false, false, true);
        EcsService restarted = service(storage, false, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null);

        restarted.releasePreviousRunLeftovers();
        restarted.reconcile();
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());

        restarted.reconcile();
        restarted.reconcile();
        verify(containerManager, times(3)).removeLeftoverContainers();
    }

    @Test
    void theSweepIsNotRetriedWhileNoServiceNeedsATask() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.removeLeftoverContainers()).thenReturn(false);
        EcsService restarted = service(new SharedStorageFactory(), false, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null);

        restarted.releasePreviousRunLeftovers();
        restarted.reconcile();
        restarted.reconcile();

        verify(containerManager).removeLeftoverContainers();
    }

    @Test
    void runTaskRetriesTheSweepAndStartsNothingBesideAPreviousRunsContainers() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.removeLeftoverContainers()).thenReturn(false, false, true);
        EcsService restarted = service(new SharedStorageFactory(), false, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null);
        restarted.createCluster("app-cluster", Map.of(), REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("web");
        container.setImage("nginx:alpine");
        restarted.registerTaskDefinition("web", List.of(container), NetworkMode.bridge, null, null,
                null, null, List.of(), REGION);

        restarted.releasePreviousRunLeftovers();
        String blockedArn = restarted.runTask("app-cluster", "web", 1,
                LaunchType.EC2, null, null, null, null, REGION).getFirst().getTaskArn();
        EcsTask blocked = awaitLastStatus(
                () -> restarted.describeTasks("app-cluster", List.of(blockedArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");

        assertEquals("STOPPED", blocked.getLastStatus());
        assertThat(blocked.getStoppedReason(), containsString("previous run"));
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());

        String taskArn = restarted.runTask("app-cluster", "web", 1, LaunchType.EC2, null, null, null, null, REGION)
                .getFirst().getTaskArn();
        awaitLastStatus(() -> restarted.describeTasks("app-cluster", List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");

        verify(containerManager, times(3)).removeLeftoverContainers();
        verify(containerManager).startTask(any(), any(), any(), anyString());
    }

    @Test
    void dockerModeRemovesTheContainersAPreviousRunLeft() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);

        service(new SharedStorageFactory(), false, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null).releasePreviousRunLeftovers();

        verify(containerManager).removeLeftoverContainers();
    }

    @Test
    void mockModeHasNoContainersToRemove() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);

        service(new SharedStorageFactory(), true, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null).releasePreviousRunLeftovers();

        verify(containerManager, never()).removeLeftoverContainers();
        verify(containerManager, never()).removeLeftoverTaskVolumes();
    }

    @Test
    void aDisabledEcsLeavesThePreviousRunsContainersAlone() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);

        service(new SharedStorageFactory(), false, false, true, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null).releasePreviousRunLeftovers();

        verify(containerManager, never()).removeLeftoverContainers();
        verify(containerManager, never()).removeLeftoverTaskVolumes();
    }

    @Test
    void optingOutLeavesThePreviousRunsContainersButReleasesItsRegistrations() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        EcsLoadBalancerRegistrar lbRegistrar = mock(EcsLoadBalancerRegistrar.class);
        EcsServiceDiscoveryRegistrar discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        EcsService restarted = service(new SharedStorageFactory(), false, false, containerManager,
                lbRegistrar, discoveryRegistrar);
        restarted.createCluster("app-cluster", Map.of(), REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("web");
        container.setImage("nginx:alpine");
        restarted.registerTaskDefinition("web", List.of(container), NetworkMode.bridge, null, null,
                null, null, List.of(), REGION);

        restarted.releasePreviousRunLeftovers();
        String taskArn = restarted.runTask("app-cluster", "web", 1, LaunchType.EC2, null, null, null, null, REGION)
                .getFirst().getTaskArn();
        awaitLastStatus(() -> restarted.describeTasks("app-cluster", List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");

        verify(containerManager, never()).removeLeftoverContainers();
        verify(containerManager, never()).removeLeftoverTaskVolumes();
        verify(containerManager).startTask(any(), any(), any(), anyString());
        verify(lbRegistrar).releaseRecordedTargets();
        verify(discoveryRegistrar).releaseRecordedInstances();
    }

    @Test
    void startupReleasesLeftoversBeforeTheSchedulerRuns() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        EcsService service = service(new SharedStorageFactory(), false, containerManager,
                mock(EcsLoadBalancerRegistrar.class), null);

        service.init();
        try {
            verify(containerManager).removeLeftoverContainers();
            verify(containerManager, never()).startTask(any(), any(), any(), anyString());
        } finally {
            service.stopManagedContainers();
        }
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.1, 32781", "172.19.0.4, 80"})
    void aStartingTaskEvictsTheUnrecordedRegistrationsAtItsAddress(String host, int targetPort) {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.removeLeftoverContainers()).thenReturn(true);
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            Container container = new Container();
            container.setName("web");
            container.setNetworkBindings(List.of(new NetworkBinding("0.0.0.0", 80, 32781, "tcp")));
            task.setContainers(List.of(container));
            task.setPrivateIpAddress("10.0.1.5");
            return new EcsTaskHandle(task.getTaskArn(), Map.of("web", "docker-id"), Map.of());
        });
        when(containerManager.resolveContainerHost(any())).thenReturn(host);
        when(containerManager.resolvePeerAddress(any())).thenReturn(Optional.of("172.19.0.4"));
        when(containerManager.taskVpcId(any(), anyString())).thenReturn("vpc-app");
        EcsLoadBalancerRegistrar lbRegistrar = mock(EcsLoadBalancerRegistrar.class);
        EcsServiceDiscoveryRegistrar discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        when(discoveryRegistrar.cloudMapServiceIds(any())).thenReturn(List.of("srv-alpha"));
        EcsService ecs = service(new SharedStorageFactory(), false, containerManager, lbRegistrar,
                discoveryRegistrar);
        ecs.releasePreviousRunLeftovers();
        ecs.createCluster("app-cluster", Map.of(), REGION);
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName("web");
        definition.setImage("nginx:alpine");
        ecs.registerTaskDefinition("web", List.of(definition), NetworkMode.bridge, null, null,
                null, null, List.of(), REGION);
        EcsLoadBalancer lb = new EcsLoadBalancer();
        lb.setTargetGroupArn(TARGET_GROUP_ARN);
        lb.setContainerName("web");
        lb.setContainerPort(80);
        ecs.createService("app-cluster", "alpha", "web", 0, LaunchType.EC2, List.of(lb), null, REGION);

        // A task of no service at all: any container can take the address a stale entry points at.
        String taskArn = ecs.runTask("app-cluster", "web", 1, LaunchType.EC2, null, null, null, null, REGION)
                .getFirst().getTaskArn();
        EcsTask task = awaitLastStatus(
                () -> ecs.describeTasks("app-cluster", List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING", "STOPPED");

        assertEquals("RUNNING", task.getLastStatus());
        // A target only on the ports the container serves, and never at the VPC-scoped ENI address.
        // The launch evicts them just after it marks the task RUNNING.
        verify(lbRegistrar, timeout(5000)).evictUnrecordedTargets(task, Set.of(TARGET_GROUP_ARN),
                Set.of(new EcsTaskAddress(host, targetPort)), REGION);
        verify(discoveryRegistrar, timeout(5000)).evictUnrecordedInstances(task, Set.of("srv-alpha"),
                Set.of(new EcsTaskAddress("10.0.1.5", null, "vpc-app"), new EcsTaskAddress("172.19.0.4", null)),
                REGION);
    }

    private static void persistServiceWithLoadBalancer(StorageFactory storage) {
        EcsService first = service(storage, true, mock(EcsContainerManager.class),
                mock(EcsLoadBalancerRegistrar.class), null);
        first.createCluster("app-cluster", Map.of(), REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("web");
        container.setImage("nginx:alpine");
        first.registerTaskDefinition("web", List.of(container), NetworkMode.bridge, null, null,
                null, null, List.of(), REGION);
        EcsLoadBalancer lb = new EcsLoadBalancer();
        lb.setTargetGroupArn(TARGET_GROUP_ARN);
        lb.setContainerName("web");
        lb.setContainerPort(80);
        first.createService("app-cluster", "web-svc", "web", 1, LaunchType.EC2, List.of(lb), null, REGION);
    }

    private static EcsService service(StorageFactory storage, boolean mockMode,
                                      EcsContainerManager containerManager,
                                      EcsLoadBalancerRegistrar lbRegistrar,
                                      EcsServiceDiscoveryRegistrar discoveryRegistrar) {
        return service(storage, mockMode, true, containerManager, lbRegistrar, discoveryRegistrar);
    }

    private static EcsService service(StorageFactory storage, boolean mockMode,
                                      boolean reconcileContainersOnStartup,
                                      EcsContainerManager containerManager,
                                      EcsLoadBalancerRegistrar lbRegistrar,
                                      EcsServiceDiscoveryRegistrar discoveryRegistrar) {
        return service(storage, true, mockMode, reconcileContainersOnStartup, containerManager, lbRegistrar,
                discoveryRegistrar);
    }

    private static EcsService service(StorageFactory storage, boolean enabled, boolean mockMode,
                                      boolean reconcileContainersOnStartup,
                                      EcsContainerManager containerManager,
                                      EcsLoadBalancerRegistrar lbRegistrar,
                                      EcsServiceDiscoveryRegistrar discoveryRegistrar) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().enabled()).thenReturn(enabled);
        when(config.services().ecs().mock()).thenReturn(mockMode);
        when(config.services().ecs().reconcileContainersOnStartup()).thenReturn(reconcileContainersOnStartup);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        EcsService service = new EcsService(new RegionResolver(REGION, "000000000000"), containerManager,
                config, lbRegistrar, storage, null, new EcsExecSessionRegistry(), discoveryRegistrar);
        service.initializeStorage();
        return service;
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                    ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }
}
