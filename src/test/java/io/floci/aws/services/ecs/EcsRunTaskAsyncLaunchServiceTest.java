package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.ManagedAgent;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.ecs.EcsTestExecutors.inlineExecutor;
import static io.floci.aws.services.ecs.EcsTestExecutors.queuedExecutor;
import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RunTask answers before the task's images are pulled, as AWS does: the task comes back
 * PROVISIONING (awsvpc) or PENDING and moves on in the background.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsRunTaskAsyncLaunchServiceTest {

    private static final String REGION = "us-east-1";
    private static final Duration LAUNCH_BUDGET = Duration.ofSeconds(5);

    private final EcsContainerManager containerManager = mock(EcsContainerManager.class);
    private final CountDownLatch startEntered = new CountDownLatch(1);
    private final CountDownLatch releaseStart = new CountDownLatch(1);
    private final List<EcsService> services = new ArrayList<>();

    @BeforeEach
    void stubContainers() {
        // Mockito answers 0 for an Integer, which reads as "every container exited".
        when(containerManager.getExitCodeIfStopped(anyString())).thenReturn(null);
        // The image pull holds until the test releases it.
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            startEntered.countDown();
            if (!releaseStart.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the image pull was never released");
            }
            return started(task);
        });
        when(containerManager.stopTaskAndCollectExitCodes(any())).thenAnswer(invocation -> {
            EcsTaskHandle handle = invocation.getArgument(0);
            handle.getContainerIds().keySet().forEach(handle::recordContainerRemoved);
            return Map.of("app", 0);
        });
    }

    @AfterEach
    void tearDown() {
        releaseStart.countDown();
        services.forEach(EcsService::stopManagedContainers);
    }

    @Test
    void runTaskAnswersPendingBeforeTheImageIsPulled() throws Exception {
        EcsService service = newService(false);
        registerTaskDefinition(service, "pending");

        EcsTask response = run(service, "pending");

        assertEquals("PENDING", response.getLastStatus());
        assertEquals("RUNNING", response.getDesiredStatus());
        assertNull(response.getStartedAt());
        assertEquals(List.of("PENDING"), containerStatuses(response));
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));
        assertEquals("PENDING", describe(service, response).getLastStatus());

        releaseStart.countDown();
        awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus, LAUNCH_BUDGET, "RUNNING");
        assertEquals("PENDING", response.getLastStatus(), "the RunTask response is a snapshot");
        assertEquals(1, runningTasksCount(service));
    }

    /** A task the privilege switch refuses is refused by RunTask itself, before any task exists. */
    @Test
    void runTaskRefusesAPrivilegedTaskDefinitionBeforeAnyTaskExists() {
        EcsService service = newService(false);
        registerTaskDefinition(service, "refused");
        AwsException refusal = new AwsException("ClientException", "Privileged containers require the switch", 400);
        doThrow(refusal).when(containerManager).refusePrivilegedUnlessAllowed(any());

        AwsException failure = assertThrows(AwsException.class, () -> service.runTask(null, "refused", 1,
                LaunchType.FARGATE, null, null, List.of(), null, REGION));

        assertSame(refusal, failure);
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());
        assertEquals(List.of(), service.listTasks(null, null, null, null, REGION));
    }

    @Test
    void runTaskRefusesANullSubnetOrSecurityGroup() {
        EcsService service = newService(false);
        registerAwsvpcTaskDefinition(service);
        List<String> withNull = Arrays.asList("id-1", null);

        assertNetworkRefused(service, network(withNull, withNull), "subnets can not be null or have null elements.");
        assertNetworkRefused(service, network(List.of("subnet-1"), withNull), "security group cannot be blank.");
    }

    @Test
    void runTaskAnswersProvisioningForAnAwsvpcTask() throws Exception {
        EcsService service = newService(false);
        registerAwsvpcTaskDefinition(service);
        NetworkConfiguration network = network(List.of("subnet-12345678"), null);
        CountDownLatch monitorHeld = new CountDownLatch(1);
        CountDownLatch releaseMonitor = new CountDownLatch(1);
        // Holds the new task's monitor so its launch cannot move it past PROVISIONING until released.
        doAnswer(invocation -> {
            EcsTask live = invocation.getArgument(0);
            new Thread(() -> {
                synchronized (live) {
                    monitorHeld.countDown();
                    try {
                        releaseMonitor.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }).start();
            assertTrue(monitorHeld.await(5, TimeUnit.SECONDS));
            return null;
        }).when(containerManager).attachTaskNetwork(any(), any(), anyString());

        EcsTask response = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> service.runTask(
                null, "vpc", 1, LaunchType.FARGATE, null, null, List.of(), network, REGION).getFirst());

        assertEquals("PROVISIONING", response.getLastStatus());
        assertEquals("PRECREATED", response.getAttachmentStatus());
        assertEquals("PROVISIONING", describe(service, response).getLastStatus());
        // ECS counts a task as pending while it is PROVISIONING as well as PENDING.
        assertPendingCounts(service, 1);
        releaseMonitor.countDown();
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));
        EcsTask launching = describe(service, response);
        assertEquals("PENDING", launching.getLastStatus());
        assertEquals("ATTACHED", launching.getAttachmentStatus());
        assertTrue(launching.getVersion() > response.getVersion());
        assertPendingCounts(service, 1);

        releaseStart.countDown();
        awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus, LAUNCH_BUDGET, "RUNNING");
        assertPendingCounts(service, 0);
    }

    @Test
    void mockModeAnswersPendingAndRunsInTheBackground() {
        EcsService service = newService(true);
        registerTaskDefinition(service, "mock");

        EcsTask response = run(service, "mock");

        assertEquals("PENDING", response.getLastStatus());
        assertEquals(List.of("PENDING"), containerStatuses(response));
        EcsTask running = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "RUNNING");
        assertEquals(List.of("RUNNING"), containerStatuses(running));
        assertEquals(1, runningTasksCount(service));
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());
    }

    @Test
    void theResponseCarriesTheContainersMemoryReservation() {
        EcsService service = newService(false);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("busybox:latest");
        container.setMemoryReservation(128);
        service.registerTaskDefinition("reserved", List.of(container), null, null, null,
                null, null, List.of(), REGION);

        EcsTask response = run(service, "reserved");

        assertEquals("128", response.getContainers().getFirst().getMemoryReservation());
    }

    @Test
    void theExecAgentIsPendingUntilTheTaskRuns() {
        EcsService service = newService(true);
        registerTaskDefinition(service, "exec");
        RunTaskRequest request = new RunTaskRequest();
        request.setTaskDefinition("exec");
        request.setEnableExecuteCommand(true);

        EcsTask response = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> service.runTask(request, REGION).getFirst());

        ManagedAgent pending = response.getContainers().getFirst().getManagedAgents().getFirst();
        assertEquals("ExecuteCommandAgent", pending.name());
        assertEquals("PENDING", pending.lastStatus());
        assertNull(pending.lastStartedAt());
        EcsTask launched = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "RUNNING");
        ManagedAgent running = launched.getContainers().getFirst().getManagedAgents().getFirst();
        assertEquals("RUNNING", running.lastStatus());
        assertNotNull(running.lastStartedAt());
    }

    @Test
    void aFailedPullDuringAStopKeepsTheUsersReason() throws Exception {
        doAnswer(invocation -> {
            startEntered.countDown();
            assertTrue(releaseStart.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("CannotPullContainerError: pull access denied");
        }).when(containerManager).startTask(any(), any(), any(), anyString());
        EcsService service = newService(false);
        registerTaskDefinition(service, "stop-then-fail");
        EcsTask response = run(service, "stop-then-fail");
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));

        service.stopTask(null, response.getTaskArn(), "scaling in", REGION);
        releaseStart.countDown();

        EcsTask stopped = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "STOPPED");
        assertEquals("UserInitiated", stopped.getStopCode());
        assertEquals("scaling in", stopped.getStoppedReason());
    }

    @Test
    void aFailedPullShowsOnDescribeTasksNotInTheResponse() {
        doThrow(new IllegalStateException("CannotPullContainerError: pull access denied"))
                .when(containerManager).startTask(any(), any(), any(), anyString());
        EcsService service = newService(false);
        registerTaskDefinition(service, "bad-image");

        EcsTask response = run(service, "bad-image");

        assertEquals("PENDING", response.getLastStatus());
        EcsTask stopped = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "STOPPED");
        assertEquals("STOPPED", stopped.getDesiredStatus());
        assertEquals("TaskFailedToStart", stopped.getStopCode());
        assertEquals("Failed to start: CannotPullContainerError: pull access denied", stopped.getStoppedReason());
        assertNull(stopped.getStartedAt());
        assertNotNull(stopped.getStoppingAt());
        assertNotNull(stopped.getStoppedAt());
        assertNotNull(stopped.getExecutionStoppedAt());
        assertEquals(List.of("STOPPED"), containerStatuses(stopped));
        assertEquals(0, runningTasksCount(service));
    }

    @Test
    void stopTaskDuringThePullAnswersWithTheTaskStillLaunching() throws Exception {
        EcsService service = newService(false);
        registerTaskDefinition(service, "stop-during-pull");
        EcsTask response = run(service, "stop-during-pull");
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));

        EcsTask stopping = service.stopTask(null, response.getTaskArn(), null, REGION);

        assertEquals("PENDING", stopping.getLastStatus());
        assertEquals("STOPPED", stopping.getDesiredStatus());
        assertEquals("UserInitiated", stopping.getStopCode());
        assertNotNull(stopping.getStoppingAt());
        releaseStart.countDown();
        EcsTask stopped = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "STOPPED");
        verify(containerManager).stopTaskAndCollectExitCodes(any());
        assertEquals(0, runningTasksCount(service));
    }

    @Test
    void stopTaskBeforeTheLaunchLandsTheTaskWithoutStartingIt() {
        EcsService service = newService(false);
        registerTaskDefinition(service, "stop-first");
        CountDownLatch monitorHeld = new CountDownLatch(1);
        CountDownLatch runTaskAnswered = new CountDownLatch(1);
        AtomicReference<String> statusStopTaskAnswered = new AtomicReference<>();
        // Holds the new task's monitor from before the launch is handed over until a StopTask has
        // been answered, so the launch can only begin after the stop.
        doAnswer(invocation -> {
            EcsTask live = invocation.getArgument(0);
            Thread stopper = new Thread(() -> {
                synchronized (live) {
                    monitorHeld.countDown();
                    try {
                        runTaskAnswered.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    statusStopTaskAnswered.set(service.stopTask(null, live.getTaskArn(), null, REGION).getLastStatus());
                }
            });
            stopper.start();
            assertTrue(monitorHeld.await(5, TimeUnit.SECONDS));
            return null;
        }).when(containerManager).attachTaskNetwork(any(), any(), anyString());

        EcsTask response = run(service, "stop-first");
        runTaskAnswered.countDown();

        EcsTask stopped = awaitLastStatus(() -> describe(service, response), EcsTask::getLastStatus,
                LAUNCH_BUDGET, "STOPPED");
        assertEquals("PENDING", statusStopTaskAnswered.get());
        assertEquals("UserInitiated", stopped.getStopCode());
        assertNull(stopped.getStartedAt());
        assertEquals(List.of("STOPPED"), containerStatuses(stopped));
        assertEquals(0, runningTasksCount(service));
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void teardownInterruptsAPullAndAfterResetLaunchesAgain(boolean prepareOnly) throws Exception {
        doAnswer(invocation -> {
            startEntered.countDown();
            try {
                // A pull that only the teardown's interrupt ends.
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("image pull interrupted", e);
            }
            throw new IllegalStateException("the pull ended without an interrupt");
        }).when(containerManager).startTask(any(), any(), any(), anyString());
        EcsService service = newService(false);
        registerTaskDefinition(service, "teardown");
        EcsTask response = run(service, "teardown");
        assertTrue(startEntered.await(5, TimeUnit.SECONDS));

        assertTimeoutPreemptively(LAUNCH_BUDGET,
                prepareOnly ? service::beginTeardown : service::stopManagedContainers);
        if (prepareOnly) {
            verify(containerManager, never()).stopTask(any());
        }

        EcsTask stopped = describe(service, response);
        assertEquals("STOPPED", stopped.getLastStatus());
        assertEquals("TaskFailedToStart", stopped.getStopCode());

        doAnswer(invocation -> started(invocation.getArgument(0)))
                .when(containerManager).startTask(any(), any(), any(), anyString());
        service.afterReset();
        EcsTask again = run(service, "teardown");
        awaitLastStatus(() -> describe(service, again), EcsTask::getLastStatus, LAUNCH_BUDGET, "RUNNING");
    }

    @Test
    void aLaunchDuringTeardownFailsToStartInsteadOfStayingPending() {
        EcsService service = newService(false);
        registerTaskDefinition(service, "after-teardown");
        service.stopManagedContainers();

        EcsTask response = run(service, "after-teardown");

        assertEquals("PENDING", response.getLastStatus());
        EcsTask stopped = describe(service, response);
        assertEquals("STOPPED", stopped.getLastStatus());
        assertEquals("TaskFailedToStart", stopped.getStopCode());
        verify(containerManager, never()).startTask(any(), any(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theClusterCountsATaskBeforeTheTaskReadsRunning(boolean mockMode) throws Exception {
        releaseStart.countDown();
        Queue<Runnable> launches = new ArrayDeque<>();
        EcsService service = newService(mockMode, launches);
        registerTaskDefinition(service, "count-up");
        EcsTask task = describe(service, run(service, "count-up"));

        assertStatusWaitsForTheCount(service, task, launches.remove(), "PENDING");

        assertEquals("RUNNING", task.getLastStatus());
        assertEquals(1, runningTasksCount(service));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theClusterDropsAStoppedTaskBeforeTheTaskReadsStopped(boolean mockMode) throws Exception {
        releaseStart.countDown();
        Queue<Runnable> launches = new ArrayDeque<>();
        EcsService service = newService(mockMode, launches);
        registerTaskDefinition(service, "count-down");
        EcsTask task = describe(service, run(service, "count-down"));
        launches.remove().run();
        assertEquals(1, runningTasksCount(service));

        assertStatusWaitsForTheCount(service, task,
                () -> service.stopTask(null, task.getTaskArn(), null, REGION), "STOPPING");

        assertEquals("STOPPED", task.getLastStatus());
        assertEquals(0, runningTasksCount(service));
    }

    @Test
    void theClusterDropsAnExitedTaskBeforeTheTaskReadsStopped() throws Exception {
        releaseStart.countDown();
        Queue<Runnable> launches = new ArrayDeque<>();
        EcsService service = newService(false, launches);
        registerTaskDefinition(service, "exited");
        EcsTask task = describe(service, run(service, "exited"));
        launches.remove().run();
        assertEquals(1, runningTasksCount(service));
        when(containerManager.getExitCodeIfStopped(anyString())).thenReturn(0);

        assertStatusWaitsForTheCount(service, task, service::reconcile, "RUNNING");

        assertEquals("STOPPED", task.getLastStatus());
        assertEquals(0, runningTasksCount(service));
    }

    /** Once Docker removed the containers nothing retries the stop, so a failed save must not leave it STOPPING. */
    @Test
    void aFailedClusterSaveStillLandsTheTaskStopped() throws Exception {
        releaseStart.countDown();
        AtomicBoolean savesFail = new AtomicBoolean();
        InMemoryStorage<String, EcsCluster> clusters = new InMemoryStorage<>() {
            @Override
            public void put(String key, EcsCluster cluster) {
                if (savesFail.get()) {
                    throw new IllegalStateException("the disk is full");
                }
                super.put(key, cluster);
            }
        };
        Queue<Runnable> launches = new ArrayDeque<>();
        EcsService service = built(serviceBuilder(false)
                .storageFactory(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                        .withStore("ecs-clusters.json", clusters))
                .taskExecutors(queuedExecutor(launches), inlineExecutor()));
        registerTaskDefinition(service, "failed-save");
        EcsTask task = describe(service, run(service, "failed-save"));
        launches.remove().run();
        savesFail.set(true);

        assertThrows(IllegalStateException.class, () -> service.stopTask(null, task.getTaskArn(), null, REGION));

        assertEquals("STOPPED", task.getLastStatus());
        assertEquals(List.of("STOPPED"), containerStatuses(task));
        assertEquals(0, runningTasksCount(service));
    }

    /**
     * Runs {@code move} with the cluster's monitor held, which stops it right where it changes the
     * running count. A task that already reads its new status there is one a client can see
     * together with the old count.
     */
    private static void assertStatusWaitsForTheCount(EcsService service, EcsTask task, Runnable move,
                                                     String statusBefore) throws InterruptedException {
        EcsCluster cluster = service.describeClusters(List.of("default"), REGION).getFirst();
        Thread mover = new Thread(move, "ecs-task-mover");
        synchronized (cluster) {
            mover.start();
            ThreadStates.awaitBlockedIn(mover, EcsService.class, "adjustRunningTasksCount", LAUNCH_BUDGET);
            assertEquals(statusBefore, task.getLastStatus());
        }
        assertTrue(mover.join(LAUNCH_BUDGET), "the task's move never finished");
    }

    private EcsService newService(boolean mockMode) {
        return built(serviceBuilder(mockMode));
    }

    /** With launches that wait in {@code launches} until the test runs them. */
    private EcsService newService(boolean mockMode, Queue<Runnable> launches) throws InterruptedException {
        return built(serviceBuilder(mockMode).taskExecutors(queuedExecutor(launches), inlineExecutor()));
    }

    private EcsServiceFixtures.Builder serviceBuilder(boolean mockMode) {
        EcsServiceFixtures.Builder builder = EcsServiceFixtures.builder().containerManager(containerManager);
        return mockMode ? builder : builder.dockerMode();
    }

    private EcsService built(EcsServiceFixtures.Builder builder) {
        EcsService service = builder.build();
        services.add(service);
        return service;
    }

    private static void registerAwsvpcTaskDefinition(EcsService service) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("busybox:latest");
        service.registerTaskDefinition("vpc", List.of(container), NetworkMode.awsvpc, "256", "512",
                null, null, List.of("FARGATE"), REGION);
    }

    private static NetworkConfiguration network(List<String> subnets, List<String> securityGroups) {
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(subnets);
        vpc.setSecurityGroups(securityGroups);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        return network;
    }

    private static void assertNetworkRefused(EcsService service, NetworkConfiguration network, String message) {
        AwsException refusal = assertThrows(AwsException.class, () -> service.runTask(null, "vpc", 1,
                LaunchType.FARGATE, null, null, List.of(), network, REGION));
        assertEquals("InvalidParameterException", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }

    private static void registerTaskDefinition(EcsService service, String family) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("busybox:latest");
        service.registerTaskDefinition(family, List.of(container), null, null, null,
                null, null, List.of(), REGION);
    }

    /** RunTask, failing rather than hanging if it waits for the launch. */
    private static EcsTask run(EcsService service, String family) {
        return assertTimeoutPreemptively(Duration.ofSeconds(2), () -> service.runTask(null, family, 1,
                LaunchType.FARGATE, null, null, List.of(), null, REGION).getFirst(),
                "RunTask waited for the task's launch");
    }

    private static EcsTaskHandle started(EcsTask task) {
        Container container = new Container();
        container.setName("app");
        container.setRuntimeId("docker-app");
        task.setContainers(List.of(container));
        return new EcsTaskHandle(task.getTaskArn(), Map.of("app", "docker-app"), Map.of());
    }

    private static EcsTask describe(EcsService service, EcsTask task) {
        return service.describeTasks(null, List.of(task.getTaskArn()), REGION).getFirst();
    }

    private static int runningTasksCount(EcsService service) {
        return service.describeClusters(List.of("default"), REGION).getFirst().getRunningTasksCount();
    }

    /** DescribeClusters' pendingTasksCount and its Fargate statistic, as rendered, which must agree. */
    private static void assertPendingCounts(EcsService service, long expected) {
        EcsCluster cluster = service.describeClusters(List.of("default"), REGION).getFirst();
        ObjectNode rendered = new EcsResponseWriter(service, JacksonConfig.jsonMapper())
                .clusterNode(cluster, Set.of("STATISTICS"));
        assertEquals(expected, rendered.get("pendingTasksCount").asLong());
        String pendingFargate = null;
        for (JsonNode statistic : rendered.get("statistics")) {
            if ("pendingFargateTasksCount".equals(statistic.get("name").asString())) {
                pendingFargate = statistic.get("value").asString();
            }
        }
        assertEquals(String.valueOf(expected), pendingFargate);
    }

    private static List<String> containerStatuses(EcsTask task) {
        return task.getContainers().stream().map(Container::getLastStatus).toList();
    }
}
