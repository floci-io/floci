package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DAEMON scheduling: one task per ACTIVE container instance, nothing else. */
class EcsServiceDaemonSchedulingTest {

    private static final String REGION = "us-east-1";

    @Test
    void daemonLaunchCarriesTheRegisteredEc2HostsVpc() {
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(true);
        // Both launch paths succeed: the assertion detects lost host context, not a null mock handle.
        when(manager.startTask(any(), any(), any(), eq(REGION))).thenAnswer(invocation ->
                new EcsTaskHandle(invocation.<EcsTask>getArgument(0).getTaskArn(), Map.of("agent", "cid"), Map.of()));
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(manager).build();
        try {
            service.createCluster("daemon-origin", REGION);
            ContainerInstance host = service.registerContainerInstance("daemon-origin", null, List.of(), REGION);
            ClientVpc origin = new ClientVpc("000000000000", REGION, "vpc-host");
            when(manager.vpcForInstance("000000000000", REGION, host.getEc2InstanceId()))
                    .thenReturn(Optional.of(origin));
            when(manager.startTask(any(), any(), any(), eq(REGION), eq(origin))).thenAnswer(invocation ->
                    new EcsTaskHandle(invocation.<EcsTask>getArgument(0).getTaskArn(), Map.of("agent", "cid"), Map.of()));
            registerTaskDef(service);
            service.createService("daemon-origin", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                    List.of(), null, null, "DAEMON", null, null, REGION);
            service.reconcileServices();
            assertEquals(1, runningTasks(service).size());
            verify(manager).startTask(any(), any(), any(), eq(REGION), eq(origin));
        } finally {
            service.beginTeardown();
        }
    }

    @Test
    void unknownRegisteredHostDoesNotInventVpcContext() {
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(true);
        when(manager.startTask(any(), any(), any(), eq(REGION))).thenAnswer(invocation ->
                new EcsTaskHandle(invocation.<EcsTask>getArgument(0).getTaskArn(), Map.of("agent", "cid"), Map.of()));
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(manager).build();
        try {
            service.createCluster("daemon-unknown-origin", REGION);
            service.registerContainerInstance("daemon-unknown-origin", null, List.of(), REGION);
            registerTaskDef(service);
            service.createService("daemon-unknown-origin", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                    List.of(), null, null, "DAEMON", null, null, REGION);
            service.reconcileServices();
            assertEquals(1, runningTasks(service).size());
            verify(manager).startTask(any(), any(), any(), eq(REGION));
        } finally {
            service.beginTeardown();
        }
    }

    @Test
    void daemonServiceRunsExactlyOneTaskPerActiveContainerInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-cluster", REGION);
        ContainerInstance a = service.registerContainerInstance("daemon-cluster", null, List.of(), REGION);
        ContainerInstance b = service.registerContainerInstance("daemon-cluster", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-cluster", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);

        service.reconcileServices();
        service.reconcileServices();

        List<EcsTask> running = runningTasks(service);
        assertEquals(2, running.size());
        assertEquals(Set.of(a.getContainerInstanceArn(), b.getContainerInstanceArn()),
                running.stream().map(EcsTask::getContainerInstanceArn).collect(Collectors.toSet()));
        EcsServiceModel svc = service.describeServices("daemon-cluster", List.of("daemon-svc"), REGION).getFirst();
        assertEquals(2, svc.getDesiredCount(), "desiredCount follows the instance count, as AWS reports it");
        assertEquals(2, svc.getRunningCount());

        // A drained instance loses its daemon task; a new one gains one.
        service.updateContainerInstancesState("daemon-cluster", List.of(a.getContainerInstanceArn()), "DRAINING", REGION);
        ContainerInstance c = service.registerContainerInstance("daemon-cluster", null, List.of(), REGION);
        service.reconcileServices();

        running = runningTasks(service);
        assertEquals(2, running.size());
        assertEquals(Set.of(b.getContainerInstanceArn(), c.getContainerInstanceArn()),
                running.stream().map(EcsTask::getContainerInstanceArn).collect(Collectors.toSet()));
    }

