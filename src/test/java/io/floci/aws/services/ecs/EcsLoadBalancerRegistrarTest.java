package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Component test for {@link EcsLoadBalancerRegistrar}: drives the register/deregister
 * logic directly with a synthetic task and a real {@link ElbV2Service}, since ECS runs
 * in mock mode (no Docker containers) under {@code @QuarkusTest}.
 */
@QuarkusTest
class EcsLoadBalancerRegistrarTest {

    private static final String REGION = "us-east-1";

    @Inject
    EcsLoadBalancerRegistrar registrar;

    @InjectSpy
    ElbV2Service elbV2Service;

    @InjectSpy
    EcsContainerManager containerManager;

    @Inject
    Ec2InstancePorts instancePorts;

    private String createTargetGroup(String name) {
        return createTargetGroup(name, "ip");
    }

    /** A target group whose deregistered targets leave at once, so a test sees only what ECS changed. */
    private String createTargetGroup(String name, String targetType) {
        return createTargetGroup(name, targetType, "0");
    }

    /** A target group whose stored {@code deregistrationDelay} seconds drain targets, or AWS's default when null. */
    private String createTargetGroup(String name, String targetType, String deregistrationDelay) {
        TargetGroup tg = elbV2Service.createTargetGroup(REGION, name, "HTTP", "HTTP1",
                8080, "vpc-regtest", targetType,
                null, null, true, null, null, null, null, null, null, null, Map.of());
        if (deregistrationDelay != null) {
            elbV2Service.getTargetGroup(REGION, tg.getTargetGroupArn()).getAttributes()
                    .put("deregistration_delay.timeout_seconds", deregistrationDelay);
        }
        return tg.getTargetGroupArn();
    }

    private EcsTask taskWithContainer(String containerName, int containerPort, int hostPort) {
        Container container = new Container();
        container.setName(containerName);
        container.setNetworkBindings(List.of(
                new NetworkBinding("0.0.0.0", containerPort, hostPort, "tcp")));
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:" + REGION + ":000000000000:task/c/" + UUID.randomUUID());
        task.setGroup("regtest-svc");
        task.setContainers(List.of(container));
        return task;
    }

    private EcsServiceModel serviceWithLb(String tgArn, String containerName, int containerPort) {
        EcsLoadBalancer lb = new EcsLoadBalancer();
        lb.setTargetGroupArn(tgArn);
        lb.setContainerName(containerName);
        lb.setContainerPort(containerPort);
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceName("regtest-svc");
        svc.setLoadBalancers(List.of(lb));
        return svc;
    }

    /** A task serving container port 8080 of {@code web}, and the service that balances it through a target group. */
    private record ServedTask(EcsTask task, EcsServiceModel service) {}

    /** Registers a task serving web:8080 on {@code hostPort} through {@code tgArn}, as starting it does. */
    private ServedTask registerTask(String tgArn, int hostPort) {
        ServedTask served = new ServedTask(taskWithContainer("web", 8080, hostPort), serviceWithLb(tgArn, "web", 8080));
        registrar.registerTask(served.task(), served.service(), REGION);
        return served;
    }

    private Duration deregisterTask(ServedTask served) {
        return registrar.deregisterTask(served.task(), served.service(), REGION);
    }

    /** Runs the eviction of a new task serving web:8080 on {@code hostPort} at {@code address} in {@code tgArn}. */
    private void evictAt(String tgArn, int hostPort, EcsTaskAddress address) {
        registrar.evictUnrecordedTargets(taskWithContainer("web", 8080, hostPort), List.of(tgArn), List.of(address),
                REGION);
    }

    private void assertDraining(String tgArn) {
        assertEquals("draining", elbV2Service.describeTargetHealth(REGION, tgArn, null).getFirst().getState());
    }

    @Test
    void registerThenDeregisterTaskContainer() {
        String tgArn = createTargetGroup("reg-tg-1");

        ServedTask served = registerTask(tgArn, 34567);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size(), "one target should be registered");
        // ECS containers are reached at 127.0.0.1:<hostPort> in native mode.
        assertEquals("127.0.0.1", health.get(0).getTarget().getId());
        assertEquals(34567, health.get(0).getTarget().getPort());

