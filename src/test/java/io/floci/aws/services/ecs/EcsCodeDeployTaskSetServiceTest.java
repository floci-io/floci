package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.ecs.model.TaskStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The tasks of a task set that CodeDeploy creates for a {@code CODE_DEPLOY} service: they run beside the
 * primary task set's, the service's own reconciliation leaves them alone until the task set is primary,
 * and they go once it is deleted. Reconciliation is driven by hand, as these services run without CDI.
 */
class EcsCodeDeployTaskSetServiceTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "bg-cluster";
    private static final String SERVICE = "bg-service";
    private static final String BLUE_TARGET_GROUP =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/blue/1";
    private static final String GREEN_TARGET_GROUP =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/green/2";

    private final List<EcsService> created = new ArrayList<>();

    @AfterEach
    void stopReconcilers() {
        created.forEach(EcsService::stopManagedContainers);
    }

    @Test
    void aReplacementTaskSetRunsItsTasksBesideThePrimaryOnesAndTheServiceLeavesThemAlone() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        TaskDefinition blue = startPrimaryTaskSet(service, 2);
        TaskDefinition green = registerTaskDef(service, "app:2");

        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);
        TaskSet started = service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);
        service.reconcile();

        assertEquals(2, started.getRunningCount());
        assertEquals(2, started.getComputedDesiredCount());
        assertEquals("STEADY_STATE", started.getStabilityStatus());
        assertEquals(2, tasksOf(service, blue).size());
        assertEquals(2, tasksOf(service, green).size());
    }

    @Test
    void thePrimaryTaskSetsTasksStopOnceTheReplacementTaskSetIsPrimary() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        TaskDefinition blue = startPrimaryTaskSet(service, 2);
        TaskDefinition green = registerTaskDef(service, "app:2");
        TaskSet primary = primaryTaskSet(service);
        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);
        service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);

        service.updateServicePrimaryTaskSet(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);
        service.deleteTaskSet(CLUSTER, SERVICE, primary.getTaskSetArn(), true, REGION);
        settle(service, () -> runningTasks(service).size() == 2);

        assertEquals(2, tasksOf(service, green).size());
        assertTrue(tasksOf(service, blue).isEmpty());
        EcsServiceModel described = service.describeServices(CLUSTER, List.of(SERVICE), REGION).getFirst();
        assertEquals(green.getTaskDefinitionArn(), described.getTaskDefinition());
        assertEquals(replacement.getId(), primaryTaskSet(service).getId());
    }

    @Test
    void aDeletedReplacementTaskSetsTasksStopAndThePrimaryOnesStay() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        TaskDefinition blue = startPrimaryTaskSet(service, 2);
        TaskDefinition green = registerTaskDef(service, "app:2");
        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);
        service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);

        service.deleteTaskSet(CLUSTER, SERVICE, replacement.getTaskSetArn(), true, REGION);
        settle(service, () -> runningTasks(service).size() == 2);

        assertEquals(2, tasksOf(service, blue).size());
        assertTrue(tasksOf(service, green).isEmpty());
    }

    @Test
    void aReplacementTaskSetThatLostATaskNoLongerRunsItsTasks() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        startPrimaryTaskSet(service, 2);
        TaskDefinition green = registerTaskDef(service, "app:2");
        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);
        service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);
        assertTrue(service.taskSetRunsItsTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION));

        service.stopTask(CLUSTER, tasksOf(service, green).getFirst().getTaskArn(), "essential container exited",
                REGION);
        settle(service, () -> tasksOf(service, green).size() == 1);

        assertFalse(service.taskSetRunsItsTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION));
    }

    @Test
    void aReplacementTaskSetInheritsTheServicesLaunchType() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        startPrimaryTaskSet(service, 1);
        TaskDefinition green = registerTaskDef(service, "app:2");

        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);

        assertEquals(LaunchType.FARGATE, replacement.getLaunchType());
    }

    @Test
    void aTaskSetOfAnExternalServiceStartsNoTask() {
        EcsService service = track(EcsServiceFixtures.mockModeService());
        service.createCluster(CLUSTER, REGION);
        TaskDefinition definition = registerTaskDef(service, "app:1");
        service.createService(CLUSTER, SERVICE, definition.getTaskDefinitionArn(), 2, LaunchType.FARGATE,
                List.of(), null, null, null, "EXTERNAL", null, REGION);
        TaskSet taskSet = service.createTaskSet(replacementRequest(definition, List.of()), REGION);

        TaskSet started = service.startTaskSetTasks(CLUSTER, SERVICE, taskSet.getTaskSetArn(), REGION);

        assertEquals("STEADY_STATE", started.getStabilityStatus());
        assertTrue(runningTasks(service).isEmpty());
    }

    @Test
    void aTaskSetWhoseTasksNeverStartFailsTheStart() {
        EcsContainerManager containerManager = dockerContainerManager();
        EcsService service = track(EcsServiceFixtures.builder().containerManager(containerManager)
                .dockerMode().build());
        TaskDefinition blue = startPrimaryTaskSet(service, 1);
        TaskDefinition green = registerTaskDef(service, "app:2");
        TaskSet replacement = service.createTaskSet(replacementRequest(green, List.of()), REGION);
        doThrow(new IllegalStateException("no capacity")).when(containerManager)
                .startTask(any(), any(), any(), anyString());

        assertThrows(AwsException.class, () ->
                service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION));

        assertEquals(1, tasksOf(service, blue).size());
    }

    @Test
    void aReplacementTaskSetsTasksRegisterInItsOwnTargetGroup() {
        EcsLoadBalancerRegistrar registrar = mock(EcsLoadBalancerRegistrar.class);
        Map<String, String> registered = new ConcurrentHashMap<>();
        doAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            List<EcsLoadBalancer> loadBalancers = invocation.getArgument(1);
            registered.put(task.getTaskArn(), loadBalancers.getFirst().getTargetGroupArn());
            return null;
        }).when(registrar).registerTask(any(EcsTask.class), anyList(), any(), anyString());
        EcsService service = track(EcsServiceFixtures.builder().containerManager(dockerContainerManager())
                .loadBalancerRegistrar(registrar).dockerMode().build());
        TaskDefinition blue = startPrimaryTaskSet(service, 2);
        TaskDefinition green = registerTaskDef(service, "app:2");

        TaskSet replacement = service.createTaskSet(
                replacementRequest(green, List.of(loadBalancer(GREEN_TARGET_GROUP))), REGION);
        service.startTaskSetTasks(CLUSTER, SERVICE, replacement.getTaskSetArn(), REGION);

        assertThat(targetGroupsOf(registered, tasksOf(service, blue)), everyItem(equalTo(BLUE_TARGET_GROUP)));
        assertThat(targetGroupsOf(registered, tasksOf(service, green)), everyItem(equalTo(GREEN_TARGET_GROUP)));
        assertEquals(4, registered.size());
    }

    private TaskDefinition startPrimaryTaskSet(EcsService service, int desiredCount) {
        service.createCluster(CLUSTER, REGION);
        TaskDefinition definition = registerTaskDef(service, "app:1");
        service.createService(CLUSTER, SERVICE, definition.getTaskDefinitionArn(), desiredCount, LaunchType.FARGATE,
                List.of(loadBalancer(BLUE_TARGET_GROUP)), null, null, null, "CODE_DEPLOY", null, REGION);
        service.reconcile();
        assertEquals(desiredCount, runningTasks(service).size());
        return definition;
    }

    private static CreateTaskSetRequest replacementRequest(TaskDefinition definition,
                                                            List<EcsLoadBalancer> loadBalancers) {
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(CLUSTER);
        request.setService(SERVICE);
        request.setTaskDefinition(definition.getTaskDefinitionArn());
        request.setScaleValue(100.0);
        request.setStartedBy("CODE_DEPLOY");
        request.setLoadBalancers(loadBalancers);
        return request;
    }

    private static EcsLoadBalancer loadBalancer(String targetGroupArn) {
        EcsLoadBalancer loadBalancer = new EcsLoadBalancer();
        loadBalancer.setTargetGroupArn(targetGroupArn);
        loadBalancer.setContainerName("app");
        loadBalancer.setContainerPort(80);
        return loadBalancer;
    }

    private static TaskSet primaryTaskSet(EcsService service) {
        return service.describeTaskSets(CLUSTER, SERVICE, null, REGION).stream()
                .filter(taskSet -> "PRIMARY".equals(taskSet.getStatus()))
                .findFirst()
                .orElseThrow();
    }

    private static void settle(EcsService service, BooleanSupplier done) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            service.reconcile();
            LockSupport.parkNanos(50_000_000L);
        }
        assertTrue(done.getAsBoolean(), "the service's tasks did not settle");
    }

    private static List<String> targetGroupsOf(Map<String, String> registered, List<EcsTask> tasks) {
        return tasks.stream().map(task -> registered.get(task.getTaskArn())).toList();
    }

    private static EcsContainerManager dockerContainerManager() {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.getExitCodeIfStopped(anyString())).thenReturn(null);
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            return new EcsTaskHandle(task.getTaskArn(), Map.of("app", "docker-" + task.getTaskArn().hashCode()),
                    Map.of());
        });
        return containerManager;
    }

    private EcsService track(EcsService service) {
        created.add(service);
        return service;
    }

    private static TaskDefinition registerTaskDef(EcsService service, String image) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage(image);
        container.setEssential(true);
        return service.registerTaskDefinition("app", List.of(container), null, null, null,
                null, null, List.of(), REGION);
    }

    private static List<EcsTask> runningTasks(EcsService service) {
        return service.describeTasks(null, service.listTasks(null, null, null, null, REGION), REGION).stream()
                .filter(task -> TaskStatus.RUNNING.name().equals(task.getLastStatus()))
                .toList();
    }

    private static List<EcsTask> tasksOf(EcsService service, TaskDefinition definition) {
        return runningTasks(service).stream()
                .filter(task -> definition.getTaskDefinitionArn().equals(task.getTaskDefinitionArn()))
                .toList();
    }
}