    @Test
    void failedDaemonLaunchDoesNotCountAsRunningAndIsRetried() {
        // Docker mode with a container manager that refuses to start anything: launchTasks
        // hands back a task already STOPPED. That must neither cover the instance nor count
        // towards runningCount, or ServicesStable would be satisfied by a dead daemon.
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.startTask(any(), any(), any(), anyString()))
                .thenThrow(new RuntimeException("no docker here"));
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(containerManager).build();
        service.createCluster("daemon-fail", REGION);
        service.registerContainerInstance("daemon-fail", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-fail", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);

        service.reconcileServices();
        EcsServiceModel svc = service.describeServices("daemon-fail", List.of("daemon-svc"), REGION).getFirst();
        assertEquals(1, svc.getDesiredCount());
        assertEquals(0, svc.getRunningCount(), "a task that failed to start is not running");
        assertEquals(0, runningTasks(service).size());

        service.reconcileServices();
        // Both attempts died on launch, so they are the STOPPED tasks: ListTasks only returns the
        // running ones unless a desired status is asked for, as on AWS.
        long attempts = service.describeTasks(null,
                service.listTasks(null, null, "STOPPED", null, REGION), REGION).size();
        assertEquals(2, attempts, "the uncovered instance is retried on the next tick");
    }

    @Test
    void strandedStoppingDaemonTaskStillHoldsItsInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-stopping", REGION);
        ContainerInstance a = service.registerContainerInstance("daemon-stopping", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-stopping", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        EcsTask task = runningTasks(service).getFirst();
        assertEquals(a.getContainerInstanceArn(), task.getContainerInstanceArn());

        // Teardown in flight (or stranded there): the slot is still taken, no duplicate.
        task.setLastStatus("STOPPING");
        service.reconcileServices();
        List<EcsTask> all = service.describeTasks(null, service.listTasks(null, null, null, null, REGION), REGION);
        assertEquals(1, all.size(), "no replacement next to a STOPPING daemon task");
        assertEquals(0, service.describeServices("daemon-stopping", List.of("daemon-svc"), REGION)
                .getFirst().getRunningCount());

        // Once it is STOPPED the instance is uncovered and gets its daemon back.
        task.setLastStatus("STOPPED");
        service.reconcileServices();
        List<EcsTask> running = runningTasks(service);
        assertEquals(1, running.size());
        assertEquals(a.getContainerInstanceArn(), running.getFirst().getContainerInstanceArn());
    }

    @Test
    void taskDefinitionChangeReplacesTheDaemonTaskOnEveryInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-roll", REGION);
        ContainerInstance a = service.registerContainerInstance("daemon-roll", null, List.of(), REGION);
        ContainerInstance b = service.registerContainerInstance("daemon-roll", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-roll", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        Set<String> oldTasks = taskArns(runningTasks(service));

        String revision2 = registerTaskDef(service).getTaskDefinitionArn();
        service.updateService("daemon-roll", "daemon-svc", "daemon-fam:2", null, null, REGION);
        service.reconcileServices();

        assertConvergedOn(service, "daemon-roll", revision2, Set.of(a, b));
        List<EcsTask> running = runningTasks(service);
        assertTrue(Collections.disjoint(oldTasks, taskArns(running)), "every old-revision task is replaced");
        for (EcsTask old : service.describeTasks(null, List.copyOf(oldTasks), REGION)) {
            assertEquals("STOPPED", old.getLastStatus());
            assertEquals("ServiceSchedulerInitiated", old.getStopCode());
        }

        // Converged: further ticks leave it alone.
        service.reconcileServices();
        assertEquals(taskArns(running), taskArns(runningTasks(service)));
    }

    @Test
    void forceNewDeploymentReplacesTheDaemonTaskOnEveryInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-force", REGION);
        ContainerInstance a = service.registerContainerInstance("daemon-force", null, List.of(), REGION);
        ContainerInstance b = service.registerContainerInstance("daemon-force", null, List.of(), REGION);
        String revision1 = registerTaskDef(service).getTaskDefinitionArn();
        service.createService("daemon-force", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        Set<String> oldTasks = taskArns(runningTasks(service));

        service.updateService("daemon-force", "daemon-svc", null, null, null, null, true, REGION);
        service.reconcileServices();

        assertConvergedOn(service, "daemon-force", revision1, Set.of(a, b));
        assertTrue(Collections.disjoint(oldTasks, taskArns(runningTasks(service))),
                "a forced deployment replaces tasks even on the same revision");
    }

    @Test
    void unchangedDaemonServiceDoesNotChurnItsTasks() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-steady", REGION);
        service.registerContainerInstance("daemon-steady", null, List.of(), REGION);
        service.registerContainerInstance("daemon-steady", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-steady", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        Set<String> first = taskArns(runningTasks(service));

        service.reconcileServices();
        service.reconcileServices();
        service.reconcileServices();

        assertEquals(first, taskArns(allTasks(service)), "no task stopped or started once converged");
    }