        deregisterTask(served);
        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "target should be deregistered");
    }

    @Test
    void deregisterTaskReportsTheLongestDeregistrationDelayOfItsTargetGroups() {
        String defaultTg = createTargetGroup("reg-tg-drain-default", "ip", null);
        String shortTg = createTargetGroup("reg-tg-drain-short", "ip", "3");
        ServedTask served = registerTask(shortTg, 34600);

        assertEquals(Duration.ofSeconds(3), deregisterTask(served));
        // The load balancer drains the target for the same delay the task waits out before it stops.
        assertDraining(shortTg);

        EcsServiceModel both = serviceWithLb(shortTg, "web", 8080);
        EcsLoadBalancer second = new EcsLoadBalancer();
        second.setTargetGroupArn(defaultTg);
        second.setContainerName("web");
        second.setContainerPort(8080);
        both.setLoadBalancers(List.of(both.getLoadBalancers().getFirst(), second));
        ServedTask inBoth = new ServedTask(served.task(), both);
        registrar.registerTask(inBoth.task(), both, REGION);
        assertEquals(Duration.ofSeconds(300), deregisterTask(inBoth));
        assertEquals(Duration.ZERO, deregisterTask(inBoth), "nothing left to deregister");
    }

    /** A task waits as long as the load balancer drains its target, whatever value the attribute holds. */
    @ParameterizedTest
    @CsvSource({"reg-tg-drain-day, 86400, 3600", "reg-tg-drain-negative, -5, 0", "reg-tg-drain-word, soon, 0"})
    void deregisterTaskWaitsAsLongAsItsTargetDrains(String name, String delay, long seconds) {
        ServedTask served = registerTask(createTargetGroup(name, "ip", delay), 34650);

        assertEquals(Duration.ofSeconds(seconds), deregisterTask(served));
    }

    @Test
    void targetsHealthyIsFalseUntilEveryRecordedTargetPassesItsHealthCheck() {
        String tgArn = createTargetGroup("reg-tg-health");
        EcsTask task = taskWithContainer("web", 8080, 34700);
        EcsTask unregistered = taskWithContainer("web", 8080, 34701);
        registrar.registerTask(task, serviceWithLb(tgArn, "web", 8080), REGION);

        assertTrue(registrar.targetsHealthy(unregistered), "a task that registered nothing has nothing to wait for");
        assertFalse(registrar.targetsHealthy(task), "a freshly registered target is still in initial health");

        TargetHealth healthy = new TargetHealth();
        healthy.setState("healthy");
        doReturn(List.of(healthy)).when(elbV2Service).describeTargetHealth(eq(REGION), eq(tgArn), any());
        assertTrue(registrar.targetsHealthy(task));
    }

    @Test
    void targetsHealthyIsFalseWhenTheTargetsFailedToRegisterOrTheirHealthCannotBeRead() {
        String tgArn = createTargetGroup("reg-tg-health-unknown");
        EcsTask failed = taskWithContainer("web", 8080, 34800);
        doThrow(new IllegalStateException("registration refused"))
                .when(elbV2Service).registerTargets(eq(REGION), eq(tgArn), any());
        registrar.registerTask(failed, serviceWithLb(tgArn, "web", 8080), REGION);
        assertFalse(registrar.targetsHealthy(failed), "a target that never registered never turns healthy");

        String readTg = createTargetGroup("reg-tg-health-unread");
        EcsTask unread = taskWithContainer("web", 8080, 34801);
        registrar.registerTask(unread, serviceWithLb(readTg, "web", 8080), REGION);
        doThrow(new IllegalStateException("health unavailable"))
                .when(elbV2Service).describeTargetHealth(eq(REGION), eq(readTg), any());
        assertFalse(registrar.targetsHealthy(unread));
    }

    @Test
    void awsvpcInContainerShapedBindingRegistersContainerPort() {
        // In-container mode, awsvpc tasks are expose-only: resolveNetworkBindings
        // reports hostPort == containerPort and the registrar must register that
        // port (reachable at containerIP:containerPort). The dynamic-host-port
        // shape of native mode is covered by registerThenDeregisterTaskContainer.
        String tgArn = createTargetGroup("reg-tg-awsvpc");
        EcsTask task = taskWithContainer("web", 80, 80);
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 80);

        registrar.registerTask(task, svc, REGION);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size(), "one target should be registered");
        assertEquals(80, health.get(0).getTarget().getPort());

        registrar.deregisterTask(task, svc, REGION);
    }

    @Test
    void publishedAwsvpcBindingRegistersTheContainerPortAtTheDockerNetworkAddress() {
        String tgArn = createTargetGroup("reg-tg-published-awsvpc");
        EcsTask task = taskWithContainer("web", 80, 32781);
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 80);
        doReturn("172.18.0.7").when(containerManager).resolveContainerHost(task.getContainers().getFirst());

        registrar.registerTask(task, svc, REGION);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size());
        assertEquals("172.18.0.7", health.getFirst().getTarget().getId());
        assertEquals(80, health.getFirst().getTarget().getPort());

        registrar.deregisterTask(task, svc, REGION);
        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty());
    }

    @Test
    void serviceWithoutLoadBalancersRegistersNothing() {
        String tgArn = createTargetGroup("reg-tg-2");
        EcsTask task = taskWithContainer("web", 8080, 40000);
        EcsServiceModel svc = new EcsServiceModel();   // no loadBalancers
        svc.setServiceName("regtest-svc");

        registrar.registerTask(task, svc, REGION);
        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "no loadBalancers block -> no target registered");
    }

    @Test
    void containerPortMismatchRegistersNothing() {
        String tgArn = createTargetGroup("reg-tg-3");
        // task container exposes 8080, but the loadBalancers block points at 9999
        EcsTask task = taskWithContainer("web", 8080, 41000);
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 9999);

        registrar.registerTask(task, svc, REGION);
        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "no network binding for the declared containerPort -> no target");
    }

    @Test
    void releaseRecordedTargetsKeepsATargetRegisteredByHand() {
        String tgArn = createTargetGroup("reg-tg-stale");
        registrar.registerTask(taskWithContainer("web", 8080, 34567), serviceWithLb(tgArn, "web", 8080), REGION);
        elbV2Service.registerTargets(REGION, tgArn, List.of(target("172.18.0.7", 8080)));

        registrar.releaseRecordedTargets();

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size(), "only the target registered by hand should survive");
        assertEquals("172.18.0.7", health.get(0).getTarget().getId());
    }

    @Test
    void deregisterTaskRemovesTheTargetItRecordedEvenAfterTheBindingChanged() {
        String tgArn = createTargetGroup("reg-tg-recorded");
        ServedTask served = registerTask(tgArn, 35000);
        served.task().getContainers().getFirst().setNetworkBindings(List.of(
                new NetworkBinding("0.0.0.0", 8080, 36000, "tcp")));

        deregisterTask(served);

        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "the recorded target should be deregistered");
    }

    @Test
    void releaseRecordedTargetsToleratesADeletedTargetGroup() {
        String tgArn = createTargetGroup("reg-tg-gone");
        EcsTask task = taskWithContainer("web", 8080, 37000);
        registrar.registerTask(task, serviceWithLb(tgArn, "web", 8080), REGION);
        elbV2Service.deleteTargetGroup(REGION, tgArn);

        registrar.releaseRecordedTargets();
    }

    @Test
    void releaseRecordedTargetsReleasesATargetWhoseRegistrationWasCutShort() {
        String tgArn = createTargetGroup("reg-tg-killed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new ProcessKilled();
        }).when(elbV2Service).registerTargets(eq(REGION), eq(tgArn), any());

        assertThrows(ProcessKilled.class, () -> registrar.registerTask(
                taskWithContainer("web", 8080, 38000), serviceWithLb(tgArn, "web", 8080), REGION));
        registrar.releaseRecordedTargets();

        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "a target registered just before the process died should be released");
    }

    @Test
    void aTargetAlreadyAtTheTasksAddressIsAdoptedAndRemovedWhenTheTaskStops() {
        // Left by a task of a run that kept no record: the next task to take the address adopts it.
        String tgArn = createTargetGroup("reg-tg-preexisting");
        elbV2Service.registerTargets(REGION, tgArn, List.of(target("127.0.0.1", 39000)));

        ServedTask served = registerTask(tgArn, 39000);
        assertEquals(1, elbV2Service.describeTargetHealth(REGION, tgArn, null).size());
        deregisterTask(served);

        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty(),
                "the target at the stopped task's address should be deregistered");
    }

    @Test
    void evictUnrecordedTargetsRemovesAStaleTargetAtTheTasksAddressFromEveryGroup() {
        String alphaTg = createTargetGroup("reg-tg-evict-alpha");
        String betaTg = createTargetGroup("reg-tg-evict-beta");
        elbV2Service.registerTargets(REGION, alphaTg, List.of(target("172.19.0.4", 8080), target("172.19.0.3", 8080)));
        elbV2Service.registerTargets(REGION, betaTg, List.of(target("172.19.0.4", 8080)));
        EcsTask betaTask = taskWithContainer("web", 8080, 8080);

        registrar.evictUnrecordedTargets(betaTask, List.of(alphaTg, betaTg),
                List.of(new EcsTaskAddress("172.19.0.4", 8080)), REGION);

        List<TargetHealth> alpha = elbV2Service.describeTargetHealth(REGION, alphaTg, null);
        assertEquals(1, alpha.size(), "only the target at another address should stay in alpha's group");
        assertEquals("172.19.0.3", alpha.get(0).getTarget().getId());
        assertTrue(elbV2Service.describeTargetHealth(REGION, betaTg, null).isEmpty(),
                "a target at the task's address and port should be evicted");
    }

    @Test
    void evictUnrecordedTargetsLeavesADrainingTargetToDrain() {
        String tgArn = createTargetGroup("reg-tg-evict-draining", "ip", "60");
        List<TargetDescription> draining = List.of(target("172.19.0.6", 8080));
        elbV2Service.registerTargets(REGION, tgArn, draining);
        elbV2Service.deregisterTargets(REGION, tgArn, draining);

        evictAt(tgArn, 8080, new EcsTaskAddress("172.19.0.6", 8080));

        verify(elbV2Service, times(1)).deregisterTargets(eq(REGION), eq(tgArn), any());
        assertDraining(tgArn);
    }

    @Test
    void evictUnrecordedTargetsKeepsATargetOnAPortTheTaskDoesNotServe() {
        String tgArn = createTargetGroup("reg-tg-evict-port");
        elbV2Service.registerTargets(REGION, tgArn, List.of(target("172.19.0.5", 8080), target("172.19.0.5", 9000)));

        evictAt(tgArn, 8080, new EcsTaskAddress("172.19.0.5", 8080));

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size(), "the target on a port the task does not serve should stay");
        assertEquals(9000, health.get(0).getTarget().getPort());
    }

    @Test
    void evictUnrecordedTargetsKeepsATargetALiveTaskRecorded() {
        String tgArn = createTargetGroup("reg-tg-evict-recorded");
        EcsTask owner = taskWithContainer("web", 8080, 40000);
        registrar.registerTask(owner, serviceWithLb(tgArn, "web", 8080), REGION);
        EcsTask other = taskWithContainer("web", 8080, 40000);

        registrar.evictUnrecordedTargets(other, List.of(tgArn),
                List.of(EcsTaskAddress.of("127.0.0.1", 40000)), REGION);

        assertEquals(1, elbV2Service.describeTargetHealth(REGION, tgArn, null).size(),
                "a target a live task recorded should stay");
        registrar.deregisterTask(owner, serviceWithLb(tgArn, "web", 8080), REGION);
    }

    @Test
    void evictUnrecordedTargetsMatchesALoopbackAddressOnlyByItsHostPort() {
        String tgArn = createTargetGroup("reg-tg-evict-loopback");
        elbV2Service.registerTargets(REGION, tgArn, List.of(target("127.0.0.1", 41000), target("127.0.0.1", 41001)));

        evictAt(tgArn, 41000, EcsTaskAddress.of("127.0.0.1", 41000));

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size(), "the loopback target on another host port should stay");
        assertEquals(41001, health.get(0).getTarget().getPort());
    }

    @Test
    void evictUnrecordedTargetsToleratesADeletedTargetGroup() {
        String tgArn = createTargetGroup("reg-tg-evict-gone");
        elbV2Service.deleteTargetGroup(REGION, tgArn);

        evictAt(tgArn, 42000, new EcsTaskAddress("172.19.0.9", 8080));
    }

    @Test
    void instanceTargetGroupGetsTheContainerInstanceIdOnTheHostPort() {
        String tgArn = createTargetGroup("reg-tg-instance", "instance");
        EcsTask task = taskWithContainer("web", 8080, 34800);
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 8080);

        registrar.registerTask(task, svc, "i-0abc1234def567890", REGION);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size());
        assertEquals("i-0abc1234def567890", health.get(0).getTarget().getId());
        assertEquals(34800, health.get(0).getTarget().getPort());
        assertEquals(new Ec2InstancePorts.Endpoint("127.0.0.1", 34800),
                instancePorts.find("000000000000", "i-0abc1234def567890", 34800).orElseThrow());

        registrar.deregisterTask(task, svc, REGION);
        assertTrue(elbV2Service.describeTargetHealth(REGION, tgArn, null).isEmpty());
        assertTrue(instancePorts.isBound("000000000000", "i-0abc1234def567890", 34800),
                "a draining task's container still runs, so it keeps its host port");

        registrar.releaseInstancePorts(task.getTaskArn());
        assertFalse(instancePorts.isBound("000000000000", "i-0abc1234def567890", 34800),
                "the host port is free again once the task has stopped");
    }

    @Test
    void replacementOnTheSameInstanceDoesNotTakeADrainingTasksHostPort() {
        String tgArn = createTargetGroup("reg-tg-instance-drain", "instance");
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 8080);
        EcsTask draining = taskWithContainer("web", 8080, 8080);
        EcsTask replacement = taskWithContainer("web", 8080, 8080);
        doReturn("172.19.0.21").when(containerManager).resolveContainerHost(draining.getContainers().getFirst());
        doReturn("172.19.0.22").when(containerManager).resolveContainerHost(replacement.getContainers().getFirst());

        registrar.registerTask(draining, svc, "i-0drain0000000000a", REGION);
        registrar.deregisterTask(draining, svc, REGION);
        registrar.registerTask(replacement, svc, "i-0drain0000000000a", REGION);

        assertEquals(new Ec2InstancePorts.Endpoint("172.19.0.21", 8080),
                instancePorts.find("000000000000", "i-0drain0000000000a", 8080).orElseThrow(),
                "in-flight requests to the draining target still reach the draining task");
        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(1, health.size());
        assertEquals(32768, health.get(0).getTarget().getPort());

        registrar.releaseInstancePorts(draining.getTaskArn());
        registrar.deregisterTask(replacement, svc, REGION);
        registrar.releaseInstancePorts(replacement.getTaskArn());
    }

    @Test
    void otherPublishedHostPortsOfTheContainerAreTakenOnTheInstance() {
        String tgArn = createTargetGroup("reg-tg-instance-hc", "instance");
        Container container = new Container();
        container.setName("web");
        container.setNetworkBindings(List.of(
                new NetworkBinding("0.0.0.0", 8080, 35000, "tcp"),
                new NetworkBinding("0.0.0.0", 8081, 35001, "tcp")));
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:" + REGION + ":000000000000:task/c/" + UUID.randomUUID());
        task.setContainers(List.of(container));
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 8080);

        registrar.registerTask(task, svc, "i-0healthport00000a", REGION);

        assertEquals(new Ec2InstancePorts.Endpoint("127.0.0.1", 35001),
                instancePorts.find("000000000000", "i-0healthport00000a", 35001).orElseThrow(),
                "a health check on the container's other host port reaches the container");
        registrar.deregisterTask(task, svc, REGION);
        registrar.releaseInstancePorts(task.getTaskArn());
        assertFalse(instancePorts.isBound("000000000000", "i-0healthport00000a", 35001));
    }

    @Test
    void tasksSharingAnUnpublishedPortOnOneInstanceGetDistinctEphemeralHostPorts() {
        String tgArn = createTargetGroup("reg-tg-instance-shared", "instance");
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 8080);
        EcsTask first = taskWithContainer("web", 8080, 8080);
        EcsTask second = taskWithContainer("web", 8080, 8080);
        doReturn("172.19.0.5").when(containerManager).resolveContainerHost(first.getContainers().getFirst());
        doReturn("172.19.0.6").when(containerManager).resolveContainerHost(second.getContainers().getFirst());

        registrar.registerTask(first, svc, "i-0shared000000000a", REGION);
        registrar.registerTask(second, svc, "i-0shared000000000a", REGION);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals(2, health.size());
        assertEquals(new Ec2InstancePorts.Endpoint("172.19.0.5", 8080),
                instancePorts.find("000000000000", "i-0shared000000000a", 8080).orElseThrow());
        assertEquals(new Ec2InstancePorts.Endpoint("172.19.0.6", 8080),
                instancePorts.find("000000000000", "i-0shared000000000a", 32768).orElseThrow());
        assertTrue(health.stream().anyMatch(th -> th.getTarget().getPort() == 32768));

        registrar.deregisterTask(first, svc, REGION);
        registrar.deregisterTask(second, svc, REGION);
        registrar.releaseInstancePorts(first.getTaskArn());
        registrar.releaseInstancePorts(second.getTaskArn());
    }

    @Test
    void ipTargetGroupKeepsTheContainerAddressOnAContainerInstance() {
        String tgArn = createTargetGroup("reg-tg-ip-on-instance");
        EcsTask task = taskWithContainer("web", 8080, 34900);
        EcsServiceModel svc = serviceWithLb(tgArn, "web", 8080);

        registrar.registerTask(task, svc, "i-0abc1234def567891", REGION);

        List<TargetHealth> health = elbV2Service.describeTargetHealth(REGION, tgArn, null);
        assertEquals("127.0.0.1", health.get(0).getTarget().getId());
        assertFalse(instancePorts.isBound("000000000000", "i-0abc1234def567891", 34900));
        registrar.deregisterTask(task, svc, REGION);
    }

    /** Stands in for the process dying between the registration and anything after it. */
    private static final class ProcessKilled extends Error {
    }

    private static TargetDescription target(String id, int port) {
        TargetDescription td = new TargetDescription();
        td.setId(id);
        td.setPort(port);
        return td;
    }
}
