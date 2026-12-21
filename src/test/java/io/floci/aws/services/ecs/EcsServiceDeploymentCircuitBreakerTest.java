package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.Deployment;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.ServiceConnectServiceResource;
import io.floci.aws.services.ecs.model.ServiceDeployment;
import io.floci.aws.services.ecs.model.ServiceRevision;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The deployment circuit breaker, driven off the reconciler tick by tick. Tasks fail to start
 * through a container manager that throws, which is how a Docker launch failure surfaces: the
 * task comes back STOPPED without ever reaching RUNNING.
 */
class EcsServiceDeploymentCircuitBreakerTest {

    private static final String REGION = "us-east-1";

    /** Launch outcomes, consumed one per launch; empty means every launch fails. */
    private final Deque<Boolean> launches = new ArrayDeque<>();
    private boolean healthy;
    /** When set, the next launch is stopped by a user while its image is still pulling. */
    private boolean stopDuringPull;
    /** The Cloud Map side a service is built with; none unless a test sets one first. */
    private EcsServiceDiscoveryRegistrar discoveryRegistrar;
    private EcsService service;

    @Test
    void aDeploymentWhoseTasksNeverStartIsStoppedAtTheDefaultThreshold() {
        EcsService service = newService();
        String id = createService(service, "cb-fail", 1, breaker(true, false)).getDeploymentId();

        // desiredCount 1: 50% of 1 is below the floor, so the threshold is 3.
        service.reconcileServices();
        service.reconcileServices();
        ServiceDeployment twoDown = deploymentOf(service, "cb-fail", id);
        assertEquals("IN_PROGRESS", twoDown.getStatus(), "two failures are below a threshold of 3");
        assertNull(twoDown.getFinishedAt());

        service.reconcileServices();
        ServiceDeployment failed = deploymentOf(service, "cb-fail", id);
        assertEquals("STOP_REQUESTED", failed.getStatus());
        assertNull(failed.getFinishedAt());

        service.reconcileServices();
        failed = deploymentOf(service, "cb-fail", id);
        assertEquals("STOPPED", failed.getStatus(),
                "without rollback a failed deployment transitions through STOP_REQUESTED");
        assertNotNull(failed.getFinishedAt());
        assertNotNull(failed.getStoppedAt());
        assertEquals("The deployment circuit breaker detected a failure.", failed.getStatusReason());

        Deployment rollout = liveDeployment(service, "cb-fail");
        assertEquals("FAILED", rollout.getRolloutState());
        assertEquals("The deployment circuit breaker detected a failure.",
                rollout.getRolloutStateReason());
        assertEquals(3, rollout.getFailedTasks());

        assertTrue(service.listServiceDeployments("cb-fail", "cb-fail-cluster",
                List.of("IN_PROGRESS"), REGION).isEmpty(), "nothing is reported as rolling out");

        service.reconcileServices();
        service.reconcileServices();
        assertEquals(3, stoppedTasks(service).size(), "a failed deployment launches no more tasks");
        assertEquals("STOPPED", deploymentOf(service, "cb-fail", id).getStatus());
    }

    /** BOUNDED_PERCENT: 50% of 10 is 5, inside the 3..200 bounds, and stops mid-tick. */
    @Test
    void theDefaultThresholdIsHalfTheDesiredCount() {
        EcsService service = newService();
        String id = createService(service, "cb-ten", 10, breaker(true, false)).getDeploymentId();

        service.reconcileServices();

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-ten", id).getStatus());
        assertEquals(5, stoppedTasks(service).size(),
                "the launch that reaches the threshold is the last one");
        assertEquals(5, liveDeployment(service, "cb-ten").getFailedTasks());
    }

    /** 50% of 7 is 3.5, rounded up to 4. */
    @Test
    void aPercentThresholdIsRoundedUp() {
        EcsService service = newService();
        String id = createService(service, "cb-ceil", 7, breaker(true, false)).getDeploymentId();

        service.reconcileServices();

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-ceil", id).getStatus());
        assertEquals(4, liveDeployment(service, "cb-ceil").getFailedTasks());
    }

    /** 50% of 402 is 201, clamped to the 200 maximum. */
    @Test
    void aBoundedPercentThresholdIsCappedAt200() {
        EcsService service = newService();
        String id = createService(service, "cb-cap", 402, breaker(true, false)).getDeploymentId();

        service.reconcileServices();

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-cap", id).getStatus());
        assertEquals(200, liveDeployment(service, "cb-cap").getFailedTasks());
    }

    /** UNBOUNDED_PERCENT has no 200 cap: 100% of 201 is 201. */
    @Test
    void anUnboundedPercentThresholdCanExceed200() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("thresholdConfiguration", Map.of("type", "UNBOUNDED_PERCENT", "value", 100));
        String id = createService(service, "cb-unb", 201, breaker).getDeploymentId();