    @Test
    void staleDaemonTaskStuckStoppingDelaysItsReplacement() {
        // AWS caps a DAEMON service's maximumPercent at 100: the old task has to be gone before its
        // replacement starts on that instance. A Docker teardown that fails leaves it STOPPING.
        EcsService service = newDockerModeServiceWhoseStopsFail();
        service.createCluster("daemon-slow", REGION);
        ContainerInstance a = service.registerContainerInstance("daemon-slow", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-slow", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        EcsTask old = runningTasks(service).getFirst();

        String revision2 = registerTaskDef(service).getTaskDefinitionArn();
        service.updateService("daemon-slow", "daemon-svc", "daemon-fam:2", null, null, REGION);
        service.reconcileServices();

        assertEquals("STOPPING", old.getLastStatus());
        assertEquals(List.of(old.getTaskArn()), List.copyOf(taskArns(allTasks(service))),
                "no replacement next to a daemon task still stopping");

        old.setLastStatus("STOPPED");
        service.reconcileServices();
        assertConvergedOn(service, "daemon-slow", revision2, Set.of(a));
    }

    @Test
    void currentDaemonTaskWinsItsInstanceOverAStaleOneThatWillNotStop() {
        // Map order decides which of two RUNNING tasks is seen first; build until the stale one is.
        for (int attempt = 0; attempt < 50; attempt++) {
            EcsService service = newDockerModeServiceWhoseStopsFail();
            service.createCluster("daemon-pair", REGION);
            ContainerInstance a = service.registerContainerInstance("daemon-pair", null, List.of(), REGION);
            registerTaskDef(service);
            service.createService("daemon-pair", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                    List.of(), null, null, "DAEMON", null, null, REGION);
            service.reconcileServices();
            EcsTask stale = runningTasks(service).getFirst();

            registerTaskDef(service);
            service.updateService("daemon-pair", "daemon-svc", "daemon-fam:2", null, null, REGION);
            ContainerInstance b = service.registerContainerInstance("daemon-pair", null, List.of(), REGION);
            service.reconcileServices();
            EcsTask current = runningTasks(service).getFirst();
            assertEquals(b.getContainerInstanceArn(), current.getContainerInstanceArn());

            // Both RUNNING on instance a.
            stale.setLastStatus("RUNNING");
            stale.setDesiredStatus("RUNNING");
            current.setContainerInstanceArn(a.getContainerInstanceArn());
            service.updateContainerInstancesState("daemon-pair", List.of(b.getContainerInstanceArn()), "DRAINING", REGION);
            if (!service.listTasks(null, null, null, null, REGION).getFirst().equals(stale.getTaskArn())) {
                continue;
            }

            service.reconcileServices();
            assertEquals("RUNNING", current.getLastStatus(), "the current task keeps the instance");
            assertEquals("STOPPING", stale.getLastStatus());
            assertEquals(1, service.describeServices("daemon-pair", List.of("daemon-svc"), REGION)
                    .getFirst().getRunningCount());
            return;
        }
        fail("never built the stale-first ordering");
    }

    @Test
    void daemonRolloutEmitsInProgressThenCompletedOnce() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newDockerModeServiceWhoseStopsFail(publisher);
        service.createCluster("daemon-events", REGION);
        service.registerContainerInstance("daemon-events", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-events", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        EcsTask old = runningTasks(service).getFirst();

        registerTaskDef(service);
        service.updateService("daemon-events", "daemon-svc", "daemon-fam:2", null, null, REGION);
        String deploymentId = service.describeServices("daemon-events", List.of("daemon-svc"), REGION)
                .getFirst().getDeploymentId();
        service.reconcileServices();

        // The stale task is stuck STOPPING, so the instance has no current daemon yet.
        assertEquals("STOPPING", old.getLastStatus());
        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                contains(deploymentId), eq(REGION));
        verify(publisher, never()).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                contains(deploymentId), eq(REGION));

