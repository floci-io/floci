package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.Ec2InstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.Ec2LifecycleFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2LifecycleFixtures.REGION;
import static io.floci.aws.testing.Ec2LifecycleFixtures.attachedVolume;
import static io.floci.aws.testing.Ec2LifecycleFixtures.config;
import static io.floci.aws.testing.Ec2LifecycleFixtures.instance;
import static io.floci.aws.testing.Ec2LifecycleFixtures.manager;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedRecord;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedState;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedTerminatedAt;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seed;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seedVolumes;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The EC2 lifecycle against persisted state. Every test runs a real {@link Ec2Service} and
 * {@link Ec2ContainerManager} over real persistent storage, with only Docker mocked, and judges
 * the outcome by the records on disk and by what DescribeInstances returns, so a state that was
 * changed in memory and never written is a failure.
 */
class Ec2LifecycleRecoveryTest {

    private static final long WAIT_SECONDS = 10;
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path dir;

    private final List<Node> nodes = new ArrayList<>();

    @AfterEach
    void stopNodes() {
        nodes.forEach(node -> node.manager.stop());
        // A stop interrupts a node's work without waiting for it, and work still running stores its instance in the
        // directory JUnit removes next.
        await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(10))
                .until(() -> nodes.stream().allMatch(node -> node.manager.workersStopped()));
    }

    @Test
    void terminationReachesTheStoreAsTerminatedWithTheTimeItHappened() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-terminate", InstanceState.running(), "container-terminate"));
        Node node = startNode();

        node.service.terminateInstances(REGION, List.of("i-terminate"));

        awaitPersisted("i-terminate", "terminated");
        assertTrue(persistedTerminatedAt(dir, "i-terminate") > 0, "the retention clock must be on disk");
        assertEquals("terminated", describedState(node, "i-terminate"));
        verify(node.docker).removeContainerCmd("container-terminate");
    }

    @Test
    void aLaunchThatFailsIsStampedWhenItTerminates() {
        Instance launching = instance("i-failed-launch", InstanceState.pending(), null);
        Node node = startNode();

        assertTrue(node.manager.cancelLaunch(launching));

        assertEquals("terminated", launching.getState().getName());
        assertTrue(launching.getTerminatedAt() > 0, "a failed launch must start its retention clock");
    }

    @Test
    void anInstanceLeftShuttingDownIsTerminatedOnTheNextStart() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-shutting", InstanceState.shuttingDown(), "container-shutting"));

        Node node = startNode();

        awaitPersisted("i-shutting", "terminated");
        assertTrue(persistedTerminatedAt(dir, "i-shutting") > 0);
        assertEquals("terminated", describedState(node, "i-shutting"));
        verify(node.docker, timeout(WAIT_SECONDS * 1000)).removeContainerCmd("container-shutting");
    }

    @Test
    void aProcessKilledWhileTearingDownLeavesNothingStuck() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-killed", InstanceState.running(), "container-killed"));
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Node first = startNode(new Options().removing(remove -> doAnswer(call -> {
            removing.countDown();
            release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            return null;
        }).when(remove).exec()));

        first.service.terminateInstances(REGION, List.of("i-killed"));
        assertTrue(removing.await(WAIT_SECONDS, TimeUnit.SECONDS), "the teardown must be under way");
        awaitPersisted("i-killed", "shutting-down");

        // The first process never gets to finish: it is killed, which drops its lock on the data directory, and a
        // second one starts on the same files.
        first.storage.releaseDataDirectory();
        Node second = startNode();
        try {
            awaitPersisted("i-killed", "terminated");
            assertTrue(persistedTerminatedAt(dir, "i-killed") > 0);
            assertEquals("terminated", describedState(second, "i-killed"));
        } finally {
            release.countDown();
            // Let the first process finish its teardown before the directory it writes to is removed.
            await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(100))
                    .untilAsserted(() -> assertEquals("terminated", describedState(first, "i-killed"),
                            "the first process to finish its teardown"));
        }
    }

    @Test
    void aLaunchThatNeverCreatedAContainerEndsTerminatedOnTheNextStart() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-no-container", InstanceState.pending(), null));

        Node node = startNode();

        awaitPersisted("i-no-container", "terminated");
        assertTrue(persistedTerminatedAt(dir, "i-no-container") > 0);
        assertEquals("terminated", describedState(node, "i-no-container"));
    }

    @Test
    void aPendingInstanceWhoseContainerIsRunningIsRunningOnTheNextStart() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-pending-up", InstanceState.pending(), "container-pending-up"));

        Node node = startNode(new Options().registered());

        awaitPersisted("i-pending-up", "running");
        assertEquals("running", describedState(node, "i-pending-up"));
        verify(node.docker, never()).removeContainerCmd(anyString());
        verify(node.docker, never()).stopContainerCmd(anyString());
    }

    @Test
    void aPendingInstanceWhoseContainerIsNotRunningIsStoppedNotDiscarded() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-pending-down", InstanceState.pending(), "container-pending-down"));

        Node node = startNode();

        awaitPersisted("i-pending-down", "stopped");
        assertEquals("stopped", describedState(node, "i-pending-down"));
        verify(node.docker, never()).removeContainerCmd(anyString());
        verify(node.docker).stopContainerCmd("container-pending-down");
    }

    @Test
    void anInstanceLeftStoppingIsStoppedOnTheNextStart() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-stopping", InstanceState.stopping(), "container-stopping"));

        Node node = startNode();

        awaitPersisted("i-stopping", "stopped");
        assertEquals("stopped", describedState(node, "i-stopping"));
        verify(node.docker).stopContainerCmd("container-stopping");
    }

    @ParameterizedTest
    @EnumSource(value = ContainerLiveness.class, names = {"RUNNING", "UNKNOWN"})
    void aStopThatCannotBeConfirmedLeavesTheInstanceInItsTransitionalState(ContainerLiveness liveness) throws Exception {
        seed(config(dir, false, true),
                ACCOUNT,
                instance("i-pending-unconfirmed", InstanceState.pending(), "container-pending-unconfirmed"),
                instance("i-stopping-unconfirmed", InstanceState.stopping(), "container-stopping-unconfirmed"));

        Node node = startNode(new Options().liveness(liveness).stopFailing());

        verify(node.docker).stopContainerCmd("container-pending-unconfirmed");
        verify(node.docker).stopContainerCmd("container-stopping-unconfirmed");
        assertEquals("pending", persistedState(dir, "i-pending-unconfirmed"),
                "a container that may still be running must not be recorded as stopped");
        assertEquals("stopping", persistedState(dir, "i-stopping-unconfirmed"));
        assertEquals("pending", describedState(node, "i-pending-unconfirmed"));
        assertEquals("stopping", describedState(node, "i-stopping-unconfirmed"));
    }

    @Test
    void anInstanceThatCannotBeSettledDoesNotStopTheOthersBeingSettled() throws Exception {
        seed(config(dir, false, true),
                ACCOUNT,
                instance("i-cannot-settle", InstanceState.stopping(), "container-cannot-settle"),
                instance("i-settles", InstanceState.shuttingDown(), "container-settles"));

        Node node = startNode(new Options().beforeStartup(spied -> doThrow(new IllegalStateException("docker is unreachable"))
                .when(spied).stopForShutdown(argThat(candidate -> "i-cannot-settle".equals(candidate.getInstanceId())))));

        awaitPersisted("i-settles", "terminated");
        assertEquals("stopping", persistedState(dir, "i-cannot-settle"), "it is left as it was, for the next start");
        assertEquals("stopping", describedState(node, "i-cannot-settle"));
    }

    @Test
    void aTerminatedRecordWrittenWithoutATimeGetsItOnTheNextStart() throws Exception {
        Instance untimed = instance("i-untimed", InstanceState.terminated(), null);
        Instance timed = instance("i-timed", InstanceState.terminated(), null);
        timed.setTerminatedAt(1_700_000_000_000L);
        seed(config(dir, false, true), ACCOUNT, untimed, timed);

        startNode();

        assertTrue(persistedTerminatedAt(dir, "i-untimed") > 0, "an untimed record must start its clock");
        assertEquals(1_700_000_000_000L, persistedTerminatedAt(dir, "i-timed"), "a timed record keeps its time");
    }

    @Test
    void aCleanupStepThatThrowsDoesNotSkipTheContainerRemovalAndTheInstanceEndsTerminated() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-throws", InstanceState.running(), "container-throws"));
        Node node = startNode();
        doThrow(new IllegalStateException("port forwards are gone")).when(node.portForwards).unpublishAll(any());

        node.service.terminateInstances(REGION, List.of("i-throws"));

        awaitPersisted("i-throws", "terminated");
        assertTrue(persistedTerminatedAt(dir, "i-throws") > 0);
        verify(node.docker).removeContainerCmd("container-throws");
    }

    /**
     * A running instance whose container stopped while Floci was down, as a Docker daemon or host restart stops it, is
     * started again, as EC2 recovers an instance whose host failed: Docker is asked to start the container, and the
     * record ends running once it does. Whatever its exit code: a systemd guest a restart stops exits 0, as after a
     * guest {@code poweroff}, and is started again all the same.
     */
    @ParameterizedTest
    @ValueSource(longs = {0, 137})
    void aRunningInstanceWhoseContainerStoppedIsStartedAgainWhateverItsExitCode(long exitCode) throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-killed", InstanceState.running(), "container-killed"));

        Node node = startNode(new Options().stoppedWith(exitCode));

        verify(node.docker, timeout(WAIT_SECONDS * 1000)).startContainerCmd("container-killed");
        awaitPersisted("i-killed", "running");
        assertEquals("running", describedState(node, "i-killed"));
        verify(node.docker, never()).removeContainerCmd(anyString());
    }

    /**
     * Its forwards, whose sidecars stopped with it and point at the address it had, are unpublished before it starts,
     * as a stop unpublishes them, and reconciled once it runs, as the restore loop reconciles a running instance's.
     */
    @Test
    void anInstanceStartedAgainHasItsPortForwardsUnpublishedThenReconciledOnceItRuns() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-ports", InstanceState.running(), "container-ports"));

        Node node = startNode(new Options().stoppedWith(137));

        verify(node.portForwards, timeout(WAIT_SECONDS * 1000))
                .reconcile(argThat(instance -> "i-ports".equals(instance.getInstanceId())), any());
        InOrder order = inOrder(node.portForwards, node.docker);
        order.verify(node.portForwards).unpublishAll(argThat(instance -> "i-ports".equals(instance.getInstanceId())));
        order.verify(node.docker).startContainerCmd("container-ports");
        order.verify(node.portForwards)
                .reconcile(argThat(instance -> "i-ports".equals(instance.getInstanceId())), any());
    }

    /**
     * A protected instance's firewall helper, stopped by the same restart, is started again before its firewall is
     * restored, which needs the helper's address; the instance is then started again rather than recorded stopped.
     */
    @Test
    void aKilledProtectedInstanceGetsItsFirewallHelperBackAndIsStartedAgain() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-guarded", InstanceState.running(), "container-guarded"));

        Node node = startNode(new Options().stoppedWith(137).protectedByAFirewallHelper(new AtomicBoolean()));

        verify(node.docker, timeout(WAIT_SECONDS * 1000)).startContainerCmd("container-guarded");
        awaitPersisted("i-guarded", "running");
        verify(node.docker, never()).stopContainerCmd("container-guarded");
    }

    /**
     * The helper of a protected instance can be stopped while the instance is too, when the startup could not restore
     * it. StartInstances starts it again first, then installs the policy, and only then starts the workload.
     */
    @Test
    void startInstancesBringsAStoppedFirewallHelperBackBeforeThePolicyAndTheWorkload() throws Exception {
        Node node = startNodeWithStoppedHelper("i-guarded");

        node.service.startInstances(REGION, List.of("i-guarded"));

        awaitPersisted("i-guarded", "running");
        InOrder order = inOrder(node.manager, node.docker);
        order.verify(node.manager).restartStoppedFirewallHelper(any());
        order.verify(node.manager).restoreSecurityGroups(any(), anyString(), any(), any());
        order.verify(node.docker).startContainerCmd("container-guarded");
    }

    /** Without its helper the instance has no policy, so the start fails and leaves it stopped, never started. */
    @Test
    void aStartWhoseFirewallHelperCannotBeRestoredLeavesTheInstanceStopped() throws Exception {
        Node node = startNodeWithStoppedHelper("i-unguarded");
        failHelperRestarts(node);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> node.service.startInstances(REGION, List.of("i-unguarded")));

        assertEquals("helper cannot start", failure.getMessage());
        assertEquals("stopped", describedState(node, "i-unguarded"));
        assertEquals("stopped", persistedState(dir, "i-unguarded"));
        verify(node.docker, never()).startContainerCmd(anyString());
    }

    /** A failed start gives back what it took: its Capacity Reservation slot, and the reason the instance stopped. */
    @Test
    void aStartWhoseFirewallHelperCannotBeRestoredReleasesItsCapacityAndKeepsTheStopReason() {
        Node node = startNodeWithStoppedHelper("i-reserved");
        Instance reserved = node.service.findInstanceById("i-reserved");
        reserved.setOwnerId(ACCOUNT);
        reserved.setInstanceType("t3.micro");
        reserved.setPlacement(new Placement(REGION + "a"));
        reserved.setCapacityReservationPlatform("Linux/UNIX");
        reserved.setStateReasonCode("Client.InstanceInitiatedShutdown");
        node.service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX", REGION + "a",
                null, 1, null, null, null, null, null, null, null, null);
        List<Integer> availableDuringTheStart = new ArrayList<>();
        doAnswer(invocation -> {
            availableDuringTheStart.add(availableCapacity(node));
            throw new IllegalStateException("helper cannot start");
        }).when(node.manager).restartStoppedFirewallHelper(any());

        assertThrows(IllegalStateException.class, () -> node.service.startInstances(REGION, List.of("i-reserved")));

        assertEquals(List.of(0), availableDuringTheStart, "the start must have taken the slot");
        assertEquals(1, availableCapacity(node));
        assertEquals("Client.InstanceInitiatedShutdown", reserved.getStateReasonCode());
    }

    /**
     * As an update of a stack restarts an instance. The instance was there before the start, so it stays, with its
     * container and its volume, whether the start is late or fails.
     */
    @ParameterizedTest
    @CsvSource({"true, pending, it did not reach running state before the start timeout",
            "false, stopped, it is stopped again"})
    void anInstanceThatDoesNotStartAgainKeepsItsContainerAndItsVolume(boolean late, String state, String reason)
            throws Exception {
        EmulatorConfig config = config(dir, false, true);
        seed(config, ACCOUNT, instance("i-kept", InstanceState.stopped(), "container-kept"));
        seedVolumes(config, ACCOUNT, attachedVolume("vol-kept", "i-kept", "/dev/sdf"));
        Node node = startNode(new Options().stoppedWith(0));
        CountDownLatch ends = new CountDownLatch(late ? 1 : 0);
        StartContainerCmd start = mock(StartContainerCmd.class);
        when(node.docker.startContainerCmd("container-kept")).thenReturn(start);
        when(start.exec()).thenAnswer(call -> {
            assertTrue(ends.await(WAIT_SECONDS, TimeUnit.SECONDS), "the test ends the start");
            throw new IllegalStateException("the container cannot be started");
        });
        try {
            node.service.startInstances(REGION, List.of("i-kept"));
            verify(node.docker, timeout(WAIT_SECONDS * 1000)).startContainerCmd("container-kept");
            Instance starting = node.service.getInstance(REGION, "i-kept").orElseThrow();

            assertRefused("InternalError", 500, "EC2 instance i-kept failed to start because " + reason,
                    () -> node.service.awaitContainerStart(starting,
                            late ? Duration.ZERO : Duration.ofSeconds(WAIT_SECONDS)));

            assertEquals(state, describedState(node, "i-kept"));
            assertEquals("container-kept", starting.getDockerContainerId());
            assertEquals("in-use", persistedRecord(dir, "ec2-volumes.json", "vol-kept").path("state").asString());
            verify(node.docker, never()).removeContainerCmd(anyString());
        } finally {
            ends.countDown();
        }
    }

    /** As an update of a stack that changes the user data, which EC2 takes only once the container has stopped. */
    @Test
    void anUpdateOfTheUserDataRestartsAnInstanceWithAContainer() throws Exception {
        Instance seeded = instance("i-updated", InstanceState.stopped(), "container-updated");
        seeded.setInstanceType("t3.micro");
        seed(config(dir, false, true), ACCOUNT, seeded);
        Node node = startNode(new Options().stoppedWith(0));
        node.service.startInstances(REGION, List.of("i-updated"));
        awaitPersisted("i-updated", "running");
        CountDownLatch seenStopping = new CountDownLatch(1);
        when(node.docker.stopContainerCmd("container-updated").exec()).thenAnswer(call -> {
            assertTrue(seenStopping.await(WAIT_SECONDS, TimeUnit.SECONDS), "the update waits for the stop");
            return null;
        });
        Ec2Service service = spy(node.service);
        doAnswer(call -> {
            if ("stopping".equals(describedState(node, "i-updated"))) {
                seenStopping.countDown();
            }
            return call.callRealMethod();
        }).when(service).describeInstances(REGION, List.of("i-updated"), (Map<String, List<String>>) null);
        StackResource server = new StackResource();
        server.setLogicalId("Server");
        server.setResourceType("AWS::EC2::Instance");

        new Ec2InstanceCfnProvisioner(service).provision(server, JSON.readTree("{\"UserData\": \"second boot\"}"),
                new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "stack", "i-updated"));

        assertEquals("running", describedState(node, "i-updated"));
        assertEquals("second boot", node.service.getInstance(REGION, "i-updated").orElseThrow().getUserData());
        verify(node.docker, times(2)).startContainerCmd("container-updated");
    }

    private static int availableCapacity(Node node) {
        return node.service.describeCapacityReservations(REGION, List.of(), Map.of()).getFirst()
                .getAvailableInstanceCount();
    }

    /**
     * A start asked for while the instance is still stopping takes the stop's place, so when that start fails the
     * instance is stopped again rather than left {@code stopping} for a stop that no longer settles it.
     */
    @Test
    void aFailedStartOfAStoppingInstanceStopsItAgain() throws Exception {
        Node node = startNodeWithStoppedHelper("i-stopping");
        node.service.findInstanceById("i-stopping").setState(InstanceState.stopping());
        failHelperRestarts(node);

        assertThrows(IllegalStateException.class, () -> node.service.startInstances(REGION, List.of("i-stopping")));

        verify(node.docker, timeout(WAIT_SECONDS * 1000)).stopContainerCmd("container-stopping");
        awaitPersisted("i-stopping", "stopped");
        verify(node.docker, never()).startContainerCmd(anyString());
    }

    /** An instance that left the state a stop was to settle, for a termination say, is neither stopped nor changed. */
    @Test
    void settlingAStopLeavesAnInstanceThatMovedOnAlone() {
        Node node = startNodeWithStoppedHelper("i-moved-on");
        Instance movedOn = node.service.findInstanceById("i-moved-on");
        InstanceState overtaken = InstanceState.stopping();
        InstanceState current = InstanceState.stopping();
        movedOn.setState(current);

        node.manager.settleStop(movedOn, overtaken);
        // One container's operations run in order, so the first has run once the second has settled the instance.
        node.manager.settleStop(movedOn, current);

        await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(10))
                .until(() -> "stopped".equals(movedOn.getState().getName()));
        verify(node.docker).stopContainerCmd("container-moved-on");
    }

    @Test
    void withoutEnforcementAStartLeavesTheFirewallHelperAlone() throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-open", InstanceState.stopped(), "container-open"));
        Node node = startNode(new Options().stoppedWith(0));

        node.service.startInstances(REGION, List.of("i-open"));

        awaitPersisted("i-open", "running");
        verify(node.manager, never()).restartStoppedFirewallHelper(any());
        verify(node.manager, never()).restoreSecurityGroups(any(), anyString(), any(), any());
    }

    /** A started process with a stopped protected instance {@code id}, whose helper stopped after the startup. */
    private Node startNodeWithStoppedHelper(String id) {
        AtomicBoolean helperRunning = new AtomicBoolean();
        seed(config(dir, false, true), ACCOUNT, instance(id, InstanceState.stopped(), id.replaceFirst("i-", "container-")));
        Node node = startNode(new Options().stoppedWith(137).protectedByAFirewallHelper(helperRunning));
        helperRunning.set(false);
        clearInvocations(node.manager, node.docker);
        return node;
    }

    private static void failHelperRestarts(Node node) {
        doThrow(new IllegalStateException("helper cannot start")).when(node.manager)
                .restartStoppedFirewallHelper(any());
    }

    /**
     * Left running, not started: an instance whose container runs, one whose container is gone, and one whose state
     * Docker can't report.
     */
    @ParameterizedTest
    @EnumSource(ContainerReport.class)
    void aRunningInstanceWhoseContainerIsNotKnownStoppedIsLeftAlone(ContainerReport report) throws Exception {
        seed(config(dir, false, true), ACCOUNT, instance("i-unknown", InstanceState.running(), "container-unknown"));

        Node node = startNode(report.options());

        assertEquals("running", describedState(node, "i-unknown"));
        assertEquals("running", persistedState(dir, "i-unknown"));
        verify(node.docker, never()).startContainerCmd(anyString());
    }

    /** What Docker says of a running record's container that the restore loop didn't register. */
    enum ContainerReport {
        RUNNING {
            @Override
            Options options() {
                return new Options().running();
            }
        },
        GONE {
            @Override
            Options options() {
                return new Options().inspectFailing(new NotFoundException("No such container"));
            }
        },
        INSPECT_FAILS {
            @Override
            Options options() {
                return new Options().inspectFailing(new IllegalStateException("docker is unreachable"));
            }
        };

        abstract Options options();
    }

    @Test
    void activeInstancesAreLeftAloneByAStart() throws Exception {
        seed(config(dir, false, true),
                ACCOUNT,
                instance("i-running", InstanceState.running(), null),
                instance("i-stopped", InstanceState.stopped(), "container-stopped"));

        Node node = startNode();

        assertEquals("running", describedState(node, "i-running"));
        assertEquals("stopped", describedState(node, "i-stopped"));
        assertEquals("running", persistedState(dir, "i-running"));
        assertEquals("stopped", persistedState(dir, "i-stopped"));
    }

    private Node startNode() {
        return startNode(new Options());
    }

    private Node startNode(Options options) {
        Node node = new Node(options);
        nodes.add(node);
        return node;
    }

    /** What a test changes about the process it starts; everything else is a quiet mock. */
    private static final class Options {
        private Consumer<RemoveContainerCmd> removeBehaviour;
        private boolean registered;
        private ContainerLiveness liveness = ContainerLiveness.NOT_RUNNING;
        private boolean stopFails;
        private Consumer<Ec2ContainerManager> beforeStartup;
        private Long exitCode;
        private boolean containerRunning;
        private RuntimeException inspectFailure;
        private boolean securityGroupEnforcement;

        Options removing(Consumer<RemoveContainerCmd> behaviour) {
            this.removeBehaviour = behaviour;
            return this;
        }

        /** The restore loop re-registers a running container for pending records. */
        Options registered() {
            this.registered = true;
            return this;
        }

        Options liveness(ContainerLiveness liveness) {
            this.liveness = liveness;
            return this;
        }

        Options stopFailing() {
            this.stopFails = true;
            return this;
        }

        Options beforeStartup(Consumer<Ec2ContainerManager> setup) {
            this.beforeStartup = setup;
            return this;
        }

        /** The container is stopped with {@code exitCode}, and Docker starts it when asked. */
        Options stoppedWith(long exitCode) {
            this.exitCode = exitCode;
            return this;
        }

        /** Docker reports the container running, to an inspect as to a liveness probe. */
        Options running() {
            this.containerRunning = true;
            this.liveness = ContainerLiveness.RUNNING;
            return this;
        }

        /** Inspecting the container fails with {@code failure}, as for a container that is gone. */
        Options inspectFailing(RuntimeException failure) {
            this.inspectFailure = failure;
            return this;
        }

        /**
         * Security groups are enforced, and an instance's policy installs only while its firewall helper, which
         * {@code helperRunning} tracks, runs.
         */
        Options protectedByAFirewallHelper(AtomicBoolean helperRunning) {
            this.securityGroupEnforcement = true;
            return beforeStartup(manager -> {
                doAnswer(invocation -> {
                    helperRunning.set(true);
                    return null;
                }).when(manager).restartStoppedFirewallHelper(any());
                doAnswer(invocation -> {
                    if (!helperRunning.get()) {
                        throw new IllegalStateException("EC2 firewall helper has no Docker IP");
                    }
                    return null;
                }).when(manager).restoreSecurityGroups(any(), anyString(), any(), any());
            });
        }
    }

    /** One Floci process over the shared directory: loads the stored records and runs its startup. */
    private final class Node {
        final DockerClient docker = mock(DockerClient.class);
        final Ec2PortForwardManager portForwards = mock(Ec2PortForwardManager.class);
        final Ec2ContainerManager manager;
        final StorageFactory storage;
        final Ec2Service service;

        Node(Options options) {
            RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
            if (options.removeBehaviour != null) {
                options.removeBehaviour.accept(remove);
            }
            when(docker.removeContainerCmd(anyString())).thenReturn(remove);
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            if (options.stopFails) {
                doThrow(new IllegalStateException("docker is unreachable")).when(stop).exec();
            }
            when(docker.stopContainerCmd(anyString())).thenReturn(stop);
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            when(lifecycle.probeContainer(anyString())).thenReturn(options.liveness);
            if (options.inspectFailure != null) {
                InspectContainerCmd inspect = mock(InspectContainerCmd.class);
                when(docker.inspectContainerCmd(anyString())).thenReturn(inspect);
                when(inspect.exec()).thenThrow(options.inspectFailure);
            } else if (options.containerRunning) {
                InspectContainerResponse running = inspected(true, 0);
                InspectContainerCmd inspect = mock(InspectContainerCmd.class);
                when(docker.inspectContainerCmd(anyString())).thenReturn(inspect);
                when(inspect.exec()).thenReturn(running);
            } else if (options.exitCode != null) {
                InspectContainerResponse stopped = inspected(false, options.exitCode);
                InspectContainerCmd inspect = mock(InspectContainerCmd.class);
                when(docker.inspectContainerCmd(anyString())).thenReturn(inspect);
                when(inspect.exec()).thenReturn(stopped);
                when(docker.startContainerCmd(anyString())).thenReturn(mock(StartContainerCmd.class, RETURNS_SELF));
                when(lifecycle.isContainerRunning(anyString())).thenReturn(true);
            }
            EmulatorConfig config = config(dir, false, true);
            when(config.network().securityGroupEnforcement().enabled()).thenReturn(options.securityGroupEnforcement);
            manager = spy(manager(config, docker, lifecycle, portForwards));
            doReturn(options.registered).when(manager).restoreMetadataRegistration(any());
            if (options.beforeStartup != null) {
                options.beforeStartup.accept(manager);
            }
            storage = StorageFactories.open(config, "persistent");
            service = new Ec2Service(config, manager, portForwards, mock(AmiImageResolver.class),
                    mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage);
            service.restoreMetadataRegistrations();
        }
    }

    /** A container on the default bridge, running or stopped with {@code exitCode}, with an address once started. */
    private static InspectContainerResponse inspected(boolean running, long exitCode) {
        InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(response.getState().getRunning()).thenReturn(running);
        when(response.getState().getExitCodeLong()).thenReturn(exitCode);
        when(response.getHostConfig().getNetworkMode()).thenReturn("bridge");
        when(response.getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.9")));
        return response;
    }

    private static String describedState(Node node, String id) {
        return node.service.describeInstances(REGION, List.of(id), Map.of()).getFirst().getInstances().getFirst()
                .getState().getName();
    }

    private void awaitPersisted(String id, String state) {
        await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertEquals(state, readState(id), "the stored record of " + id));
    }

    private String readState(String id) {
        try {
            return persistedState(dir, id);
        } catch (IOException e) {
            return "unreadable: " + e.getMessage();
        }
    }
}