        service.reconcileServices();

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-unb", id).getStatus());
        assertEquals(201, liveDeployment(service, "cb-unb").getFailedTasks());
    }

    @Test
    void aCountThresholdIsUsedAsIs() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("thresholdConfiguration", Map.of("type", "COUNT", "value", 5));
        String id = createService(service, "cb-count", 2, breaker).getDeploymentId();

        service.reconcileServices();
        service.reconcileServices();
        assertEquals("IN_PROGRESS", deploymentOf(service, "cb-count", id).getStatus(),
                "four failures, and the bounded default for 2 would already have tripped at 3");

        service.reconcileServices();
        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-count", id).getStatus());
        assertEquals(5, stoppedTasks(service).size());
    }

    /** Without the circuit breaker ECS keeps trying, so the deployment stays in progress. */
    @Test
    void withTheCircuitBreakerOffTheDeploymentKeepsTrying() {
        EcsService service = newService();
        String id = createService(service, "cb-off", 1, breaker(false, false)).getDeploymentId();

        for (int i = 0; i < 10; i++) {
            service.reconcileServices();
        }

        ServiceDeployment deployment = deploymentOf(service, "cb-off", id);
        assertEquals("IN_PROGRESS", deployment.getStatus());
        assertNull(deployment.getFinishedAt());
        assertNull(deployment.getStatusReason());
        assertEquals("IN_PROGRESS", liveDeployment(service, "cb-off").getRolloutState());
        assertEquals(10, stoppedTasks(service).size(), "every tick tries again");
    }

    @Test
    void withNoDeploymentConfigurationTheDeploymentKeepsTrying() {
        EcsService service = newService();
        String id = createService(service, "cb-none", 1, null).getDeploymentId();

        for (int i = 0; i < 5; i++) {
            service.reconcileServices();
        }

        assertEquals("IN_PROGRESS", deploymentOf(service, "cb-none", id).getStatus());
        assertEquals("IN_PROGRESS", liveDeployment(service, "cb-none").getRolloutState());
    }

    @Test
    void anEnabledCloudWatchAlarmStopsTheDeploymentWithAReason() {
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("deployment-failure");
        alarm.setStateValue("ALARM");
        when(metricsService.describeAlarms(List.of("deployment-failure"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT), metricsService);
        EcsServiceModel model = createServiceWithDeploymentConfiguration(service, "cb-alarm", 1,
                Map.of("alarms", Map.of(
                "enable", true,
                "rollback", false,
                "alarmNames", List.of("deployment-failure"))));
        String id = model.getDeploymentId();

        service.reconcileServices();

        ServiceDeployment deployment = deploymentOf(service, "cb-alarm", id);
        assertEquals("STOP_REQUESTED", deployment.getStatus());
        assertTrue(deployment.getStatusReason().contains("deployment-failure"));
        assertEquals(List.of("deployment-failure"), deployment.getAlarmNames());
        assertEquals(List.of("deployment-failure"), deployment.getTriggeredAlarmNames());
        assertEquals("TRIGGERED", deployment.getAlarmStatus());
        assertTrue(stoppedTasks(service).isEmpty(), "an active alarm is checked before starting another task");

        service.reconcileServices();
        assertEquals("STOPPED", deploymentOf(service, "cb-alarm", id).getStatus());
    }

    @Test
    void updatedAlarmNamesMatchTheNamesReportedOnTheDeployment() {
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("new-alarm");
        alarm.setStateValue("ALARM");
        when(metricsService.describeAlarms(List.of("new-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT), metricsService);
        EcsServiceModel model = createServiceWithDeploymentConfiguration(service, "cb-alarm-update", 1,
                Map.of("alarms", Map.of("enable", true, "rollback", false,
                        "alarmNames", List.of("old-alarm"))));
        UpdateServiceRequest request = new UpdateServiceRequest();
        request.setCluster("cb-alarm-update-cluster");
        request.setService("cb-alarm-update");
        request.setDeploymentConfiguration(Map.of("alarms", Map.of("enable", true, "rollback", false,
                "alarmNames", List.of("new-alarm"))));
        service.updateService(request, REGION);

        service.reconcileServices();

        ServiceDeployment deployment = deploymentOf(service, "cb-alarm-update", model.getDeploymentId());
        assertEquals("STOP_REQUESTED", deployment.getStatus());
        assertEquals(List.of("new-alarm"), deployment.getAlarmNames());
        assertEquals(List.of("new-alarm"), deployment.getTriggeredAlarmNames());
    }

    @Test
    void anUpdateNamingATaskDefinitionThatDoesNotResolveChangesNothing() {
        EcsService service = newService();
        EcsServiceModel model = createService(service, "cb-unresolved", 1, null);
        UpdateServiceRequest request = new UpdateServiceRequest();
        request.setCluster("cb-unresolved-cluster");
        request.setService("cb-unresolved");
        request.setDesiredCount(3);
        request.setDeploymentConfiguration(Map.of("deploymentCircuitBreaker", breaker(true, false)));
        request.setTaskDefinition("cb-missing-fam");

        assertThrows(AwsException.class, () -> service.updateService(request, REGION));

        EcsServiceModel svc = service.serviceByArn(model.getServiceArn());
        assertEquals(1, svc.getDesiredCount());
        assertNull(svc.getDeploymentConfiguration());
    }

    /** A failed initial deployment has no successful revision to roll back to. */
    @Test
    void withRollbackOnAnInitialDeploymentEndsAsRollbackFailed() {
        EcsService service = newService();
        String id = createService(service, "cb-rb", 1, breaker(true, true)).getDeploymentId();

        for (int i = 0; i < 3; i++) {
            service.reconcileServices();
        }

        ServiceDeployment deployment = deploymentOf(service, "cb-rb", id);
        assertEquals("ROLLBACK_IN_PROGRESS", deployment.getStatus());
        assertNull(deployment.getStoppedAt());

        service.reconcileServices();
        deployment = deploymentOf(service, "cb-rb", id);
        assertEquals("ROLLBACK_FAILED", deployment.getStatus());
        assertNotNull(deployment.getFinishedAt());
        assertTrue(deployment.getStatusReason().contains("Rollback"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LATEST", "1.3.0"})
    void rollbackRestoresTheMostRecentSuccessfulRevision(String requestedVersion) {
        discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        EcsEventPublisher publisher = mock(EcsEventPublisher.class);
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT), null, publisher);
        healthy = true;
        String successfulDeploymentId = createServiceWithDeploymentConfiguration(service, "cb-rollback", 1,
                Map.of("deploymentCircuitBreaker", breaker(true, true)), requestedVersion).getDeploymentId();
        service.reconcileServices();
        service.reconcileServices();
        EcsTask original = runningTasks(service).getFirst();
        String originalTaskDefinition = service.serviceByArn(original.getOwningServiceArn()).getTaskDefinition();

        healthy = false;
        TaskDefinition broken = registerTaskDef(service, "cb-rollback-fam", "app:broken");
        String failedDeploymentId = service.updateService("cb-rollback-cluster", "cb-rollback",
                "cb-rollback-fam:" + broken.getRevision(), null, null, REGION).getDeploymentId();
        for (int i = 0; i < 3; i++) {
            service.reconcileServices();
        }

        ServiceDeployment rollingBack = deploymentOf(service, "cb-rollback", failedDeploymentId);
        assertEquals("ROLLBACK_IN_PROGRESS", rollingBack.getStatus());
        assertNotNull(rollingBack.getRollbackStartedAt());
        assertNotNull(rollingBack.getRollbackReason());
        assertEquals(originalTaskDefinition,
                service.serviceByArn(rollingBack.getServiceArn()).getTaskDefinition());
        assertEquals(requestedVersion, service.describeServices("cb-rollback-cluster", List.of("cb-rollback"), REGION)
                .getFirst().getPlatformVersion());
        ServiceRevision restoredRevision = service.describeServiceRevisions(
                List.of(rollingBack.getRollbackTargetServiceRevisionArn())).getFirst();
        assertEquals("LATEST".equals(requestedVersion) ? "1.4.0" : requestedVersion,
                restoredRevision.getPlatformVersion());
        assertEquals("IN_PROGRESS", liveDeployment(service, "cb-rollback").getRolloutState());
        assertEquals(deploymentOf(service, "cb-rollback", successfulDeploymentId)
                .getTargetServiceRevisionArn(), rollingBack.getRollbackTargetServiceRevisionArn());
        verify(publisher).emitDeploymentStateChange(any(), eq("SERVICE_DEPLOYMENT_FAILED"),
                anyString(), eq(REGION));
        verify(publisher).emitDeploymentStateChange(any(), eq("SERVICE_DEPLOYMENT_IN_PROGRESS"),
                argThat(reason -> reason.contains("rolling back to deployment " + successfulDeploymentId)),
                eq(REGION));

        service.reconcileServices();
        assertEquals("ROLLBACK_SUCCESSFUL",
                deploymentOf(service, "cb-rollback", failedDeploymentId).getStatus());
        assertEquals(List.of(original.getTaskArn()), runningTasks(service).stream().map(EcsTask::getTaskArn).toList());
        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-rollback", successfulDeploymentId).getStatus());
        assertEquals("COMPLETED", liveDeployment(service, "cb-rollback").getRolloutState());
        verify(publisher, times(2)).emitDeploymentStateChange(any(), any(), eq("SERVICE_DEPLOYMENT_COMPLETED"),
                argThat(reason -> reason.contains(successfulDeploymentId)), eq(REGION));
        // Neither revision has registries or endpoints: the rollback leaves the running task's registrations alone.
        verify(discoveryRegistrar, never()).reregisterTask(any(), any(), any(), any());
    }

    /**
     * A rollback restores the Service Connect configuration of the revision it returns to, and with
     * it the namespace ListServicesByNamespace lists the service under and the Cloud Map services
     * behind its endpoints. When another service took a discovery name meanwhile, the rollback goes
     * through without endpoints and drops the failed deployment's.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackRestoresTheServiceConnectEndpoints(boolean namesStillFree) {
        discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        String first = cloudMapNamespaceArn("first");
        String second = cloudMapNamespaceArn("second");
        when(discoveryRegistrar.namespaceArn("first", REGION)).thenReturn(first);
        when(discoveryRegistrar.namespaceArn("second", REGION)).thenReturn(second);
        List<ServiceConnectServiceResource> web = List.of(new ServiceConnectServiceResource("web",
                "arn:aws:servicediscovery:" + REGION + ":000000000000:service/srv-web"));
        List<ServiceConnectServiceResource> admin = List.of(new ServiceConnectServiceResource("admin",
                "arn:aws:servicediscovery:" + REGION + ":000000000000:service/srv-admin"));
        if (namesStillFree) {
            when(discoveryRegistrar.syncServiceConnectServices(any(), eq(List.of("web")), eq(first),
                    eq(REGION), any(), any())).thenReturn(web);
        } else {
            when(discoveryRegistrar.syncServiceConnectServices(any(), eq(List.of("web")), eq(first),
                    eq(REGION), any(), any())).thenReturn(web).thenThrow(new AwsException(
                    "InvalidParameterException", "SC service is already used by " + first, 400));
        }
        when(discoveryRegistrar.syncServiceConnectServices(any(), eq(List.of("admin")), eq(second),
                eq(REGION), any(), any())).thenReturn(admin);
        EcsService service = newService();
        healthy = true;
        service.createCluster("cb-connect-cluster", REGION);
        registerTaskDef(service, "cb-connect-fam", "app:1");
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster("cb-connect-cluster");
        request.setServiceName("cb-connect");
        request.setTaskDefinition("cb-connect-fam");
        request.setDesiredCount(1);
        request.setLaunchType(LaunchType.FARGATE);
        request.setDeploymentConfiguration(Map.of("deploymentCircuitBreaker", breaker(true, true)));
        request.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", "first",
                "services", List.of(Map.of("portName", "web"))));
        String serviceArn = service.createService(request, REGION).getServiceArn();
        service.reconcileServices();
        service.reconcileServices();
        String restoredTask = service.listTasks("cb-connect-cluster", null, null, null, REGION).getFirst();

        healthy = false;
        TaskDefinition broken = registerTaskDef(service, "cb-connect-fam", "app:broken");
        String failedId = service.updateService("cb-connect-cluster", "cb-connect",
                "cb-connect-fam:" + broken.getRevision(), null, null, null, false,
                Map.of("enabled", true, "namespace", "second", "services", List.of(Map.of("portName", "admin"))),
                REGION).getDeploymentId();
        assertEquals(List.of(serviceArn), service.listServicesByNamespace("second", null, null, REGION).arns());
        assertEquals(List.of(), service.listServicesByNamespace("first", null, null, REGION).arns());
        assertEquals(admin, liveDeployment(service, "cb-connect").getServiceConnectResources());
        for (int i = 0; i < 3; i++) {
            service.reconcileServices();
        }

        assertEquals("ROLLBACK_IN_PROGRESS", deploymentOf(service, "cb-connect", failedId).getStatus());
        assertEquals(List.of(serviceArn), service.listServicesByNamespace("first", null, null, REGION).arns());
        assertEquals(List.of(), service.listServicesByNamespace("second", null, null, REGION).arns());
        if (namesStillFree) {
            assertEquals(web, liveDeployment(service, "cb-connect").getServiceConnectResources());
        } else {
            assertEquals(List.of(), liveDeployment(service, "cb-connect").getServiceConnectResources());
            verify(discoveryRegistrar).syncServiceConnectServices(admin, List.of(), null, REGION, serviceArn,
                    "InvalidParameterException");
        }
        // The restored revision's task kept running: it registered again when UpdateService replaced its endpoints,
        // and once more in the endpoints the rollback restored.
        verify(discoveryRegistrar, times(2)).reregisterTask(argThat(task -> restoredTask.equals(task.getTaskArn())),
                argThat(svc -> serviceArn.equals(svc.getServiceArn())), any(), eq(REGION));
    }

    /**
     * The client aliases a request checked are let go of when it fails before the service is stored: a services store
     * refusing CreateService's write, or the write that settles the finished deployment UpdateService reads first.
     * Held on, they would refuse every later request for them.
     */
    @Test
    void aRequestFailingAfterItsClientAliasesWereCheckedLetsGoOfThem() {
        discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        when(discoveryRegistrar.namespaceArn("first", REGION)).thenReturn(cloudMapNamespaceArn("first"));
        FailingServicesStore store = new FailingServicesStore();
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT)
                .withStore("ecs-services.json", store));
        healthy = true;
        service.createCluster("cb-alias-cluster", REGION);
        registerTaskDef(service, "cb-alias-fam", "app:1");
        Map<String, Object> connect = Map.of("enabled", true, "namespace", "first",
                "services", List.of(Map.of("portName", "web")));
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster("cb-alias-cluster");
        request.setServiceName("cb-alias");
        request.setTaskDefinition("cb-alias-fam");
        request.setDesiredCount(0);
        request.setLaunchType(LaunchType.FARGATE);
        request.setServiceConnectConfiguration(connect);
        String serviceArn = "arn:aws:ecs:" + REGION + ":" + EcsServiceFixtures.ACCOUNT
                + ":service/cb-alias-cluster/cb-alias";

        store.failNextPut = true;
        assertThrows(IllegalStateException.class, () -> service.createService(request, REGION));
        verify(discoveryRegistrar).releaseClientAliases(serviceArn);

        service.createService(request, REGION);
        clearInvocations(discoveryRegistrar);
        store.failNextPut = true;
        assertThrows(IllegalStateException.class, () -> service.updateService("cb-alias-cluster", "cb-alias", null,
                null, null, null, false, connect, REGION));
        verify(discoveryRegistrar).releaseClientAliases(serviceArn);
    }

    /** A services store whose next write fails, as a full disk would make it. */
    private static final class FailingServicesStore extends InMemoryStorage<String, EcsServiceModel> {
        boolean failNextPut;

        @Override
        public synchronized void put(String key, EcsServiceModel value) {
            if (failNextPut) {
                failNextPut = false;
                throw new IllegalStateException("store refused the write");
            }
            super.put(key, value);
        }
    }

    private static String cloudMapNamespaceArn(String name) {
        return "arn:aws:servicediscovery:" + REGION + ":" + EcsServiceFixtures.ACCOUNT + ":namespace/ns-" + name;
    }

    @Test
    void rollbackKeepsTheCurrentDesiredCountAfterAScaleChange() {
        EcsService service = newService();
        healthy = true;
        createService(service, "cb-scale-rollback", 1, breaker(true, true));
        service.reconcileServices();
        service.updateService("cb-scale-rollback-cluster", "cb-scale-rollback", null, 2, null, REGION);
        service.reconcileServices();
        assertEquals(2, runningTasks(service).size());

        healthy = false;
        TaskDefinition broken = registerTaskDef(service, "cb-scale-rollback-fam", "app:broken");
        String failedId = service.updateService("cb-scale-rollback-cluster", "cb-scale-rollback",
                "cb-scale-rollback-fam:" + broken.getRevision(), null, null, REGION).getDeploymentId();
        for (int i = 0; i < 2; i++) {
            service.reconcileServices();
        }

        assertEquals("ROLLBACK_IN_PROGRESS", deploymentOf(service, "cb-scale-rollback", failedId).getStatus());
        assertEquals(2, service.serviceByArn(deploymentOf(service, "cb-scale-rollback", failedId)
                .getServiceArn()).getDesiredCount(),
                "rollback must retain the desired count set independently of the failed deployment");
        service.reconcileServices();
        assertEquals("ROLLBACK_SUCCESSFUL", deploymentOf(service, "cb-scale-rollback", failedId).getStatus());
    }

    @Test
    void rollbackWaitsUntilRunningTasksFromTheFailedRevisionAreDrained() {
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("rollback-drain-alarm");
        alarm.setStateValue("OK");
        when(metricsService.describeAlarms(List.of("rollback-drain-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT), metricsService);
        healthy = true;
        EcsServiceModel model = createService(service, "cb-drain", 2, breaker(true, true));
        model.setDeploymentConfiguration(Map.of(
                "deploymentCircuitBreaker", breaker(true, true),
                "alarms", Map.of("enable", true, "rollback", true,
                        "alarmNames", List.of("rollback-drain-alarm"))));
        service.reconcileServices();
        assertEquals(2, runningTasks(service).size());

        TaskDefinition next = registerTaskDef(service, "cb-drain-fam", "app:next");
        String failedId = service.updateService("cb-drain-cluster", "cb-drain",
                "cb-drain-fam:" + next.getRevision(), null, null, REGION).getDeploymentId();
        launches.addAll(List.of(true, false));
        service.reconcileServices();
        assertEquals(3, runningTasks(service).size(), "old tasks and one new-revision task are still running");

        alarm.setStateValue("ALARM");
        service.reconcileServices();
        assertEquals("ROLLBACK_IN_PROGRESS", deploymentOf(service, "cb-drain", failedId).getStatus());
        service.reconcileServices();
        assertEquals("ROLLBACK_IN_PROGRESS", deploymentOf(service, "cb-drain", failedId).getStatus(),
                "rollback remains active while a task from its failed revision is still draining");
        assertEquals(2, runningTasks(service).size());

        // The drained task's Docker stop runs off the reconciler thread; the rollback ends once it lands.
        await().atMost(Duration.ofSeconds(5)).until(() -> stoppedTasks(service).stream()
                .noneMatch(task -> "STOPPING".equals(task.getLastStatus())));
        service.reconcile();
        service.reconcileServices();
        assertEquals("ROLLBACK_SUCCESSFUL", deploymentOf(service, "cb-drain", failedId).getStatus());
    }

    /**
     * A rollback that restores other Service Connect endpoints registers the restored deployment's running tasks in
     * them, and not a task of the failed deployment still running until the scheduler drains it.
     */
    @Test
    void aRollbackRegistersOnlyTheRestoredDeploymentsTasksAgain() {
        discoveryRegistrar = mock(EcsServiceDiscoveryRegistrar.class);
        String namespace = cloudMapNamespaceArn("shop");
        when(discoveryRegistrar.namespaceArn("shop", REGION)).thenReturn(namespace);
        when(discoveryRegistrar.syncServiceConnectServices(any(), eq(List.of("web")), eq(namespace), eq(REGION),
                any(), any())).thenReturn(List.of(new ServiceConnectServiceResource("web",
                "arn:aws:servicediscovery:" + REGION + ":000000000000:service/srv-web")));
        when(discoveryRegistrar.syncServiceConnectServices(any(), eq(List.of("admin")), eq(namespace), eq(REGION),
                any(), any())).thenReturn(List.of(new ServiceConnectServiceResource("admin",
                "arn:aws:servicediscovery:" + REGION + ":000000000000:service/srv-admin")));
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("rollback-endpoints-alarm");
        alarm.setStateValue("OK");
        when(metricsService.describeAlarms(List.of("rollback-endpoints-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService service = newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT), metricsService);
        healthy = true;
        service.createCluster("cb-endpoints-cluster", REGION);
        registerTaskDef(service, "cb-endpoints-fam", "app:1");
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster("cb-endpoints-cluster");
        request.setServiceName("cb-endpoints");
        request.setTaskDefinition("cb-endpoints-fam");
        request.setDesiredCount(2);
        request.setLaunchType(LaunchType.FARGATE);
        request.setDeploymentConfiguration(Map.of("deploymentCircuitBreaker", breaker(true, true),
                "alarms", Map.of("enable", true, "rollback", true, "alarmNames", List.of("rollback-endpoints-alarm"))));
        request.setServiceConnectConfiguration(Map.of("enabled", true, "namespace", "shop",
                "services", List.of(Map.of("portName", "web"))));
        service.createService(request, REGION);
        service.reconcileServices();
        List<String> restoredTasks = runningTasks(service).stream().map(EcsTask::getTaskArn).toList();
        assertEquals(2, restoredTasks.size());

        TaskDefinition next = registerTaskDef(service, "cb-endpoints-fam", "app:next");
        service.updateService("cb-endpoints-cluster", "cb-endpoints", "cb-endpoints-fam:" + next.getRevision(),
                null, null, null, false, Map.of("enabled", true, "namespace", "shop",
                        "services", List.of(Map.of("portName", "admin"))), REGION);
        launches.addAll(List.of(true, false));
        service.reconcileServices();
        String failedTask = runningTasks(service).stream().map(EcsTask::getTaskArn)
                .filter(arn -> !restoredTasks.contains(arn)).findFirst().orElseThrow();
        clearInvocations(discoveryRegistrar);

        alarm.setStateValue("ALARM");
        service.reconcileServices();

        for (String restored : restoredTasks) {
            verify(discoveryRegistrar).reregisterTask(argThat(task -> restored.equals(task.getTaskArn())), any(),
                    any(), eq(REGION));
        }
        verify(discoveryRegistrar, never()).reregisterTask(argThat(task -> failedTask.equals(task.getTaskArn())),
                any(), any(), any());
    }

    /** Only a task that failed to start counts; one a user stopped while it pulled did not fail. */
    @Test
    void aTaskAUserStopsDuringItsPullIsNotAFailure() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("thresholdConfiguration", Map.of("type", "COUNT", "value", 1));
        healthy = true;
        stopDuringPull = true;
        String id = createService(service, "cb-user", 1, breaker).getDeploymentId();

        service.reconcileServices();

        EcsTask stopped = stoppedTasks(service).getFirst();
        assertEquals(EcsService.STOP_CODE_USER_INITIATED, stopped.getStopCode(),
                "precondition: the launch came back stopped by the user, not failed");
        assertEquals("IN_PROGRESS", deploymentOf(service, "cb-user", id).getStatus(),
                "a threshold of 1 would have tripped had it counted");
        assertEquals(0, liveDeployment(service, "cb-user").getFailedTasks());

        service.reconcileServices();
        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-user", id).getStatus());
    }

    @Test
    void aDeploymentThatStartsBelowTheThresholdSucceeds() {
        EcsService service = newService();
        String id = createService(service, "cb-late", 1, breaker(true, false)).getDeploymentId();

        service.reconcileServices();
        service.reconcileServices();
        healthy = true;
        service.reconcileServices();

        ServiceDeployment deployment = deploymentOf(service, "cb-late", id);
        assertEquals("SUCCESSFUL", deployment.getStatus());
        assertNull(deployment.getStoppedAt());
        assertNull(deployment.getStatusReason());
        assertEquals("COMPLETED", liveDeployment(service, "cb-late").getRolloutState());
    }

    /** resetOnHealthyTask defaults to true: only consecutive failures count. */
    @Test
    void aTaskThatStartsResetsTheFailureCount() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("thresholdConfiguration", Map.of("type", "COUNT", "value", 3));
        launches.addAll(List.of(false, false, true, false, false, true, true));
        String id = createService(service, "cb-reset", 3, breaker).getDeploymentId();

        service.reconcileServices();
        service.reconcileServices();
        service.reconcileServices();

        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-reset", id).getStatus(),
                "four failures in all, but never three in a row");
    }

    @Test
    void withoutResetOnHealthyTaskEveryFailureCounts() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("resetOnHealthyTask", false);
        breaker.put("thresholdConfiguration", Map.of("type", "COUNT", "value", 3));
        launches.addAll(List.of(false, false, true, false, false, true, true));
        String id = createService(service, "cb-cumul", 3, breaker).getDeploymentId();

        service.reconcileServices();
        service.reconcileServices();

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-cumul", id).getStatus(),
                "the third failure trips it although a task started in between");
    }

    /**
     * The breaker only watches a deployment in flight. One whose task came up has finished, even
     * unread, and replacements failing afterwards do not turn it into a failure.
     */
    @Test
    void aCompletedDeploymentIsNotFailedByLaterLaunchFailures() {
        EcsService service = newService();
        healthy = true;
        String id = createService(service, "cb-done", 1, breaker(true, false)).getDeploymentId();
        service.reconcileServices();

        healthy = false;
        EcsTask task = runningTasks(service).getFirst();
        service.stopTask("cb-done-cluster", task.getTaskArn(), "test kill", REGION);
        for (int i = 0; i < 4; i++) {
            service.reconcileServices();
        }

        ServiceDeployment deployment = deploymentOf(service, "cb-done", id);
        assertEquals("SUCCESSFUL", deployment.getStatus());
        assertNull(deployment.getStatusReason());
    }

    /**
     * A deployment can converge without a launch, here by scaling in to the task that did start.
     * The tick settles it all the same, so the failures that follow cannot count against it.
     */
    @Test
    void aDeploymentThatConvergesByScalingInIsNotFailedLater() {
        EcsService service = newService();
        Map<String, Object> breaker = breaker(true, false);
        breaker.put("thresholdConfiguration", Map.of("type", "COUNT", "value", 3));
        launches.addAll(List.of(true, false));
        String id = createService(service, "cb-scale", 2, breaker).getDeploymentId();
        service.reconcileServices();

        // No new deployment: a desired-count change rolls nothing.
        service.updateService("cb-scale-cluster", "cb-scale", null, 1, null, REGION);
        service.reconcileServices();

        EcsTask task = runningTasks(service).getFirst();
        service.stopTask("cb-scale-cluster", task.getTaskArn(), "test kill", REGION);
        for (int i = 0; i < 4; i++) {
            service.reconcileServices();
        }

        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-scale", id).getStatus());
    }

    /**
     * The realistic case: a good deployment, then an update to a revision that cannot start. The
     * update fails, the earlier deployment keeps its record and its task, and the next update
     * starts from scratch.
     */
    @Test
    void anUpdateThatCannotStartFailsWithoutTouchingTheDeploymentBeforeIt() {
        EcsService service = newService();
        healthy = true;
        String first = createService(service, "cb-upd", 1, breaker(true, false)).getDeploymentId();
        service.reconcileServices();
        EcsTask original = runningTasks(service).getFirst();

        healthy = false;
        TaskDefinition broken = registerTaskDef(service, "cb-upd-fam", "app:broken");
        String second = service.updateService("cb-upd-cluster", "cb-upd",
                "cb-upd-fam:" + broken.getRevision(), null, null, REGION).getDeploymentId();
        for (int i = 0; i < 3; i++) {
            service.reconcileServices();
        }

        assertEquals("STOP_REQUESTED", deploymentOf(service, "cb-upd", second).getStatus());
        service.reconcileServices();
        assertEquals("STOPPED", deploymentOf(service, "cb-upd", second).getStatus());
        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-upd", first).getStatus());
        assertEquals(List.of(original.getTaskArn()),
                runningTasks(service).stream().map(EcsTask::getTaskArn).toList(),
                "the previous revision's task keeps serving");

        healthy = true;
        TaskDefinition fixed = registerTaskDef(service, "cb-upd-fam", "app:fixed");
        String third = service.updateService("cb-upd-cluster", "cb-upd",
                "cb-upd-fam:" + fixed.getRevision(), null, null, REGION).getDeploymentId();
        service.reconcileServices();

        assertEquals("SUCCESSFUL", deploymentOf(service, "cb-upd", third).getStatus(),
                "a new deployment is not held back by the failed one before it");
        ServiceDeployment failed = deploymentOf(service, "cb-upd", second);
        assertEquals("STOPPED", failed.getStatus());
        assertTrue(failed.getStatusReason().contains("circuit breaker"),
                "superseding it later does not rewrite why it ended; was: " + failed.getStatusReason());
    }

    /**
     * Services persist across a restart but deployment records live only in memory. The failed
     * deployment must stay halted anyway, or the reconciler retries its tasks forever with no
     * record left to count them against.
     */
    @Test
    void aFailedDeploymentStaysHaltedAcrossARestart() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT);
        EcsService before = newService(storage);
        createService(before, "cb-restart", 1, breaker(true, false));
        for (int i = 0; i < 3; i++) {
            before.reconcileServices();
        }
        assertEquals(3, stoppedTasks(before).size());

        EcsService after = newService(storage);
        after.reconcileServices();
        after.reconcileServices();

        assertTrue(stoppedTasks(after).isEmpty(), "a restart does not resume a failed deployment");
        assertEquals("FAILED", liveDeployment(after, "cb-restart").getRolloutState());
    }

    @Test
    void anAlarmStillFailsAnInProgressDeploymentAfterARestart() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT);
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("restart-alarm");
        alarm.setStateValue("ALARM");
        when(metricsService.describeAlarms(List.of("restart-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService before = newService(storage, metricsService);
        EcsServiceModel model = createServiceWithDeploymentConfiguration(before, "cb-alarm-restart", 1,
                Map.of("alarms", Map.of("enable", true, "rollback", false,
                        "alarmNames", List.of("restart-alarm"))));

        EcsService after = newService(storage, metricsService);
        after.reconcileServices();

        ServiceDeployment deployment = deploymentOf(after, "cb-alarm-restart", model.getDeploymentId());
        assertEquals("STOP_REQUESTED", deployment.getStatus());
        assertTrue(deployment.getStatusReason().contains("restart-alarm"));
        assertTrue(stoppedTasks(after).isEmpty(), "the alarm is checked before a task starts after restart");
        after.reconcileServices();
        assertEquals("STOPPED", deploymentOf(after, "cb-alarm-restart", model.getDeploymentId()).getStatus());
    }

    @Test
    void aCompletedDeploymentIsNotFailedByAnAlarmAfterARestart() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT);
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("completed-restart-alarm");
        alarm.setStateValue("OK");
        when(metricsService.describeAlarms(List.of("completed-restart-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService before = newService(storage, metricsService);
        healthy = true;
        EcsServiceModel model = createServiceWithDeploymentConfiguration(before, "cb-completed-restart", 1,
                Map.of("alarms", Map.of("enable", true, "rollback", true,
                        "alarmNames", List.of("completed-restart-alarm"))));
        before.reconcileServices();
        assertEquals(model.getDeploymentId(), model.getLastSettledDeploymentId());

        alarm.setStateValue("ALARM");
        EcsService after = newService(storage, metricsService);
        after.reconcileServices();

        EcsServiceModel restarted = after.serviceByArn(model.getServiceArn());
        assertEquals(model.getDeploymentId(), restarted.getLastSettledDeploymentId());
        assertNull(restarted.getFailedDeploymentId(), "a completed deployment is not reclassified by a later alarm");
        assertEquals("COMPLETED", liveDeployment(after, "cb-completed-restart").getRolloutState());
    }

    @ParameterizedTest
    @CsvSource({"LATEST,false,LATEST", "1.3.0,false,1.3.0", "LATEST,true,1.4.0", "1.3.0,true,1.3.0"})
    void aRollbackAfterRestartUsesThePersistedSuccessfulRevision(String requestedVersion, boolean legacy,
                                                                String expectedVersion) {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT);
        CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("restart-rollback-alarm");
        alarm.setStateValue("OK");
        when(metricsService.describeAlarms(List.of("restart-rollback-alarm"), null, REGION))
                .thenReturn(List.of(alarm));
        EcsService before = newService(storage, metricsService);
        healthy = true;
        EcsServiceModel model = createServiceWithDeploymentConfiguration(before, "cb-rollback-restart", 1,
                Map.of("alarms", Map.of("enable", true, "rollback", true,
                        "alarmNames", List.of("restart-rollback-alarm"))), requestedVersion);
        before.reconcileServices();
        String successfulTaskDefinition = model.getTaskDefinition();
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode snapshot = mapper.valueToTree(model.getLastSuccessfulServiceRevision());
        if (legacy) {
            snapshot.remove("requestedPlatformVersion");
        }
        model.setLastSuccessfulServiceRevision(mapper.treeToValue(snapshot, ServiceRevision.class));

        TaskDefinition next = registerTaskDef(before, "cb-rollback-restart-fam", "app:next");
        String failedId = before.updateService("cb-rollback-restart-cluster", "cb-rollback-restart",
                "cb-rollback-restart-fam:" + next.getRevision(), null, null, REGION).getDeploymentId();
        alarm.setStateValue("ALARM");
        EcsService after = newService(storage, metricsService);
        after.reconcileServices();

        ServiceDeployment failed = deploymentOf(after, "cb-rollback-restart", failedId);
        assertEquals("ROLLBACK_IN_PROGRESS", failed.getStatus());
        assertEquals(successfulTaskDefinition, after.serviceByArn(model.getServiceArn()).getTaskDefinition());
        assertEquals(expectedVersion, after.describeServices("cb-rollback-restart-cluster",
                List.of("cb-rollback-restart"), REGION).getFirst().getPlatformVersion());
        ServiceRevision recoveredRevision = after.describeServiceRevisions(
                List.of(failed.getTargetServiceRevisionArn())).getFirst();
        assertEquals(1, recoveredRevision.getContainerImages().size(),
                "the recovered revision keeps its container image details");

        after.reconcileServices();
        after.reconcileServices();
        assertEquals("ROLLBACK_SUCCESSFUL", deploymentOf(after, "cb-rollback-restart", failedId).getStatus());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static Map<String, Object> breaker(boolean enable, boolean rollback) {
        Map<String, Object> breaker = new HashMap<>();
        breaker.put("enable", enable);
        breaker.put("rollback", rollback);
        return breaker;
    }

    private static EcsServiceModel createService(EcsService service, String name, int desiredCount,
                                                 Map<String, Object> circuitBreaker) {
        Map<String, Object> deploymentConfiguration = circuitBreaker == null ? null
                : Map.of("deploymentCircuitBreaker", circuitBreaker);
        return createServiceWithDeploymentConfiguration(service, name, desiredCount, deploymentConfiguration);
    }

    private static EcsServiceModel createServiceWithDeploymentConfiguration(EcsService service, String name,
                                                                            int desiredCount,
                                                                            Map<String, Object> deploymentConfiguration) {
        return createServiceWithDeploymentConfiguration(service, name, desiredCount, deploymentConfiguration, null);
    }

    private static EcsServiceModel createServiceWithDeploymentConfiguration(EcsService service, String name,
                                                                            int desiredCount,
                                                                            Map<String, Object> deploymentConfiguration,
                                                                            String platformVersion) {
        service.createCluster(name + "-cluster", REGION);
        registerTaskDef(service, name + "-fam", "app:1");
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(name + "-cluster");
        request.setServiceName(name);
        request.setTaskDefinition(name + "-fam");
        request.setDesiredCount(desiredCount);
        request.setLaunchType(LaunchType.FARGATE);
        request.setPlatformVersion(platformVersion);
        request.setDeploymentConfiguration(deploymentConfiguration);
        return service.createService(request, REGION);
    }

    /** The deployment carrying {@code deploymentId}, found by the task set id in its revision ARN. */
    private static ServiceDeployment deploymentOf(EcsService service, String name, String deploymentId) {
        String taskSetId = deploymentId.substring(deploymentId.indexOf('/') + 1);
        return service.listServiceDeploymentsDetailed(name, name + "-cluster", null, REGION).stream()
                .filter(d -> d.getTargetServiceRevisionArn() != null
                        && d.getTargetServiceRevisionArn().endsWith("/" + taskSetId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no deployment for " + deploymentId));
    }

    private static Deployment liveDeployment(EcsService service, String name) {
        EcsServiceModel svc = service.serviceByArn(
                service.describeServices(name + "-cluster", List.of(name), REGION)
                        .getFirst().getServiceArn());
        return service.deploymentsFor(svc).getFirst();
    }

    private static List<EcsTask> runningTasks(EcsService service) {
        return service.describeTasks(null, service.listTasks(null, null, null, null, REGION), REGION)
                .stream().filter(t -> "RUNNING".equals(t.getLastStatus())).toList();
    }

    private static List<EcsTask> stoppedTasks(EcsService service) {
        return service.describeTasks(null, service.listTasks(null, null, "STOPPED", null, REGION), REGION);
    }

    private static TaskDefinition registerTaskDef(EcsService service, String family, String image) {
        ContainerDefinition cd = new ContainerDefinition();
        cd.setName("app");
        cd.setImage(image);
        return service.registerTaskDefinition(family, List.of(cd), null, null, null,
                null, null, List.of(), REGION);
    }

    /** Docker mode over a container manager whose launches succeed or throw as the test says. */
    private EcsService newService() {
        return newService(new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT));
    }

    /** A service over {@code storage}; a second one over the same storage is a restart. */
    private EcsService newService(InMemoryStorageFactory storage) {
        return newService(storage, null);
    }

    private EcsService newService(InMemoryStorageFactory storage, CloudWatchMetricsService metricsService) {
        return newService(storage, metricsService, null);
    }

    private EcsService newService(InMemoryStorageFactory storage, CloudWatchMetricsService metricsService,
                                  EcsEventPublisher eventPublisher) {
        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.stopTaskAndCollectExitCodes(any())).thenAnswer(invocation -> {
            EcsTaskHandle handle = invocation.getArgument(0);
            handle.getContainerIds().keySet().forEach(handle::recordContainerRemoved);
            return Map.of("app", 0);
        });
        when(containerManager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> {
            Boolean scripted = launches.poll();
            if (scripted != null ? !scripted : !healthy) {
                throw new RuntimeException("CannotPullContainerError: image not found");
            }
            EcsTask task = invocation.getArgument(0);
            if (stopDuringPull) {
                stopDuringPull = false;
                service.stopTask(null, task.getTaskArn(), "user stop", REGION);
            }
            return new EcsTaskHandle(task.getTaskArn(), Map.of("app", "docker-id"), Map.of());
        });
        service = EcsServiceFixtures.builder()
                .containerManager(containerManager)
                .storageFactory(storage)
                .cloudWatchMetricsService(metricsService)
                .eventPublisher(eventPublisher)
                .discoveryRegistrar(discoveryRegistrar)
                .dockerMode()
                .build();
        return service;
    }
}