        old.setLastStatus("STOPPED");
        service.reconcileServices();
        service.reconcileServices();
        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                contains(deploymentId), eq(REGION));
        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                contains(deploymentId), eq(REGION));
    }

    @Test
    void protectedStaleDaemonTaskDoesNotCompleteTheNewDeployment() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newDockerModeServiceWhoseStopsFail(publisher);
        service.createCluster("daemon-protected", REGION);
        service.registerContainerInstance("daemon-protected", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-protected", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        EcsTask old = runningTasks(service).getFirst();
        service.updateTaskProtection("daemon-protected", List.of(old.getTaskArn()), true, 60, REGION);

        registerTaskDef(service);
        service.updateService("daemon-protected", "daemon-svc", "daemon-fam:2", null, null, REGION);
        String deploymentId = service.describeServices("daemon-protected", List.of("daemon-svc"), REGION)
                .getFirst().getDeploymentId();
        service.reconcileServices();

        // The protected previous-deployment task keeps running and stays in runningCount,
        // but it is not the current deployment's coverage of the instance.
        assertEquals("RUNNING", old.getLastStatus());
        assertEquals(1, service.describeServices("daemon-protected", List.of("daemon-svc"), REGION)
                .getFirst().getRunningCount());
        verify(publisher, never()).emitDeploymentStateChange(any(), eq(deploymentId),
                eq("SERVICE_DEPLOYMENT_COMPLETED"), any(), eq(REGION));
        verify(publisher, times(1)).emitDeploymentStateChange(any(), eq(deploymentId),
                eq("SERVICE_DEPLOYMENT_IN_PROGRESS"), any(), eq(REGION));
    }

    @Test
    void daemonConvergingInOneTickStillAnnouncesInProgressBeforeCompleted() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newDockerModeServiceWhoseStopsFail(publisher);
        service.createCluster("daemon-one-tick", REGION);
        service.registerContainerInstance("daemon-one-tick", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-one-tick", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        service.reconcileServices();

        InOrder order = inOrder(publisher);
        order.verify(publisher).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                any(), eq(REGION));
        order.verify(publisher).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                any(), eq(REGION));
        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                any(), eq(REGION));
    }

    @Test
    void instanceRegisteredAfterVacuousCompletionDoesNotReannounceInProgress() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newDockerModeServiceWhoseStopsFail(publisher);
        service.createCluster("daemon-late", REGION);
        registerTaskDef(service);
        service.createService("daemon-late", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        service.registerContainerInstance("daemon-late", null, List.of(), REGION);
        service.reconcileServices();

        assertEquals(1, runningTasks(service).size());
        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                any(), eq(REGION));
        verify(publisher, never()).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                any(), eq(REGION));
    }

    @Test
    void failedLaunchAfterVacuousCompletionDoesNotAnnounceInProgress() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(true);
        when(manager.startTask(any(), any(), any(), anyString())).thenThrow(new RuntimeException("no docker"));
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(manager)
                .eventPublisher(publisher).build();
        service.createCluster("daemon-late-fail", REGION);
        registerTaskDef(service);
        service.createService("daemon-late-fail", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        service.registerContainerInstance("daemon-late-fail", null, List.of(), REGION);
        service.reconcileServices();

        verify(publisher, never()).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                any(), eq(REGION));
    }

    @Test
    void daemonTickRetainsTheConvergedRevisionForRollback() {
        EcsService service = newDockerModeServiceWhoseStopsFail(mock(EcsEventPublisher.class));
        service.createCluster("daemon-retain", REGION);
        service.registerContainerInstance("daemon-retain", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-retain", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();

        // The completion marker is set by this tick, so no later read may be needed to keep the revision.
        EcsServiceModel svc = service.describeServices("daemon-retain", List.of("daemon-svc"), REGION).getFirst();
        assertNotNull(svc.getLastSuccessfulServiceRevision());
    }

    @Test
    void launchTaggedWithANewerDeploymentDoesNotCompleteTheEvaluatedOne() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsContainerManager manager = mock(EcsContainerManager.class);
        when(manager.removeLeftoverContainers()).thenReturn(true);
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(manager)
                .eventPublisher(publisher).build();
        AtomicBoolean updated = new AtomicBoolean();
        when(manager.startTask(any(), any(), any(), anyString())).thenAnswer(inv -> {
            if (updated.compareAndSet(false, true)) {
                // A forced update lands during the first launch of the pass.
                service.updateService("daemon-race", "daemon-svc", null, null, null, null, true, REGION);
            }
            return new EcsTaskHandle(inv.<EcsTask>getArgument(0).getTaskArn(), Map.of("agent", "cid"), Map.of());
        });
        service.createCluster("daemon-race", REGION);
        service.registerContainerInstance("daemon-race", null, List.of(), REGION);
        service.registerContainerInstance("daemon-race", null, List.of(), REGION);
        registerTaskDef(service);
        service.createService("daemon-race", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        String evaluated = service.describeServices("daemon-race", List.of("daemon-svc"), REGION)
                .getFirst().getDeploymentId();
        service.reconcileServices();

        verify(publisher, never()).emitDeploymentStateChange(any(), eq(evaluated),
                eq("SERVICE_DEPLOYMENT_COMPLETED"), any(), eq(REGION));
    }

    @Test
    void daemonWithNoInstancesCompletesVacuously() {
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newMockModeService(publisher);
        service.createCluster("daemon-empty", REGION);
        registerTaskDef(service);
        service.createService("daemon-empty", "daemon-svc", "daemon-fam", 1, LaunchType.EC2,
                List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        service.reconcileServices();

        verify(publisher, times(1)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                any(), eq(REGION));
        verify(publisher, never()).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                any(), eq(REGION));
    }

    @Test
    void daemonIsRejectedForFargateAndForNonEcsDeploymentControllers() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster("daemon-reject", REGION);
        registerTaskDef(service);

        AwsException fargate = assertThrows(AwsException.class, () -> service.createService("daemon-reject",
                "s1", "daemon-fam", 1, LaunchType.FARGATE, List.of(), null, null, "DAEMON", null, null, REGION));
        assertEquals("InvalidParameterException", fargate.getErrorCode());

        AwsException external = assertThrows(AwsException.class, () -> service.createService("daemon-reject",
                "s2", "daemon-fam", 1, LaunchType.EC2, List.of(), null, null, "DAEMON", "EXTERNAL", null, REGION));
        assertEquals("InvalidParameterException", external.getErrorCode());
    }

    /** Exactly one live task per instance, each RUNNING the given revision on the current deployment. */
    private static void assertConvergedOn(EcsService service, String cluster, String taskDefinitionArn,
                                          Set<ContainerInstance> instances) {
        List<EcsTask> live = allTasks(service).stream()
                .filter(t -> !"STOPPED".equals(t.getLastStatus()))
                .toList();
        assertEquals(instances.stream().map(ContainerInstance::getContainerInstanceArn).collect(Collectors.toSet()),
                live.stream().map(EcsTask::getContainerInstanceArn).collect(Collectors.toSet()));
        assertEquals(instances.size(), live.size(), "one daemon task per instance");
        EcsServiceModel svc = service.describeServices(cluster, List.of("daemon-svc"), REGION).getFirst();
        for (EcsTask t : live) {
            assertEquals("RUNNING", t.getLastStatus());
            assertEquals(taskDefinitionArn, t.getTaskDefinitionArn());
            assertEquals(svc.getDeploymentId(), t.getDeploymentId());
        }
        assertEquals(taskDefinitionArn, svc.getTaskDefinition());
        assertEquals(instances.size(), svc.getRunningCount());
    }

    private static List<EcsTask> allTasks(EcsService service) {
        List<String> arns = new ArrayList<>(service.listTasks(null, null, null, null, REGION));
        arns.addAll(service.listTasks(null, null, "STOPPED", null, REGION));
        return service.describeTasks(null, arns, REGION);
    }

    private static Set<String> taskArns(List<EcsTask> tasks) {
        return tasks.stream().map(EcsTask::getTaskArn).collect(Collectors.toSet());
    }

    private static List<EcsTask> runningTasks(EcsService service) {
        return service.describeTasks(null, service.listTasks(null, null, null, null, REGION), REGION).stream()
                .filter(t -> "RUNNING".equals(t.getLastStatus()))
                .toList();
    }

    private static TaskDefinition registerTaskDef(EcsService service) {
        ContainerDefinition cd = new ContainerDefinition();
        cd.setName("agent");
        cd.setImage("agent:1");
        return service.registerTaskDefinition("daemon-fam", List.of(cd), null, null, null, null, null, List.of(), REGION);
    }

    private static EcsService newDockerModeServiceWhoseStopsFail() {
        return newDockerModeServiceWhoseStopsFail(null);
    }

    private static EcsService newDockerModeServiceWhoseStopsFail(EcsEventPublisher publisher) {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.removeLeftoverContainers()).thenReturn(true);
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(inv ->
                new EcsTaskHandle(inv.<EcsTask>getArgument(0).getTaskArn(), Map.of("agent", "cid"), Map.of()));
        when(containerManager.stopTaskAndCollectExitCodes(any()))
                .thenThrow(new RuntimeException("docker unavailable"));
        return EcsServiceFixtures.builder().dockerMode().containerManager(containerManager)
                .eventPublisher(publisher).build();
    }

    private static EcsService newMockModeService(EcsEventPublisher publisher) {
        return EcsServiceFixtures.builder().eventPublisher(publisher).build();
    }
}
