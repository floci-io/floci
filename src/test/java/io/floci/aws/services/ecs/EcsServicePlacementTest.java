package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Placement, capacity and failure behavior of EC2 tasks launched on a cluster's container instances. */
class EcsServicePlacementTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Test
    void concurrentRunTasksReserveTheLastSlotOnce() throws Exception {
        EcsContainerManager manager = mock(EcsContainerManager.class);
        doAnswer(invocation -> {
            Thread.sleep(100);
            return null;
        }).when(manager).attachTaskNetwork(any(), any(), anyString());
        EcsService service = EcsServiceFixtures.builder().containerManager(manager).build();
        service.createCluster("race", REGION);
        ContainerInstance instance = service.registerContainerInstance("race", null,
                List.of(new Attribute("ecs.cpu-architecture", "arm64", null, null)), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "race-race", null, null);
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            Future<EcsService.LaunchResult> first = callers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.runTaskWithFailures(ec2Request("race", "race-race"), REGION);
            });
            Future<EcsService.LaunchResult> second = callers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.runTaskWithFailures(ec2Request("race", "race-race"), REGION);
            });
            EcsService.LaunchResult firstResult = first.get(8, TimeUnit.SECONDS);
            EcsService.LaunchResult secondResult = second.get(8, TimeUnit.SECONDS);

            List<EcsService.LaunchResult> results = List.of(firstResult, secondResult);
            int placed = results.stream().mapToInt(result -> result.tasks().size()).sum();
            int failed = results.stream().mapToInt(result -> result.failures().size()).sum();
            assertEquals(1, placed);
            assertEquals(1, failed);
            String reason = results.stream().flatMap(result -> result.failures().stream())
                    .findFirst().orElseThrow().reason();
            assertEquals("RESOURCE:CPU", reason);
            assertEquals(0, resource(service.remainingResources(instance), "CPU"));
            assertEquals(0, resource(service.remainingResources(instance), "MEMORY"));
        }
    }

    @Test
    void startTaskValidatesCapacityOnTheNamedInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("start-fit", REGION);
        ContainerInstance instance = service.registerContainerInstance("start-fit", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "start-fit-app", null, null);

        List<EcsTask> first = service.startTask("start-fit", List.of(instance.getContainerInstanceArn()),
                "start-fit-app", "workers", null, REGION);
        assertEquals(1, first.size());
        assertEquals(instance.getContainerInstanceArn(), first.getFirst().getContainerInstanceArn());

        RunTaskRequest second = new RunTaskRequest();
        second.setCluster("start-fit");
        second.setTaskDefinition("start-fit-app");
        second.setGroup("workers");
        second.setContainerInstances(List.of(instance.getContainerInstanceArn()));
        EcsService.LaunchResult result = service.startTaskWithFailures(second, REGION);

        assertTrue(result.tasks().isEmpty());
        assertEquals(1, result.failures().size());
        assertEquals(instance.getContainerInstanceArn(), result.failures().getFirst().arn());
        assertEquals("RESOURCE:CPU", result.failures().getFirst().reason());
        assertEquals(1, service.listTasks("start-fit", null, null, null, REGION).size());
    }

    @Test
    void serviceLaunchStopsAtTheInstanceCapacity() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("service-fit", REGION);
        ContainerInstance instance = service.registerContainerInstance("service-fit", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "service-fit-app", null, null);
        service.createService("service-fit", "web", "service-fit-app", 2, LaunchType.EC2, List.of(), null, REGION);

        service.reconcileServices();
        service.reconcileServices();

        assertEquals(1, service.runningTaskCountForInstance("service-fit",
                instance.getContainerInstanceArn(), REGION));
        assertEquals(1, service.listTasks("service-fit", null, null, null, REGION).size());
        assertEquals(0, resource(service.remainingResources(instance), "CPU"));
        assertEquals(0, resource(service.remainingResources(instance), "MEMORY"));
    }

    @Test
    void anInstanceMissingARequiredCapabilityIsNotPlaced() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("attribute-check", REGION);
        ContainerInstance instance = service.registerContainerInstance("attribute-check", null,
                List.of(new Attribute("ecs.cpu-architecture", "arm64", null, null)), REGION);
        registerTaskDef(service, "attribute-check-app", null, null);
        instance.getAttributes().removeIf(attribute ->
                "com.amazonaws.ecs.capability.docker-remote-api.1.18".equals(attribute.name()));

        EcsService.LaunchResult result = service.runTaskWithFailures(
                ec2Request("attribute-check", "attribute-check-app"), REGION);

        assertTrue(result.tasks().isEmpty());
        assertEquals("ATTRIBUTE", result.failures().getFirst().reason());
        assertEquals(instance.getContainerInstanceArn(), result.failures().getFirst().arn());
    }

    @Test
    void taskSizeUnitsReserveTheDocumentedAmounts() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("units", REGION);
        ContainerInstance instance = service.registerContainerInstance("units", null, List.of(), REGION);
        registerResources(instance, 1024, 1024);
        registerTaskDef(service, "units-app", "1 vCPU", "1 GB");

        EcsService.LaunchResult result = service.runTaskWithFailures(ec2Request("units", "units-app"), REGION);

        assertEquals(1, result.tasks().size());
        assertEquals(1024, result.tasks().getFirst().getReservedCpu());
        assertEquals(1024, result.tasks().getFirst().getReservedMemory());
        assertEquals(0, resource(service.remainingResources(instance), "CPU"));
        assertEquals(0, resource(service.remainingResources(instance), "MEMORY"));

        service.createCluster("units-small", REGION);
        ContainerInstance small = service.registerContainerInstance("units-small", null, List.of(), REGION);
        registerResources(small, 512, 512);
        registerTaskDef(service, "units-small-app", "1 vCPU", "1 GB");
        EcsService.LaunchResult refused = service.runTaskWithFailures(
                ec2Request("units-small", "units-small-app"), REGION);

        assertTrue(refused.tasks().isEmpty());
        assertEquals("RESOURCE:CPU", refused.failures().getFirst().reason());
    }

    @Test
    void aTaskSetupFailureReleasesItsReservation() {
        EcsContainerManager manager = mock(EcsContainerManager.class);
        doThrow(new AwsException("InvalidParameterException", "subnet not found", 400))
                .when(manager).attachTaskNetwork(any(), any(), anyString());
        EcsService service = EcsServiceFixtures.builder().containerManager(manager).build();
        service.createCluster("rollback", REGION);
        ContainerInstance instance = service.registerContainerInstance("rollback", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "rollback-app", null, null);

        assertThrows(AwsException.class, () -> service.runTaskWithFailures(
                ec2Request("rollback", "rollback-app"), REGION));
        assertEquals(0, service.listTasks("rollback", null, null, null, REGION).size());
        assertEquals(64, resource(service.remainingResources(instance), "CPU"));
        assertEquals(128, resource(service.remainingResources(instance), "MEMORY"));

        doNothing().when(manager).attachTaskNetwork(any(), any(), anyString());
        EcsService.LaunchResult result = service.runTaskWithFailures(
                ec2Request("rollback", "rollback-app"), REGION);

        assertEquals(1, result.tasks().size());
        assertEquals(instance.getContainerInstanceArn(), result.tasks().getFirst().getContainerInstanceArn());
    }

    @Test
    void pendingCountUsesLastStatusAndDistinctInstanceIgnoresStoppedDesiredTasks() {
        ExecutorService heldLauncher = mock(ExecutorService.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        EcsService service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class),
                config, mock(EcsLoadBalancerRegistrar.class), new InMemoryStorageFactory(ACCOUNT), null,
                new EcsExecSessionRegistry(), null, null, Clock.systemUTC(), heldLauncher,
                mock(ExecutorService.class));
        service.initializeStorage();
        service.createCluster("pending-count", REGION);
        ContainerInstance instance = service.registerContainerInstance("pending-count", null, List.of(), REGION);
        registerResources(instance, 128, 256);
        registerTaskDef(service, "pending-count-app", null, null);
        RunTaskRequest request = ec2Request("pending-count", "pending-count-app");
        request.setPlacementConstraints(List.of(Map.of("type", "distinctInstance")));

        EcsTask waiting = service.runTaskWithFailures(request, REGION).tasks().getFirst();
        ObjectNode described = new EcsResponseWriter(service, JacksonConfig.jsonMapper())
                .containerInstanceNode(instance, "pending-count", REGION, false, false);
        assertEquals("PENDING", waiting.getLastStatus());
        assertEquals(1, described.get("runningTasksCount").asLong());
        assertEquals(1, described.get("pendingTasksCount").asLong());

        service.stopTask("pending-count", waiting.getTaskArn(), "review", REGION);
        EcsService.LaunchResult replacement = service.runTaskWithFailures(request, REGION);

        assertEquals(1, replacement.tasks().size());
        assertEquals(instance.getContainerInstanceArn(), replacement.tasks().getFirst().getContainerInstanceArn());
    }

    @Test
    void runTaskOnAClusterWithNoRegisteredInstancesStaysHostless() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("empty-cluster", REGION);
        registerTaskDef(service, "empty-cluster-app", null, null);

        EcsService.LaunchResult result = service.runTaskWithFailures(
                ec2Request("empty-cluster", "empty-cluster-app"), REGION);

        assertEquals(1, result.tasks().size());
        assertNull(result.tasks().getFirst().getContainerInstanceArn());
        assertTrue(result.failures().isEmpty());
    }

    @Test
    void deregisteringTheReservedInstanceDuringSetupFailsTheLaunchAndKeepsItsCapacity() throws Exception {
        CountDownLatch reserved = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        EcsContainerManager manager = mock(EcsContainerManager.class);
        doAnswer(invocation -> {
            reserved.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            return null;
        }).when(manager).attachTaskNetwork(any(), any(), anyString());
        EcsService service = EcsServiceFixtures.builder().containerManager(manager).build();
        service.createCluster("invalidate-deregister", REGION);
        ContainerInstance instance = service.registerContainerInstance("invalidate-deregister", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "invalidate-deregister-app", null, null);

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<EcsService.LaunchResult> pending = callers.submit(() -> service.runTaskWithFailures(
                    ec2Request("invalidate-deregister", "invalidate-deregister-app"), REGION));
            assertTrue(reserved.await(5, TimeUnit.SECONDS));
            service.deregisterContainerInstance("invalidate-deregister",
                    instance.getContainerInstanceArn(), false, REGION);
            resume.countDown();
            EcsService.LaunchResult result = pending.get(5, TimeUnit.SECONDS);

            assertTrue(result.tasks().isEmpty());
            assertEquals(1, result.failures().size());
            assertEquals(instance.getContainerInstanceArn(), result.failures().getFirst().arn());
            assertEquals("AGENT", result.failures().getFirst().reason());
        }
        assertEquals(0, service.listTasks("invalidate-deregister", null, null, null, REGION).size());
        verify(manager).releaseTaskNetwork(any(EcsTask.class), eq(REGION));

        ContainerInstance reRegistered = reRegister(service, "invalidate-deregister", instance, 64, 128);
        EcsService.LaunchResult retried = service.runTaskWithFailures(
                ec2Request("invalidate-deregister", "invalidate-deregister-app"), REGION);
        assertEquals(1, retried.tasks().size());
        assertEquals(reRegistered.getContainerInstanceArn(), retried.tasks().getFirst().getContainerInstanceArn());
    }

    @Test
    void deletingTheReservedClusterDuringSetupFailsTheLaunchAndKeepsItsCapacity() throws Exception {
        CountDownLatch reserved = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        EcsContainerManager manager = mock(EcsContainerManager.class);
        doAnswer(invocation -> {
            reserved.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            return null;
        }).when(manager).attachTaskNetwork(any(), any(), anyString());
        EcsService service = EcsServiceFixtures.builder().containerManager(manager).build();
        service.createCluster("invalidate-delete", REGION);
        ContainerInstance instance = service.registerContainerInstance("invalidate-delete", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "invalidate-delete-app", null, null);

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<EcsService.LaunchResult> pending = callers.submit(() -> service.runTaskWithFailures(
                    ec2Request("invalidate-delete", "invalidate-delete-app"), REGION));
            assertTrue(reserved.await(5, TimeUnit.SECONDS));
            service.deregisterContainerInstance("invalidate-delete",
                    instance.getContainerInstanceArn(), false, REGION);
            service.deleteCluster("invalidate-delete", REGION);
            resume.countDown();
            EcsService.LaunchResult result = pending.get(5, TimeUnit.SECONDS);

            assertTrue(result.tasks().isEmpty());
            assertEquals(1, result.failures().size());
            assertEquals("AGENT", result.failures().getFirst().reason());
        }
        service.createCluster("invalidate-delete", REGION);
        ContainerInstance reRegistered = reRegister(service, "invalidate-delete", instance, 64, 128);
        EcsService.LaunchResult retried = service.runTaskWithFailures(
                ec2Request("invalidate-delete", "invalidate-delete-app"), REGION);
        assertEquals(1, retried.tasks().size());
        assertEquals(reRegistered.getContainerInstanceArn(), retried.tasks().getFirst().getContainerInstanceArn());
    }

    @Test
    void startTaskKeepsPlacedTasksAndReportsEachMissingInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("start-mixed", REGION);
        ContainerInstance instance = service.registerContainerInstance("start-mixed", null, List.of(), REGION);
        registerResources(instance, 64, 128);
        registerTaskDef(service, "start-mixed-app", null, null);
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster("start-mixed");
        request.setTaskDefinition("start-mixed-app");
        request.setContainerInstances(List.of(instance.getContainerInstanceArn(), "no-such-instance"));

        EcsService.LaunchResult result = service.startTaskWithFailures(request, REGION);

        assertEquals(1, result.tasks().size());
        assertEquals(instance.getContainerInstanceArn(), result.tasks().getFirst().getContainerInstanceArn());
        assertEquals(1, result.failures().size());
        assertEquals("MISSING", result.failures().getFirst().reason());
        assertEquals(1, service.listTasks("start-mixed", null, null, null, REGION).size());
    }

    @Test
    void runTaskAppliesPlacementConstraintsAndServiceLaunchIgnoresThem() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("constraint-scope", REGION);
        ContainerInstance instance = service.registerContainerInstance("constraint-scope", null,
                List.of(new Attribute("ecs.cpu-architecture", "arm64", null, null)), REGION);
        registerResources(instance, 128, 256);
        Map<String, Object> mismatchingConstraint = Map.of(
                "type", "memberOf", "expression", "attribute:ecs.cpu-architecture == x86_64");
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        container.setCpu(64);
        container.setMemoryReservation(128);
        RegisterTaskDefinitionRequest definition = new RegisterTaskDefinitionRequest();
        definition.setFamily("constraint-scope-app");
        definition.setContainerDefinitions(List.of(container));
        definition.setNetworkMode(NetworkMode.bridge);
        definition.setRequiresCompatibilities(List.of("EC2"));
        definition.setUnparsed(Map.of("placementConstraints", List.of(mismatchingConstraint)));
        service.registerTaskDefinition(definition, REGION);

        EcsService.LaunchResult runTask = service.runTaskWithFailures(
                ec2Request("constraint-scope", "constraint-scope-app"), REGION);
        assertTrue(runTask.tasks().isEmpty());
        assertEquals("ATTRIBUTE", runTask.failures().getFirst().reason());
        assertEquals("memberOf constraint unsatisfied", runTask.failures().getFirst().detail());

        CreateServiceRequest serviceRequest = new CreateServiceRequest();
        serviceRequest.setCluster("constraint-scope");
        serviceRequest.setServiceName("web");
        serviceRequest.setTaskDefinition("constraint-scope-app");
        serviceRequest.setDesiredCount(1);
        serviceRequest.setLaunchType(LaunchType.EC2);
        serviceRequest.setUnparsed(Map.of("placementConstraints", List.of(mismatchingConstraint)));
        service.createService(serviceRequest, REGION);
        service.reconcileServices();

        List<String> tasks = service.listTasks("constraint-scope", null, null, null, REGION);
        assertEquals(1, tasks.size());
        assertEquals(instance.getContainerInstanceArn(), service.describeTasks("constraint-scope", tasks, REGION)
                .getFirst().getContainerInstanceArn());
    }

    private static ContainerInstance reRegister(EcsService service, String cluster, ContainerInstance instance,
                                                int cpu, int memory) {
        RegisterContainerInstanceRequest request = new RegisterContainerInstanceRequest();
        request.setCluster(cluster);
        request.setContainerInstanceArn(instance.getContainerInstanceArn());
        request.setTotalResources(List.of(
                Map.of("name", "CPU", "type", "INTEGER", "integerValue", cpu),
                Map.of("name", "MEMORY", "type", "INTEGER", "integerValue", memory)));
        return service.registerContainerInstance(request, REGION);
    }

    private static RunTaskRequest ec2Request(String cluster, String taskDefinition) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(cluster);
        request.setTaskDefinition(taskDefinition);
        request.setLaunchType(LaunchType.EC2);
        request.setCount(1);
        return request;
    }

    private static void registerTaskDef(EcsService service, String family, String cpu, String memory) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        if (cpu == null) {
            container.setCpu(64);
        }
        if (memory == null) {
            container.setMemoryReservation(128);
        }
        service.registerTaskDefinition(family, List.of(container), null, cpu, memory, null, null,
                List.of("EC2"), REGION);
    }

    private static void registerResources(ContainerInstance instance, int cpu, int memory) {
        List<Map<String, Object>> resources = List.of(
                Map.of("name", "CPU", "type", "INTEGER", "integerValue", cpu),
                Map.of("name", "MEMORY", "type", "INTEGER", "integerValue", memory));
        instance.setRegisteredResources(resources);
        instance.setRemainingResources(resources);
    }

    private static long resource(List<Map<String, Object>> resources, String name) {
        return resources.stream()
                .filter(resource -> name.equals(resource.get("name")))
                .map(resource -> ((Number) resource.get("integerValue")).longValue())
                .findFirst()
                .orElseThrow();
    }
}
